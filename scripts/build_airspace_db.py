#!/usr/bin/env python3
"""
Build app/src/main/assets/airspace_zones.db containing UK airspace data that
matters for low-level drone flying:

  * NATS UK AIS UAS Restriction Zones (Flight Restriction Zones around
    protected aerodromes, plus ENR 5.1 Prohibited / Restricted / Danger areas)
  * OpenAIP UK airspace with a surface-level lower limit (ATZ, CTR, MATZ,
    RMZ, TMZ and any low-level P/R/D areas not already covered by NATS)

    .venv/bin/python scripts/build_airspace_db.py
    .venv/bin/python scripts/build_airspace_db.py --nats-kmz /path/to/file.kmz
    .venv/bin/python scripts/build_airspace_db.py --openaip-geojson /path/gb_asp.geojson

The database is deliberately separate from inspire_plots.db and
access_layers.db: rebuilding airspace never touches the other layers.

Requires shapely (already in .venv). Uses a portable 0.05 degree grid table as
the spatial index instead of SQLite R-Tree, because Android's bundled SQLite
often omits the R-Tree module.
"""

from __future__ import annotations

import argparse
import html
import io
import json
import math
import re
import sqlite3
import ssl
import sys
import urllib.request
import zipfile
from datetime import datetime, timezone
from pathlib import Path
from xml.etree import ElementTree

try:
    from shapely.geometry import MultiPolygon, Point, Polygon
    from shapely import wkb as shapely_wkb
    from shapely.ops import nearest_points
except ImportError:
    sys.exit("shapely is required: .venv/bin/python -m pip install shapely")

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

ROOT = Path(__file__).resolve().parents[1]
OUT_DB = ROOT / "app" / "src" / "main" / "assets" / "airspace_zones.db"

GRID_CELL = 0.05
METRES_PER_DEGREE_LAT = 111_320.0

UA = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/122.0 Safari/537.36"
)

NATS_UAS_PAGE = "https://nats-uk.ead-it.com/cms-nats/opencms/en/uas-restriction-zones/"
NATS_DATASET_PAGE = (
    "https://nats-uk.ead-it.com/cms-nats/opencms/en/Publications/digital-datasets/"
)
# The long-standing OpenAIP bucket URL. It is now a requester-pays bucket and
# answers HTTP 400 "UserProjectMissing" for anonymous callers, so the current
# public export bucket is used as a fallback.
OPENAIP_URL = "https://storage.googleapis.com/29f98e10-a489-4c82-ae5e-489dbcd4912f/gb_asp.geojson"
OPENAIP_FALLBACK_URL = "https://storage.openaip.net/openaip-system-exports/gb_asp.geojson"

# OpenAIP AirspaceType enum -> our zone_type
OPENAIP_TYPES = {
    1: "restricted",
    2: "danger",
    3: "prohibited",
    4: "atz_ctr",   # CTR
    5: "atz_ctr",   # TMZ
    6: "atz_ctr",   # RMZ
    13: "atz_ctr",  # ATZ
    14: "atz_ctr",  # MATZ
}

SEVERITY = {"frz": 0, "prohibited": 1, "restricted": 2, "danger": 3, "atz_ctr": 4}

ZONE_TYPES = ("frz", "prohibited", "restricted", "danger", "atz_ctr")


# ---------------------------------------------------------------------------
# HTTP helpers
# ---------------------------------------------------------------------------

def http_get(url: str, timeout: int = 120) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "*/*"})
    context = ssl.create_default_context()
    with urllib.request.urlopen(request, timeout=timeout, context=context) as response:
        return response.read()


def http_get_text(url: str, timeout: int = 120) -> str:
    return http_get(url, timeout).decode("utf-8", errors="replace")


# ---------------------------------------------------------------------------
# KML helpers
# ---------------------------------------------------------------------------

def read_kml_bytes(raw: bytes) -> bytes:
    """Peels .zip -> .kmz -> .kml layers and returns the raw KML bytes."""
    if raw[:2] == b"PK":
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            names = archive.namelist()
            for suffix in (".kmz", ".kml"):
                matches = [n for n in names if n.lower().endswith(suffix)]
                if matches:
                    return read_kml_bytes(archive.read(matches[0]))
        raise ValueError("archive contains no .kmz or .kml file")
    return raw


def parse_kml(raw: bytes) -> ElementTree.Element:
    root = ElementTree.fromstring(read_kml_bytes(raw))
    # Strip namespaces so tags can be matched by local name.
    for element in root.iter():
        if "}" in element.tag:
            element.tag = element.tag.split("}", 1)[1]
    return root


def parse_ring(text: str | None) -> list[tuple[float, float]]:
    if not text:
        return []
    points: list[tuple[float, float]] = []
    for token in text.replace("\n", " ").replace("\t", " ").split():
        parts = token.split(",")
        if len(parts) < 2:
            continue
        try:
            lon = float(parts[0])
            lat = float(parts[1])
        except ValueError:
            continue
        points.append((lon, lat))
    if len(points) >= 2 and points[0] != points[-1]:
        points.append(points[0])
    return points


def polygon_from_element(element: ElementTree.Element) -> Polygon | None:
    outer = element.find("outerBoundaryIs/LinearRing/coordinates")
    shell = parse_ring(outer.text if outer is not None else None)
    if len(shell) < 4:
        return None
    holes = []
    for inner in element.findall("innerBoundaryIs"):
        ring = parse_ring(inner.findtext("LinearRing/coordinates"))
        if len(ring) >= 4:
            holes.append(ring)
    try:
        polygon = Polygon(shell, holes)
        if not polygon.is_valid:
            polygon = polygon.buffer(0)
    except Exception:
        return None
    if polygon.is_empty:
        return None
    return polygon


def placemark_geometry(placemark: ElementTree.Element):
    polygons = []
    for polygon_element in placemark.iter("Polygon"):
        polygon = polygon_from_element(polygon_element)
        if polygon is not None:
            polygons.append(polygon)
    if not polygons:
        return None
    polygons = [p for p in polygons if p.geom_type in ("Polygon", "MultiPolygon")]
    if not polygons:
        return None
    if len(polygons) == 1:
        return polygons[0]
    return MultiPolygon([p for poly in polygons for p in getattr(poly, "geoms", [poly])])


def clean_description(description: str | None) -> list[str]:
    """Turns the KML HTML table into readable plain-text lines."""
    if not description:
        return []
    text = re.sub(r"(?i)<br\s*/?>", "\n", description)
    text = re.sub(r"(?i)</t[dhr]>", "\n", text)
    text = re.sub(r"(?i)</tr>", "\n", text)
    text = re.sub(r"<[^>]+>", " ", text)
    text = html.unescape(text)
    lines = []
    for line in text.splitlines():
        line = re.sub(r"[ \t]+", " ", line).strip()
        if line:
            lines.append(line)
    return lines


LIMIT_RE = re.compile(r"(?i)^(upper|lower)\s*limit\s*:\s*(.+)$")


def split_limits_and_details(lines: list[str]) -> tuple[str | None, str | None, str | None]:
    """Returns (lower_limit, upper_limit, details) from cleaned description lines."""
    lower = upper = None
    last_limit_index = -1
    for index, line in enumerate(lines):
        match = LIMIT_RE.match(line)
        if not match:
            continue
        value = match.group(2).strip().rstrip(".")
        if match.group(1).lower() == "upper":
            upper = value
        else:
            lower = value
        last_limit_index = index

    details_lines = lines[last_limit_index + 1:] if last_limit_index >= 0 else lines
    details = "\n".join(details_lines).strip()
    if len(details) > 800:
        details = details[:797].rstrip() + "..."
    return lower, upper, (details or None)


# ---------------------------------------------------------------------------
# NATS UAS Restriction Zones
# ---------------------------------------------------------------------------

def find_nats_download() -> str:
    """Locates the newest UK UAS Flight Restriction KML zip on the NATS site."""
    errors = []
    for page in (NATS_UAS_PAGE, NATS_DATASET_PAGE):
        try:
            markup = http_get_text(page)
        except Exception as exc:  # noqa: BLE001 - report and try the next page
            errors.append(f"{page}: {exc}")
            continue
        links = re.findall(
            r'href="([^"]*UAS_AREA[^"]*_KML[^"]*\.zip)"', markup, re.IGNORECASE
        )
        if not links:
            errors.append(f"{page}: no UAS_AREA*_KML*.zip link found")
            continue
        candidates = []
        for link in links:
            url = link if link.startswith("http") else "https://nats-uk.ead-it.com" + link
            match = re.search(r"(\d{8})", url)
            candidates.append((match.group(1) if match else "00000000", url))
        candidates.sort()
        return candidates[-1][1]
    raise RuntimeError("NATS download not found:\n  " + "\n  ".join(errors))


def classify_nats(code: str, name: str, details: str | None) -> str:
    haystack = f"{code} {name}".upper()
    detail_hint = (details or "")[:400].upper()

    if re.match(r"^EGR\d+U", code.upper()):
        return "frz"
    if re.search(r"\b(FRZ|RPZ)\b", haystack) or re.search(r"\b(FRZ|RPZ)\b", detail_hint):
        return "frz"
    if "FLIGHT RESTRICTION ZONE" in haystack or "FLIGHT RESTRICTION ZONE" in detail_hint:
        return "frz"
    if re.search(r"\bDRONE RESTRICTION\b", haystack) or "DRONE RESTRICTION" in detail_hint:
        return "frz"
    if code.upper().startswith("EGP") or "PROHIBITED" in haystack:
        return "prohibited"
    if code.upper().startswith("EGR") or "RESTRICTED AREA" in haystack:
        return "restricted"
    if code.upper().startswith("EGD") or "DANGER AREA" in haystack:
        return "danger"
    if "PROHIBITED" in detail_hint:
        return "prohibited"
    if "DANGER AREA" in detail_hint:
        return "danger"
    return "restricted"


def load_nats_zones(raw: bytes, source_label: str) -> list[dict]:
    root = parse_kml(raw)
    zones: list[dict] = []
    for placemark in root.iter("Placemark"):
        name = (placemark.findtext("name") or "").strip()
        description = placemark.findtext("description")
        geometry = placemark_geometry(placemark)
        if geometry is None or not name:
            continue

        lines = clean_description(description)
        lower, upper, details = split_limits_and_details(lines)
        code = name.split()[0] if name.split() else ""
        zone_type = classify_nats(code, name, details)

        zones.append(
            {
                "code": code or None,
                "name": name,
                "zone_type": zone_type,
                "lower_limit": lower,
                "upper_limit": upper,
                "details": details,
                "source": source_label,
                "geometry": geometry,
            }
        )
    return zones


# ---------------------------------------------------------------------------
# OpenAIP UK airspace
# ---------------------------------------------------------------------------

def alt_to_feet(limit: dict | None) -> float | None:
    if not isinstance(limit, dict):
        return None
    value = limit.get("value")
    if value is None:
        return None
    unit = limit.get("unit")
    try:
        value = float(value)
    except (TypeError, ValueError):
        return None
    if unit == 0:      # metres
        return value * 3.28084
    if unit == 6:      # flight level
        return value * 100.0
    return value       # feet


def format_altitude(limit: dict | None) -> str | None:
    if not isinstance(limit, dict):
        return None
    value = limit.get("value")
    if value is None:
        return None
    unit = limit.get("unit")
    datum = limit.get("referenceDatum")
    try:
        numeric = float(value)
    except (TypeError, ValueError):
        return None

    if unit == 6:
        return f"FL{int(round(numeric)):03d}"
    if unit == 0:
        numeric = numeric * 3.28084
    if numeric == 0:
        return "SFC"
    suffix = {0: " ft AGL", 1: " ft AMSL", 2: " ft STD"}.get(datum, " ft")
    return f"{int(round(numeric)):,}{suffix}".replace(",", "")


def normalise_code(code: str | None) -> str | None:
    if not code:
        return None
    code = code.strip().upper()
    if re.match(r"^[PRD]\d", code):
        return "EG" + code
    return code


def extract_code(name: str) -> str | None:
    match = re.match(r"^([A-Z]{1,4}\d{1,4}[A-Z]?)\b", name.upper())
    return match.group(1) if match else None


def describe_hours(properties: dict) -> str:
    hours = properties.get("hoursOfOperation") or {}
    operating = hours.get("operatingHours") or []
    if not operating:
        return "see AIP"
    if any(entry.get("byNotam") for entry in operating):
        return "by NOTAM"
    if all(
        entry.get("startTime") == "00:00" and entry.get("endTime") == "00:00"
        for entry in operating
    ):
        return "H24"
    return "see AIP"


def load_openaip_zones(payload: dict, nats_codes: set[str]) -> tuple[list[dict], int]:
    zones: list[dict] = []
    skipped_high = 0
    skipped_duplicate = 0
    skipped_geometry = 0

    for feature in payload.get("features", []):
        properties = feature.get("properties") or {}
        zone_type = OPENAIP_TYPES.get(properties.get("type"))
        if zone_type is None:
            skipped_high += 1
            continue

        lower_feet = alt_to_feet(properties.get("lowerLimit"))
        if lower_feet is None or lower_feet > 500:
            skipped_high += 1
            continue

        name = (properties.get("name") or "").strip()
        if not name:
            skipped_geometry += 1
            continue

        code = extract_code(name)
        if zone_type in ("prohibited", "restricted", "danger"):
            if normalise_code(code) in nats_codes:
                skipped_duplicate += 1
                continue

        geometry = feature.get("geometry")
        if not geometry:
            skipped_geometry += 1
            continue
        try:
            from shapely.geometry import shape

            shape_geometry = shape(geometry)
        except Exception:
            skipped_geometry += 1
            continue
        if shape_geometry.is_empty or shape_geometry.geom_type not in (
            "Polygon",
            "MultiPolygon",
        ):
            skipped_geometry += 1
            continue
        if not shape_geometry.is_valid:
            shape_geometry = shape_geometry.buffer(0)
        if shape_geometry.is_empty:
            skipped_geometry += 1
            continue

        hours = describe_hours(properties)
        details = f"OpenAIP airspace record · hours: {hours}."
        zones.append(
            {
                "code": code,
                "name": name,
                "zone_type": zone_type,
                "lower_limit": format_altitude(properties.get("lowerLimit")),
                "upper_limit": format_altitude(properties.get("upperLimit")),
                "details": details,
                "source": "openaip",
                "geometry": shape_geometry,
            }
        )

    print(
        f"  OpenAIP: kept {len(zones)}, skipped {skipped_duplicate} duplicates of "
        f"NATS, {skipped_high} high-level/non-drone, {skipped_geometry} unusable"
    )
    return zones, skipped_duplicate


# ---------------------------------------------------------------------------
# Database
# ---------------------------------------------------------------------------

def build_database(zones: list[dict], meta_sources: str) -> None:
    OUT_DB.parent.mkdir(parents=True, exist_ok=True)
    if OUT_DB.exists():
        OUT_DB.unlink()

    connection = sqlite3.connect(OUT_DB)
    connection.execute("PRAGMA journal_mode = OFF")
    connection.execute(
        """
        CREATE TABLE meta (
            key TEXT PRIMARY KEY,
            value TEXT
        )
        """
    )
    connection.execute(
        """
        CREATE TABLE airspace_zones (
            id INTEGER PRIMARY KEY,
            code TEXT,
            name TEXT,
            zone_type TEXT,
            lower_limit TEXT,
            upper_limit TEXT,
            details TEXT,
            source TEXT,
            min_lon REAL,
            max_lon REAL,
            min_lat REAL,
            max_lat REAL,
            wkb BLOB
        )
        """
    )
    connection.execute(
        """
        CREATE TABLE airspace_grid (
            gx INTEGER,
            gy INTEGER,
            zone_id INTEGER
        )
        """
    )

    grid_rows: list[tuple[int, int, int]] = []
    for index, zone in enumerate(zones, start=1):
        geometry = zone["geometry"]
        min_lon, min_lat, max_lon, max_lat = geometry.bounds
        connection.execute(
            """
            INSERT INTO airspace_zones (
                id, code, name, zone_type, lower_limit, upper_limit, details,
                source, min_lon, max_lon, min_lat, max_lat, wkb
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                index,
                zone["code"],
                zone["name"],
                zone["zone_type"],
                zone["lower_limit"],
                zone["upper_limit"],
                zone["details"],
                zone["source"],
                min_lon,
                max_lon,
                min_lat,
                max_lat,
                shapely_wkb.dumps(geometry),
            ),
        )

        gx_min = math.floor(min_lon / GRID_CELL)
        gx_max = math.floor(max_lon / GRID_CELL)
        gy_min = math.floor(min_lat / GRID_CELL)
        gy_max = math.floor(max_lat / GRID_CELL)
        for gx in range(gx_min, gx_max + 1):
            for gy in range(gy_min, gy_max + 1):
                grid_rows.append((gx, gy, index))

    connection.executemany(
        "INSERT INTO airspace_grid (gx, gy, zone_id) VALUES (?, ?, ?)", grid_rows
    )
    connection.execute("CREATE INDEX idx_airspace_grid ON airspace_grid(gx, gy)")

    built_utc = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    connection.executemany(
        "INSERT INTO meta (key, value) VALUES (?, ?)",
        [
            ("built_utc", built_utc),
            ("sources", meta_sources),
            ("grid_cell_degrees", str(GRID_CELL)),
        ],
    )
    connection.commit()
    connection.execute("VACUUM")
    connection.commit()
    connection.close()


# ---------------------------------------------------------------------------
# Sanity checks
# ---------------------------------------------------------------------------

def metres_between(geometry, point: Point, lat: float) -> float:
    nearest = nearest_points(geometry, point)[0]
    dx = (nearest.x - point.x) * METRES_PER_DEGREE_LAT * math.cos(math.radians(lat))
    dy = (nearest.y - point.y) * METRES_PER_DEGREE_LAT
    return math.hypot(dx, dy)


def sanity_check(lat: float, lon: float, label: str, radius_m: float | None = None) -> None:
    connection = sqlite3.connect(OUT_DB)
    rows = connection.execute(
        "SELECT code, name, zone_type, lower_limit, upper_limit, source, wkb "
        "FROM airspace_zones"
    ).fetchall()
    connection.close()

    point = Point(lon, lat)
    inside = []
    nearby = []
    for code, name, zone_type, lower, upper, source, blob in rows:
        geometry = shapely_wkb.loads(blob)
        if geometry.contains(point):
            inside.append((zone_type, name, code, lower, upper, source))
        elif radius_m is not None:
            distance = metres_between(geometry, point, lat)
            if distance <= radius_m:
                nearby.append((distance, zone_type, name, lower, upper, source))

    print(f"\n{label} ({lat:.4f}, {lon:.4f})")
    if inside:
        inside.sort(key=lambda item: SEVERITY.get(item[0], 9))
        print(f"  inside {len(inside)} zone(s):")
        for zone_type, name, code, lower, upper, source in inside:
            print(
                f"    [{zone_type}] {name} ({code or 'no code'}) "
                f"{lower or '?'}-{upper or '?'} · {source}"
            )
    else:
        print("  inside: none")

    if radius_m is not None:
        nearby.sort()
        if nearby:
            print(f"  nearest within {radius_m / 1000:.0f} km:")
            for distance, zone_type, name, lower, upper, source in nearby[:5]:
                print(f"    {distance:7.0f} m  [{zone_type}] {name} · {source}")
        else:
            print(f"  nothing within {radius_m / 1000:.0f} km")


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main() -> int:
    parser = argparse.ArgumentParser(
        description="Build the offline UK airspace database for BoundaryChecker"
    )
    parser.add_argument(
        "--nats-kmz",
        type=Path,
        help="Manual NATS UAS Restriction Zones .kmz/.kml/.zip (skip the download)",
    )
    parser.add_argument(
        "--openaip-geojson",
        type=Path,
        help="Manual OpenAIP gb_asp.geojson file (skip the download)",
    )
    args = parser.parse_args()

    print("== NATS UK UAS Restriction Zones ==")
    nats_source_label = "nats"
    nats_raw: bytes | None = None
    if args.nats_kmz:
        print(f"  using local file {args.nats_kmz}")
        nats_raw = args.nats_kmz.read_bytes()
    else:
        try:
            url = find_nats_download()
            print(f"  downloading {url}")
            nats_raw = http_get(url, timeout=300)
        except Exception as exc:  # noqa: BLE001 - fall back to OpenAIP only
            print(f"  NATS download failed: {exc}")
            print("  -> re-run with --nats-kmz /path/to/EG_UAS_FR_DS_..._KML.zip")
            print(
                "  -> the dataset page is "
                f"{NATS_DATASET_PAGE}"
            )

    nats_zones: list[dict] = []
    if nats_raw is not None:
        nats_zones = load_nats_zones(nats_raw, nats_source_label)
        print(f"  parsed {len(nats_zones)} zones")

    print("\n== OpenAIP UK low-level airspace ==")
    openaip_payload = None
    if args.openaip_geojson:
        print(f"  using local file {args.openaip_geojson}")
        openaip_payload = json.loads(args.openaip_geojson.read_text(encoding="utf-8"))
    else:
        for url in (OPENAIP_URL, OPENAIP_FALLBACK_URL):
            try:
                print(f"  downloading {url}")
                openaip_payload = json.loads(http_get(url, timeout=300))
                break
            except Exception as exc:  # noqa: BLE001 - try the fallback URL
                print(f"  failed: {exc}")
        if openaip_payload is None:
            print("  -> re-run with --openaip-geojson /path/to/gb_asp.geojson")

    openaip_zones: list[dict] = []
    if openaip_payload is not None:
        nats_codes = {
            normalise_code(zone["code"]) for zone in nats_zones if zone["code"]
        }
        openaip_zones, _ = load_openaip_zones(openaip_payload, nats_codes)

    if not nats_zones and not openaip_zones:
        print("\nNo airspace data could be loaded - database not written.")
        return 1

    all_zones = nats_zones + openaip_zones
    sources = []
    if nats_zones:
        sources.append(f"NATS UK AIS UAS Restriction Zones ({len(nats_zones)} zones)")
    if openaip_zones:
        sources.append(f"OpenAIP UK airspace ({len(openaip_zones)} zones)")
    meta_sources = "; ".join(sources)

    print("\n== Writing database ==")
    build_database(all_zones, meta_sources)

    connection = sqlite3.connect(OUT_DB)
    by_type = dict(
        connection.execute(
            "SELECT zone_type, COUNT(*) FROM airspace_zones GROUP BY zone_type"
        ).fetchall()
    )
    by_source = dict(
        connection.execute(
            "SELECT source, COUNT(*) FROM airspace_zones GROUP BY source"
        ).fetchall()
    )
    total = connection.execute("SELECT COUNT(*) FROM airspace_zones").fetchone()[0]
    connection.close()

    size_mb = OUT_DB.stat().st_size / (1024 * 1024)
    print(f"  {OUT_DB.relative_to(ROOT)}")
    print(f"  total zones: {total}")
    print("  by zone_type:")
    for zone_type in ZONE_TYPES:
        print(f"    {zone_type:>10}: {by_type.get(zone_type, 0)}")
    print("  by source:")
    for source, count in sorted(by_source.items()):
        print(f"    {source:>10}: {count}")
    print(f"  size: {size_mb:.2f} MB ({OUT_DB.stat().st_size:,} bytes)")

    print("\n== Sanity checks ==")
    sanity_check(53.5744, -0.3508, "Humberside Airport (EGNJ) FRZ / ATZ")
    sanity_check(53.5880, -0.6540, "Central Scunthorpe", radius_m=5000.0)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
