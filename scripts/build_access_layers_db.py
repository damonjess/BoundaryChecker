#!/usr/bin/env python3
"""
Build app/src/main/assets/access_layers.db containing:
  * North Lincolnshire Public Rights of Way (ROWMaps GeoJSON, EPSG:4326)
  * OpenStreetMap access-tagged roads and paths (Overpass API, EPSG:4326)
  * OpenStreetMap public pedestrian ways: footways, paths, pavements,
    alleyways, steps and cycleways (Overpass API, EPSG:4326)
  * Overhead power lines and pylon / pole / mast hazards (Overpass API)

    .venv/bin/python scripts/build_access_layers_db.py
    .venv/bin/python scripts/build_access_layers_db.py --prow-dir /path/to/geojson
    .venv/bin/python scripts/build_access_layers_db.py --osm-json /path/to/overpass.json

Requires shapely (see .venv). The database is separate from inspire_plots.db so
the Land Registry GML never has to be reprocessed when these layers change.
"""

from __future__ import annotations

import argparse
import json
import math
import sqlite3
import sys
import urllib.parse
import urllib.request
from pathlib import Path
from xml.etree import ElementTree  # noqa: F401  (kept for parity with the INSPIRE script)

try:
    from shapely.geometry import LineString, MultiLineString, Point
    from shapely import wkb as shapely_wkb
except ImportError:  # pragma: no cover
    sys.exit(
        "Missing dependencies. Install them into the venv first:\n"
        "  python3 -m pip --python .venv/bin/python install shapely"
    )

PROW_PAGE = "https://www.rowmaps.com/jsons/NI/"
USER_AGENT = (
    "BoundaryChecker/1.0 (offline public rights of way + OSM access layers; "
    "contact: app@example.com)"
)

OVERPASS_ENDPOINTS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    # Both of the above are unreachable / unavailable from some networks, so
    # these live mirrors are tried last.
    "https://overpass.openstreetmap.fr/api/interpreter",
    "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
]

BBOX = (53.46, -0.93, 53.71, -0.20)  # south, west, north, east
GRID_CELL = 0.005
METRES_PER_DEGREE = 111_320.0

# Ordinary public pedestrian infrastructure (pavements, cut-throughs, alleys).
PUBLIC_FOOTWAY_HIGHWAYS = {"footway", "path", "pedestrian", "steps", "cycleway"}

# A way can match both the restricted queries and the public-footway query (for
# example highway=footway + access=private). Keep the most restrictive tag set.
OSM_CATEGORY_PRIORITY = {
    "private_road": 0,
    "restricted_road": 1,
    "permissive_path": 2,
    "public_footway": 3,
}

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_OUT = REPO_ROOT / "app" / "src" / "main" / "assets" / "access_layers.db"

PROW_ROUTE_TYPES = [
    ("footpath", ("footpath",)),
    ("bridleway", ("bridleway",)),
    ("restricted_byway", ("restricted byway", "restricted_byway")),
    ("boat", ("byways open to all traffic", "boat")),
]


# --------------------------------------------------------------------------
# HTTP
# --------------------------------------------------------------------------
def http_get(url: str, timeout: int = 120) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read()


def http_post_form(url: str, data: dict[str, str], timeout: int = 95) -> bytes:
    body = urllib.parse.urlencode(data).encode()
    request = urllib.request.Request(
        url,
        data=body,
        headers={
            "User-Agent": USER_AGENT,
            "Content-Type": "application/x-www-form-urlencoded",
            "Accept": "application/json",
        },
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read()


# --------------------------------------------------------------------------
# Rights of way
# --------------------------------------------------------------------------
def classify_prow_link(text: str) -> str | None:
    lowered = text.lower()
    if "restricted byway" in lowered:
        return "restricted_byway"
    if "byways open to all traffic" in lowered or "boat" in lowered:
        return "boat"
    if "bridleway" in lowered:
        return "bridleway"
    if "footpath" in lowered:
        return "footpath"
    return None


def find_prow_links(html: str) -> dict[str, str]:
    """Map route_type -> absolute GeoJSON URL from the ROWMaps index page."""
    import re

    links: dict[str, str] = {}
    for match in re.finditer(r'<a[^>]*href="([^"]+)"[^>]*>(.*?)</a>', html, re.S | re.I):
        href = match.group(1)
        text = re.sub(r"<[^>]+>", "", match.group(2))
        if not href.lower().endswith((".json", ".geojson")):
            continue
        route_type = classify_prow_link(text)
        if route_type and route_type not in links:
            links[route_type] = urllib.parse.urljoin(PROW_PAGE, href)

    # The page has always used mutated1..4.json; fall back to those names.
    if len(links) < 4:
        for index, (route_type, _) in enumerate(PROW_ROUTE_TYPES, start=1):
            links.setdefault(
                route_type, urllib.parse.urljoin(PROW_PAGE, f"mutated{index}.json")
            )
    return links


def classify_prow_filename(name: str) -> str | None:
    lowered = name.lower()
    if "restricted" in lowered:
        return "restricted_byway"
    if "boat" in lowered or ("byway" in lowered and "open" in lowered):
        return "boat"
    if "bridle" in lowered:
        return "bridleway"
    if "foot" in lowered:
        return "footpath"
    return None


def load_prow_sources(prow_dir: Path | None) -> list[tuple[str, list[dict]]]:
    """Return [(route_type, feature_list), ...] from disk or ROWMaps."""
    sources: list[tuple[str, list[dict]]] = []

    if prow_dir is not None:
        files = sorted(
            [p for p in prow_dir.iterdir() if p.suffix.lower() in (".json", ".geojson")]
        )
        if not files:
            sys.exit(f"No .json/.geojson files found in {prow_dir}")
        assigned: list[tuple[str, Path]] = []
        unclassified: list[Path] = []
        for path in files:
            route_type = classify_prow_filename(path.name)
            if route_type:
                assigned.append((route_type, path))
            else:
                unclassified.append(path)
        if unclassified and len(files) == 4:
            # mutated1..4.json style names: order is footpath, bridleway,
            # restricted byway, BOAT.
            for (route_type, _), path in zip(PROW_ROUTE_TYPES, unclassified):
                assigned.append((route_type, path))
        for route_type, path in assigned:
            with path.open(encoding="utf-8") as handle:
                payload = json.load(handle)
            sources.append((route_type, payload.get("features", [])))
            print(f"  {path.name}: {len(payload.get('features', []))} features ({route_type})")
        return sources

    print(f"Fetching {PROW_PAGE}")
    html = http_get(PROW_PAGE).decode("utf-8", "replace")
    links = find_prow_links(html)
    for route_type, _ in PROW_ROUTE_TYPES:
        url = links.get(route_type)
        if not url:
            print(f"  no link found for {route_type}, skipping")
            continue
        payload = json.loads(http_get(url))
        features = payload.get("features", [])
        print(f"  {url.rsplit('/', 1)[-1]}: {len(features)} features ({route_type})")
        sources.append((route_type, features))
    return sources


def geometry_from_geojson_feature(feature: dict) -> LineString | MultiLineString | None:
    geometry = feature.get("geometry") or {}
    geometry_type = geometry.get("type")
    coordinates = geometry.get("coordinates")
    if geometry_type == "LineString":
        parts = [coordinates]
    elif geometry_type == "MultiLineString":
        parts = coordinates
    else:
        return None

    lines = []
    for part in parts or []:
        # c[0], c[1] drops any Z elevation
        points = [(float(c[0]), float(c[1])) for c in part if len(c) >= 2]
        if len(points) >= 2:
            lines.append(LineString(points))
    if not lines:
        return None
    return lines[0] if len(lines) == 1 else MultiLineString(lines)


# --------------------------------------------------------------------------
# OSM
# --------------------------------------------------------------------------
def overpass_query() -> str:
    s, w, n, e = BBOX
    bbox = f"({s},{w},{n},{e})"
    return (
        "[out:json][timeout:180];\n"
        "(\n"
        f'  way["highway"]["access"~"^(private|no|customers|delivery|destination|'
        f'permissive|agricultural|forestry)$"]{bbox};\n'
        f'  way["highway"]["foot"~"^(private|no|permissive)$"]{bbox};\n'
        f'  way["highway"~"^(footway|path|pedestrian|steps|cycleway)$"]'
        f'["access"!~"^(private|no)$"]["foot"!~"^(private|no)$"]{bbox};\n'
        f'  way["power"~"^(line|minor_line)$"]{bbox};\n'
        f'  node["power"~"^(tower|pole)$"]{bbox};\n'
        f'  node["man_made"~"^(mast|tower)$"]["tower:type"!="bell_tower"]{bbox};\n'
        ");\n"
        "out tags geom;\n"
    )


def fetch_overpass(osm_json: Path | None) -> list[dict]:
    if osm_json is not None:
        print(f"Using local Overpass response {osm_json}")
        payload = json.loads(osm_json.read_text(encoding="utf-8"))
        return payload.get("elements", [])

    query = overpass_query()
    last_error: Exception | None = None
    for endpoint in OVERPASS_ENDPOINTS:
        print(f"Querying {endpoint}")
        try:
            raw = http_post_form(endpoint, {"data": query}, timeout=200)
            payload = json.loads(raw)
            elements = payload.get("elements", [])
            if elements:
                print(f"  {len(elements)} elements returned")
                return elements
            print("  empty result, trying next endpoint")
            last_error = RuntimeError(f"{endpoint} returned no elements")
        except Exception as error:  # noqa: BLE001 - mirrors fail in many ways
            print(f"  failed: {error}")
            last_error = error
    sys.exit(f"Overpass unavailable: {last_error}")


def classify_osm(tags: dict) -> str | None:
    access = tags.get("access")
    foot = tags.get("foot")
    if access in ("private", "no") or foot in ("private", "no"):
        return "private_road"
    if access in ("customers", "delivery", "destination", "agricultural", "forestry"):
        return "restricted_road"
    if access == "permissive" or foot == "permissive":
        return "permissive_path"
    if tags.get("highway") in PUBLIC_FOOTWAY_HIGHWAYS:
        return "public_footway"
    return None


def geometry_from_overpass_way(element: dict) -> LineString | MultiLineString | None:
    points = [
        (float(node["lon"]), float(node["lat"]))
        for node in element.get("geometry", [])
        if "lon" in node and "lat" in node
    ]
    if len(points) < 2:
        return None
    return LineString(points)


# --------------------------------------------------------------------------
# Database
# --------------------------------------------------------------------------
SCHEMA = """
CREATE TABLE prow_routes (
    id         INTEGER PRIMARY KEY,
    ref_name   TEXT,
    route_type TEXT,
    min_lon    REAL,
    max_lon    REAL,
    min_lat    REAL,
    max_lat    REAL,
    wkb        BLOB
);
CREATE TABLE prow_grid (
    gx      INTEGER,
    gy      INTEGER,
    route_id INTEGER
);
CREATE TABLE osm_ways (
    id         INTEGER PRIMARY KEY,
    osm_id     INTEGER,
    name       TEXT,
    highway    TEXT,
    access_tag TEXT,
    foot_tag   TEXT,
    category   TEXT,
    min_lon    REAL,
    max_lon    REAL,
    min_lat    REAL,
    max_lat    REAL,
    wkb        BLOB
);
CREATE TABLE osm_grid (
    gx     INTEGER,
    gy     INTEGER,
    way_id INTEGER
);
CREATE TABLE power_lines (
    id         INTEGER PRIMARY KEY,
    osm_id     INTEGER,
    power_type TEXT,
    voltage    TEXT,
    min_lon    REAL,
    max_lon    REAL,
    min_lat    REAL,
    max_lat    REAL,
    wkb        BLOB
);
CREATE TABLE power_lines_grid (
    gx      INTEGER,
    gy      INTEGER,
    line_id INTEGER
);
CREATE TABLE power_nodes (
    id        INTEGER PRIMARY KEY,
    osm_id    INTEGER,
    node_type TEXT,
    height    TEXT,
    lon       REAL,
    lat       REAL
);
CREATE TABLE power_nodes_grid (
    gx      INTEGER,
    gy      INTEGER,
    node_id INTEGER
);
"""


def grid_cells(geometry):
    min_lon, min_lat, max_lon, max_lat = geometry.bounds
    for gx in range(math.floor(min_lon / GRID_CELL), math.floor(max_lon / GRID_CELL) + 1):
        for gy in range(math.floor(min_lat / GRID_CELL), math.floor(max_lat / GRID_CELL) + 1):
            yield gx, gy


def classify_power_node(tags: dict) -> str | None:
    """Return tower/pole/mast for a hazard node, or None."""
    power = tags.get("power")
    if power in ("tower", "pole"):
        return power
    man_made = tags.get("man_made")
    if man_made in ("mast", "tower") and tags.get("tower:type") != "bell_tower":
        return man_made
    return None


def build_database(
    prow_sources: list[tuple[str, list[dict]]],
    osm_elements: list[dict],
    output: Path,
) -> tuple[int, int, dict[str, int], int, int, dict[str, int], dict[str, int]]:
    if output.exists():
        output.unlink()
    output.parent.mkdir(parents=True, exist_ok=True)

    connection = sqlite3.connect(output)
    connection.executescript(SCHEMA)
    cursor = connection.cursor()

    prow_count = 0
    prow_grid_rows: list[tuple[int, int, int]] = []
    prow_by_type: dict[str, int] = {}

    for route_type, features in prow_sources:
        accepted = 0
        for feature in features:
            geometry = geometry_from_geojson_feature(feature)
            if geometry is None or geometry.is_empty:
                continue
            properties = feature.get("properties") or {}
            ref_name = properties.get("Name") or properties.get("name") or ""
            min_lon, min_lat, max_lon, max_lat = geometry.bounds
            cursor.execute(
                "INSERT INTO prow_routes (ref_name, route_type, min_lon, max_lon,"
                " min_lat, max_lat, wkb) VALUES (?, ?, ?, ?, ?, ?, ?)",
                (ref_name, route_type, min_lon, max_lon, min_lat, max_lat, geometry.wkb),
            )
            route_id = cursor.lastrowid
            for gx, gy in grid_cells(geometry):
                prow_grid_rows.append((gx, gy, route_id))
            accepted += 1
        prow_count += accepted
        prow_by_type[route_type] = accepted
        print(f"  {route_type}: {accepted} routes")

    cursor.executemany(
        "INSERT INTO prow_grid (gx, gy, route_id) VALUES (?, ?, ?)", prow_grid_rows
    )
    cursor.execute("CREATE INDEX idx_prow_grid ON prow_grid(gx, gy);")

    osm_count = 0
    osm_grid_rows: list[tuple[int, int, int]] = []
    osm_by_category: dict[str, int] = {}

    # Overpass returns a way once per union branch it matches, so collapse by
    # osm_id and keep the most restrictive classification.
    candidates: dict[int, tuple[int, dict]] = {}
    duplicates = 0
    for element in osm_elements:
        tags = element.get("tags") or {}
        category = classify_osm(tags)
        if category is None:
            continue
        osm_id = element.get("id")
        if osm_id is None:
            continue
        priority = OSM_CATEGORY_PRIORITY[category]
        previous = candidates.get(osm_id)
        if previous is not None:
            duplicates += 1
            if previous[0] <= priority:
                continue
        candidates[osm_id] = (priority, {**element, "_category": category})

    print(f"  duplicate OSM ways collapsed: {duplicates}")

    for element in candidates.values():
        element = element[1]
        tags = element.get("tags") or {}
        category = element["_category"]
        geometry = geometry_from_overpass_way(element)
        if geometry is None or geometry.is_empty:
            continue
        access_tag = tags.get("access")
        if category == "public_footway":
            # A pavement/crossing tag is more informative than a bare "public".
            access_tag = tags.get("footway") or access_tag or "public"
        min_lon, min_lat, max_lon, max_lat = geometry.bounds
        cursor.execute(
            "INSERT INTO osm_ways (osm_id, name, highway, access_tag, foot_tag,"
            " category, min_lon, max_lon, min_lat, max_lat, wkb)"
            " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (
                element.get("id"),
                tags.get("name"),
                tags.get("highway"),
                access_tag,
                tags.get("foot"),
                category,
                min_lon,
                max_lon,
                min_lat,
                max_lat,
                geometry.wkb,
            ),
        )
        way_id = cursor.lastrowid
        for gx, gy in grid_cells(geometry):
            osm_grid_rows.append((gx, gy, way_id))
        osm_count += 1
        osm_by_category[category] = osm_by_category.get(category, 0) + 1

    cursor.executemany(
        "INSERT INTO osm_grid (gx, gy, way_id) VALUES (?, ?, ?)", osm_grid_rows
    )
    cursor.execute("CREATE INDEX idx_osm_grid ON osm_grid(gx, gy);")

    # ------------------------------------------------------------------
    # Power lines and pylon / pole / mast nodes
    # ------------------------------------------------------------------
    line_candidates: dict[int, dict] = {}
    node_candidates: dict[int, dict] = {}
    for element in osm_elements:
        element_type = element.get("type")
        tags = element.get("tags") or {}
        osm_id = element.get("id")
        if osm_id is None:
            continue
        if element_type == "way" and tags.get("power") in ("line", "minor_line"):
            line_candidates[osm_id] = element
        elif element_type == "node" and classify_power_node(tags):
            node_candidates[osm_id] = element

    power_line_count = 0
    power_line_types: dict[str, int] = {}
    line_grid_rows: list[tuple[int, int, int]] = []
    for element in line_candidates.values():
        tags = element.get("tags") or {}
        geometry = geometry_from_overpass_way(element)
        if geometry is None or geometry.is_empty:
            continue
        power_type = tags.get("power") or "line"
        min_lon, min_lat, max_lon, max_lat = geometry.bounds
        cursor.execute(
            "INSERT INTO power_lines (osm_id, power_type, voltage, min_lon, max_lon,"
            " min_lat, max_lat, wkb) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (
                element.get("id"),
                power_type,
                tags.get("voltage"),
                min_lon,
                max_lon,
                min_lat,
                max_lat,
                geometry.wkb,
            ),
        )
        line_id = cursor.lastrowid
        for gx, gy in grid_cells(geometry):
            line_grid_rows.append((gx, gy, line_id))
        power_line_count += 1
        power_line_types[power_type] = power_line_types.get(power_type, 0) + 1

    cursor.executemany(
        "INSERT INTO power_lines_grid (gx, gy, line_id) VALUES (?, ?, ?)",
        line_grid_rows,
    )
    cursor.execute("CREATE INDEX idx_power_lines_grid ON power_lines_grid(gx, gy);")

    power_node_count = 0
    power_node_types: dict[str, int] = {}
    node_grid_rows: list[tuple[int, int, int]] = []
    for element in node_candidates.values():
        tags = element.get("tags") or {}
        node_type = classify_power_node(tags)
        lon = element.get("lon")
        lat = element.get("lat")
        if node_type is None or lon is None or lat is None:
            continue
        height = tags.get("height") or tags.get("tower:height") or tags.get("ele")
        cursor.execute(
            "INSERT INTO power_nodes (osm_id, node_type, height, lon, lat)"
            " VALUES (?, ?, ?, ?, ?)",
            (element.get("id"), node_type, height, float(lon), float(lat)),
        )
        node_id = cursor.lastrowid
        node_grid_rows.append(
            (math.floor(float(lon) / GRID_CELL), math.floor(float(lat) / GRID_CELL), node_id)
        )
        power_node_count += 1
        power_node_types[node_type] = power_node_types.get(node_type, 0) + 1

    cursor.executemany(
        "INSERT INTO power_nodes_grid (gx, gy, node_id) VALUES (?, ?, ?)",
        node_grid_rows,
    )
    cursor.execute("CREATE INDEX idx_power_nodes_grid ON power_nodes_grid(gx, gy);")

    connection.commit()
    print("  running VACUUM ...")
    connection.execute("VACUUM;")
    connection.commit()
    connection.close()

    print("  OSM categories: " + ", ".join(f"{k}={v}" for k, v in sorted(osm_by_category.items())))
    print("  Power lines   : " + ", ".join(f"{k}={v}" for k, v in sorted(power_line_types.items())))
    print("  Power nodes   : " + ", ".join(f"{k}={v}" for k, v in sorted(power_node_types.items())))
    return (
        prow_count,
        osm_count,
        osm_by_category,
        power_line_count,
        power_node_count,
        power_line_types,
        power_node_types,
    )


# --------------------------------------------------------------------------
# Sanity
# --------------------------------------------------------------------------
def distance_metres(geometry, lat: float, lon: float) -> float:
    point = Point(lon, lat)
    nearest = geometry.interpolate(geometry.project(point))
    # Shapely's project/interpolate give the nearest point on the line cheaply
    dx = (nearest.x - lon) * METRES_PER_DEGREE * math.cos(math.radians(lat))
    dy = (nearest.y - lat) * METRES_PER_DEGREE
    return math.hypot(dx, dy)


def sanity_check(database: Path, lat: float, lon: float) -> None:
    connection = sqlite3.connect(database)
    cursor = connection.cursor()

    prow_total = cursor.execute("SELECT COUNT(*) FROM prow_routes").fetchone()[0]
    osm_total = cursor.execute("SELECT COUNT(*) FROM osm_ways").fetchone()[0]
    power_line_total = cursor.execute("SELECT COUNT(*) FROM power_lines").fetchone()[0]
    power_node_total = cursor.execute("SELECT COUNT(*) FROM power_nodes").fetchone()[0]
    prow_types = cursor.execute(
        "SELECT route_type, COUNT(*) FROM prow_routes GROUP BY route_type ORDER BY route_type"
    ).fetchall()
    osm_categories = cursor.execute(
        "SELECT category, COUNT(*) FROM osm_ways GROUP BY category ORDER BY category"
    ).fetchall()

    print("\n=== DATABASE ===")
    print(f"PROW routes    : {prow_total}")
    for route_type, count in prow_types:
        print(f"  {route_type:18s} {count}")
    print(f"OSM access ways: {osm_total}")
    for category, count in osm_categories:
        print(f"  {category:18s} {count}")
    print(f"Power lines    : {power_line_total}")
    print(f"Power nodes    : {power_node_total}")
    print(f"Size           : {database.stat().st_size / (1024 * 1024):.2f} MB")

    gx = math.floor(lon / GRID_CELL)
    gy = math.floor(lat / GRID_CELL)

    def nearest(sql: str, span: int) -> tuple[float, str]:
        rows = cursor.execute(
            sql, (gx - span, gx + span, gy - span, gy + span)
        ).fetchall()
        best = (float("inf"), "none")
        for label, blob in rows:
            try:
                geometry = shapely_wkb.loads(blob)
            except Exception:
                continue
            distance = distance_metres(geometry, lat, lon)
            if distance < best[0]:
                best = (distance, label)
        return best

    prow_sql = (
        "SELECT ref_name || ' (' || route_type || ')', p.wkb FROM prow_routes p"
        " JOIN prow_grid g ON g.route_id = p.id"
        " WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?"
    )
    osm_sql = (
        "SELECT category || ' ' || COALESCE(name, ''), o.wkb FROM osm_ways o"
        " JOIN osm_grid g ON g.way_id = o.id"
        " WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?"
    )

    # Runtime check window (3x3 cells) and a wide window for context
    near_prow = nearest(prow_sql, 1)
    wide_prow = nearest(prow_sql, 12)
    near_osm = nearest(osm_sql, 1)

    print("\n=== SANITY (Scunthorpe) ===")
    print(f"Point                     : {lat:.4f}, {lon:.4f}  cell=({gx},{gy})")
    print(f"Nearest PROW in 3x3 cells : {near_prow[1]} at ~{near_prow[0]:.1f} m" if near_prow[1] != "none"
          else "Nearest PROW in 3x3 cells : none (rural routes, point is urban)")
    print(f"Nearest PROW (wide search) : {wide_prow[1]} at ~{wide_prow[0]:.1f} m")
    print(f"Nearest OSM way 3x3 cells : {near_osm[1]} at ~{near_osm[0]:.1f} m")

    connection.close()


# --------------------------------------------------------------------------
# Entry point
# --------------------------------------------------------------------------
def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prow-dir", type=Path, help="local directory of PROW GeoJSON files")
    parser.add_argument("--osm-json", type=Path, help="local Overpass JSON response")
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT, help="output .db path")
    args = parser.parse_args()

    print("Loading Public Rights of Way")
    prow_sources = load_prow_sources(args.prow_dir)

    print("Loading OpenStreetMap access tags")
    osm_elements = fetch_overpass(args.osm_json)

    print("Building database")
    (
        prow_count,
        osm_count,
        _,
        power_line_count,
        power_node_count,
        _,
        _,
    ) = build_database(prow_sources, osm_elements, args.out)

    print(f"\nTotal PROW routes     : {prow_count}")
    print(f"Total OSM access ways : {osm_count}")
    print(f"Total power lines     : {power_line_count}")
    print(f"Total power nodes     : {power_node_count}")
    print(f"Database              : {args.out}")
    print(f"Final size            : {args.out.stat().st_size / (1024 * 1024):.2f} MB")

    sanity_check(args.out, 53.5880, -0.6540)


if __name__ == "__main__":
    main()
