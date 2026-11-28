#!/usr/bin/env python3
"""
Build an app/src/main/assets/inspire_plots.db council pack from HM Land
Registry INSPIRE Index Polygons. Defaults to North Lincolnshire Council.

    python3 scripts/build_inspire_db.py
    python3 scripts/build_inspire_db.py --zip /path/to/North_Lincolnshire_Council.zip
    python3 scripts/build_inspire_db.py --council "Doncaster Council" \
        --output packs/doncaster.db

Requires pyproj + shapely (see .venv).
"""

from __future__ import annotations

import argparse
import math
import re
import sqlite3
import sys
import urllib.request
import zipfile
from datetime import datetime, timezone
from http.cookiejar import CookieJar
from pathlib import Path
from urllib.parse import urljoin
from xml.etree import ElementTree as ET

try:
    from pyproj import Transformer
    from shapely.geometry import MultiPolygon, Point, Polygon
    from shapely.ops import transform as shapely_transform
    from shapely import wkb as shapely_wkb
except ImportError:  # pragma: no cover
    sys.exit(
        "Missing dependencies. Create the venv and install them first:\n"
        "  python3 -m venv --without-pip .venv\n"
        "  python3 -m pip --python .venv/bin/python install pyproj shapely"
    )

BASE_URL = "https://use-land-property-data.service.gov.uk"
DOWNLOAD_PAGE = BASE_URL + "/datasets/inspire/download"
DEFAULT_COUNCIL = "North Lincolnshire Council"
GML_NAME = "Land_Registry_Cadastral_Parcels.gml"
USER_AGENT = "BoundaryChecker-INSPIRE-builder/1.0 (+https://use-land-property-data.service.gov.uk/datasets/inspire)"

GRID_CELL = 0.002
METRES_PER_DEGREE = 111_320.0

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_OUT = REPO_ROOT / "app" / "src" / "main" / "assets" / "inspire_plots.db"


# --------------------------------------------------------------------------
# Download
# --------------------------------------------------------------------------
def make_opener() -> urllib.request.OpenerDirector:
    jar = CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    opener.addheaders = [("User-Agent", USER_AGENT)]
    return opener


def find_authority_url(opener: urllib.request.OpenerDirector, authority: str) -> str:
    """Locate the council's .zip link on the INSPIRE dataset page."""
    with opener.open(DOWNLOAD_PAGE, timeout=120) as response:
        html = response.read().decode("utf-8", "replace")

    for match in re.finditer(r'href="([^"]+)"', html):
        href = match.group(1)
        if authority.lower() in href.lower() and href.lower().endswith(".zip"):
            return urljoin(BASE_URL + "/", href)

    # The page lists authorities as fixed links; fall back to the known pattern.
    print("  link not found in page HTML, trying the known URL pattern")
    return f"{BASE_URL}/datasets/inspire/download/{authority}.zip"


def download_zip(
    opener: urllib.request.OpenerDirector, destination: Path, authority: str
) -> Path:
    url = find_authority_url(opener, authority)
    print(f"Downloading {url}")
    with opener.open(url, timeout=600) as response, destination.open("wb") as out:
        total = 0
        while True:
            chunk = response.read(1 << 20)
            if not chunk:
                break
            out.write(chunk)
            total += len(chunk)
            print(f"\r  {total / (1024 * 1024):6.1f} MB", end="", flush=True)
    print(f"\r  {total / (1024 * 1024):6.1f} MB downloaded")
    return destination


# --------------------------------------------------------------------------
# GML parsing
# --------------------------------------------------------------------------
def local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def first_descendant(element, name: str):
    for child in element.iter():
        if local(child.tag) == name:
            return child
    return None


def read_ring(linear_ring) -> list[tuple[float, float]] | None:
    """Read a gml:LinearRing into a closed list of (easting, northing)."""
    pos_list = first_descendant(linear_ring, "posList")
    if pos_list is None or not pos_list.text:
        return None
    values = pos_list.text.split()
    points: list[tuple[float, float]] = []
    for i in range(0, len(values) - 1, 2):
        points.append((float(values[i]), float(values[i + 1])))
    if len(points) < 4:
        return None
    if points[0] != points[-1]:
        points.append(points[0])
    return points


def polygon_from_element(polygon_element) -> Polygon | None:
    exterior = None
    holes: list[list[tuple[float, float]]] = []
    for child in polygon_element:
        name = local(child.tag)
        if name == "exterior":
            ring = first_descendant(child, "LinearRing")
            if ring is not None:
                exterior = read_ring(ring)
        elif name == "interior":
            ring = first_descendant(child, "LinearRing")
            if ring is not None:
                parsed = read_ring(ring)
                if parsed:
                    holes.append(parsed)
    if exterior is None:
        return None
    return Polygon(exterior, holes)


def is_feature(element) -> bool:
    """A cadastral parcel: has a GEOMETRY child and an INSPIREID child."""
    has_geometry = False
    has_id = False
    for child in element:
        name = local(child.tag)
        if name == "GEOMETRY":
            has_geometry = True
        elif name == "INSPIREID":
            has_id = True
        if has_geometry and has_id:
            return True
    return False


def geometry_from_feature(feature):
    polygons = []
    for element in feature.iter():
        if local(element.tag) == "Polygon":
            polygon = polygon_from_element(element)
            if polygon is not None and not polygon.is_empty:
                polygons.append(polygon)
    if not polygons:
        return None
    return polygons[0] if len(polygons) == 1 else MultiPolygon(polygons)


def inspire_id_from_feature(feature) -> str | None:
    for child in feature:
        if local(child.tag) == "INSPIREID":
            text = (child.text or "").strip()
            return text or None
    return None


# --------------------------------------------------------------------------
# Database
# --------------------------------------------------------------------------
SCHEMA = """
CREATE TABLE plots (
    id        INTEGER PRIMARY KEY,
    inspire_id TEXT,
    min_lon   REAL,
    max_lon   REAL,
    min_lat   REAL,
    max_lat   REAL,
    wkb       BLOB
);
CREATE TABLE plot_grid (
    gx      INTEGER,
    gy      INTEGER,
    plot_id INTEGER
);
CREATE TABLE metadata (
    key   TEXT PRIMARY KEY,
    value TEXT
);
"""


def build_database(gml_stream, output: Path, council_name: str) -> tuple[int, int]:
    """Stream the GML into SQLite. Returns (parcel_count, grid_row_count)."""
    if output.exists():
        output.unlink()
    output.parent.mkdir(parents=True, exist_ok=True)

    transformer = Transformer.from_crs("EPSG:27700", "EPSG:4326", always_xy=True)
    connection = sqlite3.connect(output)
    connection.executescript(SCHEMA)
    cursor = connection.cursor()
    cursor.execute("INSERT INTO metadata (key, value) VALUES (?, ?)",
                   ("council_name", council_name))
    cursor.execute("INSERT INTO metadata (key, value) VALUES (?, ?)",
                   ("built_utc", datetime.now(timezone.utc).strftime("%Y-%m-%d")))

    parcel_count = 0
    grid_rows = 0
    skipped = 0
    grid_buffer: list[tuple[int, int, int]] = []

    context = ET.iterparse(gml_stream, events=("start", "end"))
    root = None
    try:
        for event, element in context:
            if root is None and event == "start":
                root = element
                continue
            if event != "end":
                continue
            if not is_feature(element):
                continue

            geometry = geometry_from_feature(element)
            inspire_id = inspire_id_from_feature(element) or "UNKNOWN"
            if geometry is None:
                skipped += 1
                element.clear()
                continue

            try:
                geometry = shapely_transform(transformer.transform, geometry)
            except Exception:
                skipped += 1
                element.clear()
                continue
            if geometry.is_empty:
                skipped += 1
                element.clear()
                continue
            if not geometry.is_valid:
                repaired = geometry.buffer(0)
                if repaired.is_empty:
                    skipped += 1
                    element.clear()
                    continue
                geometry = repaired

            min_lon, min_lat, max_lon, max_lat = geometry.bounds
            cursor.execute(
                "INSERT INTO plots (inspire_id, min_lon, max_lon, min_lat, max_lat, wkb)"
                " VALUES (?, ?, ?, ?, ?, ?)",
                (inspire_id, min_lon, max_lon, min_lat, max_lat, geometry.wkb),
            )
            plot_id = cursor.lastrowid

            for gx in range(math.floor(min_lon / GRID_CELL), math.floor(max_lon / GRID_CELL) + 1):
                for gy in range(math.floor(min_lat / GRID_CELL), math.floor(max_lat / GRID_CELL) + 1):
                    grid_buffer.append((gx, gy, plot_id))

            parcel_count += 1

            if len(grid_buffer) >= 20000:
                cursor.executemany("INSERT INTO plot_grid (gx, gy, plot_id) VALUES (?, ?, ?)", grid_buffer)
                grid_rows += len(grid_buffer)
                grid_buffer.clear()
            if parcel_count % 10000 == 0:
                connection.commit()
                print(f"  parsed {parcel_count:,} parcels ...", flush=True)

            element.clear()
            if root is not None:
                root.clear()
    finally:
        if grid_buffer:
            cursor.executemany("INSERT INTO plot_grid (gx, gy, plot_id) VALUES (?, ?, ?)", grid_buffer)
            grid_rows += len(grid_buffer)

    cursor.execute("CREATE INDEX idx_plot_grid ON plot_grid(gx, gy);")
    connection.commit()
    print("  running VACUUM ...", flush=True)
    connection.execute("VACUUM;")
    connection.commit()
    connection.close()
    if skipped:
        print(f"  skipped {skipped:,} unreadable/empty geometries")
    return parcel_count, grid_rows


# --------------------------------------------------------------------------
# Sanity checks
# --------------------------------------------------------------------------
def sanity_check(database: Path, points: list[tuple[float, float]]) -> None:
    connection = sqlite3.connect(database)
    cursor = connection.cursor()

    total = cursor.execute("SELECT COUNT(*) FROM plots").fetchone()[0]
    grid_total = cursor.execute("SELECT COUNT(*) FROM plot_grid").fetchone()[0]
    min_lon, max_lon, min_lat, max_lat = cursor.execute(
        "SELECT MIN(min_lon), MAX(max_lon), MIN(min_lat), MAX(max_lat) FROM plots"
    ).fetchone()

    print("\n=== DATABASE ===")
    print(f"Parcels stored : {total:,}")
    print(f"Grid rows      : {grid_total:,}")
    print(f"Size           : {database.stat().st_size / (1024 * 1024):.2f} MB")
    print(f"lon range      : {min_lon:.5f} .. {max_lon:.5f}")
    print(f"lat range      : {min_lat:.5f} .. {max_lat:.5f}")

    swapped = not (-3.0 < min_lon < 1.0 and 49.0 < min_lat < 61.0)
    lon_ok = -3.0 < min_lon < 1.0 and -3.0 < max_lon < 1.0
    lat_ok = 49.0 < min_lat < 61.0 and 49.0 < max_lat < 61.0
    print(
        "Coordinate order: "
        + ("SWAPPED / INVALID" if swapped else "OK (WGS84 lon/lat, always_xy=True)")
    )
    print(f"  lon plausible: {lon_ok}   lat plausible: {lat_ok}")

    print("\n=== SANITY QUERIES ===")
    for lat, lon in points:
        gx = math.floor(lon / GRID_CELL)
        gy = math.floor(lat / GRID_CELL)
        rows = cursor.execute(
            """
            SELECT DISTINCT p.inspire_id, p.wkb
            FROM plots p JOIN plot_grid g ON g.plot_id = p.id
            WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?
            """,
            (gx - 1, gx + 1, gy - 1, gy + 1),
        ).fetchall()
        inside = []
        for inspire_id, blob in rows:
            try:
                geometry = shapely_wkb.loads(blob)
            except Exception:
                continue
            if geometry.contains(Point(lon, lat)):
                inside.append(inspire_id)
        verdict = f"INSIDE {inside[0]}" if inside else "outside registered parcels"
        print(
            f"  ({lat:.4f}, {lon:.4f}) cell=({gx},{gy}) candidates={len(rows):2d} -> {verdict}"
        )

    connection.close()


# --------------------------------------------------------------------------
# Entry point
# --------------------------------------------------------------------------
def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zip", type=Path, help="local INSPIRE zip instead of downloading")
    parser.add_argument(
        "--council",
        default=DEFAULT_COUNCIL,
        help=f"council name as listed by HM Land Registry (default: {DEFAULT_COUNCIL})",
    )
    parser.add_argument(
        "--output",
        "--out",
        dest="output",
        type=Path,
        default=DEFAULT_OUT,
        help="output .db path",
    )
    args = parser.parse_args()
    authority = args.council.strip().replace(" ", "_")
    print(f"Council: {args.council}  (authority slug: {authority})")

    if args.zip:
        if not args.zip.exists():
            sys.exit(f"Zip not found: {args.zip}")
        archive_path = args.zip
        print(f"Using local archive {archive_path}")
    else:
        archive_path = Path("/tmp") / f"{authority}.zip"
        if not archive_path.exists() or archive_path.stat().st_size < 1024 * 1024:
            download_zip(make_opener(), archive_path, authority)
        else:
            print(f"Using cached archive {archive_path}")

    print(f"Opening {archive_path}")
    with zipfile.ZipFile(archive_path) as archive:
        members = [m for m in archive.namelist() if m.lower().endswith(".gml")]
        if not members:
            sys.exit("No .gml file found in the archive")
        member = next((m for m in members if GML_NAME in m), members[0])
        print(f"Parsing {member} (EPSG:27700 -> EPSG:4326)")

        with archive.open(member) as gml_stream:
            parcel_count, grid_rows = build_database(gml_stream, args.output, args.council)

    print(f"\nTotal parcels : {parcel_count:,}")
    print(f"Grid rows     : {grid_rows:,}")
    print(f"Database      : {args.output}")
    print(f"Final size    : {args.output.stat().st_size / (1024 * 1024):.2f} MB")

    sanity_check(
        args.output,
        [
            (53.5880, -0.6540),
            (53.5823, -0.6520),
            (53.5741, -0.6442),
        ],
    )


if __name__ == "__main__":
    main()
