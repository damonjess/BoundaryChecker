#!/usr/bin/env python3
"""
Build app/src/main/assets/access_layers.db containing:
  * North Lincolnshire Public Rights of Way (ROWMaps GeoJSON, EPSG:4326)
  * OpenStreetMap access-tagged roads and paths (Overpass API, EPSG:4326)
  * OpenStreetMap public pedestrian ways: footways, paths, pavements,
    alleyways, steps and cycleways (Overpass API, EPSG:4326)
  * Overhead power lines and pylon / pole / mast hazards (Overpass API)
  * North Lincolnshire Council Section 36(6) List of Streets matched onto
    OpenStreetMap drivable roads -> adopted_roads
  * OpenStreetMap public parks / recreation grounds / nature reserves /
    commons / village greens -> public_spaces

    .venv/bin/python scripts/build_access_layers_db.py
    .venv/bin/python scripts/build_access_layers_db.py --prow-dir /path/to/geojson
    .venv/bin/python scripts/build_access_layers_db.py --osm-json /path/to/overpass.json
    .venv/bin/python scripts/build_access_layers_db.py --osm-pbf /path/to/extract.osm.pbf
    .venv/bin/python scripts/build_access_layers_db.py --streets-csv /path/to/streets.csv

Requires shapely (see .venv). The database is separate from inspire_plots.db so
the Land Registry GML never has to be reprocessed when these layers change.

The council List of Streets is fetched from the council's own data service
(https://map.northlincs.gov.uk/getdata.aspx, dataset nlc_listofstreets) which
backs https://www.northlincs.gov.uk/roads-paths-and-transport/list-of-streets/.
If the service is unreachable, download the CSV from that page and pass it with
--streets-csv.

OpenStreetMap data is normally taken from Overpass. Some networks block the
public Overpass mirrors; --osm-pbf accepts a Geofabrik / OSM-France .osm.pbf
extract covering the bbox and applies exactly the same tag filters in Python.
"""

from __future__ import annotations

import argparse
import csv
import json
import math
import re
import sqlite3
import sys
import urllib.parse
import urllib.request
from pathlib import Path
from xml.etree import ElementTree  # noqa: F401  (kept for parity with the INSPIRE script)

try:
    from shapely.geometry import LineString, MultiLineString, MultiPolygon, Point, Polygon, box
    from shapely import wkb as shapely_wkb
except ImportError:  # pragma: no cover
    sys.exit(
        "Missing dependencies. Install them into the venv first:\n"
        "  python3 -m pip --python .venv/bin/python install shapely"
    )

try:  # optional: only needed for --osm-pbf
    import osmium
except ImportError:  # pragma: no cover
    osmium = None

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
BBOX_SHAPE = box(BBOX[1], BBOX[0], BBOX[3], BBOX[2])  # (west, south, east, north)
GRID_CELL = 0.005
METRES_PER_DEGREE = 111_320.0

# --------------------------------------------------------------------------
# North Lincolnshire List of Streets (Highways Act 1980 s36(6))
# --------------------------------------------------------------------------
COUNCIL_PAGE = "https://www.northlincs.gov.uk/roads-paths-and-transport/list-of-streets/"
# DataTables backing store used by the page's own JavaScript.
COUNCIL_STREETS_URL = (
    "https://map.northlincs.gov.uk/getdata.aspx?requesttype=json&Type=data"
    "&ds=nlc_listofstreets&select=usrn,description,loc,town"
    "&filter=^road_status_code^='1'&order=description"
)
# Fallback: the page also fronts this script, whose AJAX URL is the one above.
COUNCIL_STREETS_SCRIPT = (
    "https://s.northlincs.gov.uk/scripts/northlincs/listofstreets/index.js"
)

# Matched onto the List of Streets. Any occurrence is expanded to the long form
# so "ST JOHNS RD" and "Saint Johns Road" compare the same once normalised.
STREET_ABBREVIATIONS = {
    "RD": "ROAD",
    "ST": "STREET",
    "AVE": "AVENUE",
    "AV": "AVENUE",
    "LN": "LANE",
    "DR": "DRIVE",
    "CL": "CLOSE",
    "CT": "COURT",
    "CRES": "CRESCENT",
    "WAY": "WAY",
    "PL": "PLACE",
    "GDNS": "GARDENS",
    "TER": "TERRACE",
    "SQ": "SQUARE",
}

# Entries the council uses to describe a route rather than to name a street.
# They are kept out of the lookup table so a bare "FOOTPATH" / "UNNAMED ROAD"
# entry can never mark an arbitrary OSM way as adopted.
GENERIC_STREET_KEYS = {
    "ROAD",
    "ROADS",
    "STREET",
    "LANE",
    "PATH",
    "PATHS",
    "FOOTPATH",
    "FOOTPATHS",
    "FOOTWAY",
    "BRIDLEWAY",
    "TRACK",
    "BYWAY",
    "CYCLEWAY",
    "ACCESS ROAD",
    "ACCESS TRACK",
    "LINK ROAD",
    "LINK ROADS",
    "SLIP ROAD",
    "SLIP ROADS",
    "SERVICE ROAD",
    "UNNAMED ROAD",
    "UNNAMED",
}

# --------------------------------------------------------------------------
# OSM tag filters
# --------------------------------------------------------------------------
DRIVABLE_HIGHWAYS = {
    "motorway",
    "trunk",
    "primary",
    "secondary",
    "tertiary",
    "unclassified",
    "residential",
    "living_street",
    "service",
}

# Ways carrying any of these are not part of the public highway network.
EXCLUDED_HIGHWAY_ACCESS = {
    "private",
    "no",
    "customers",
    "delivery",
    "agricultural",
    "forestry",
}

# Numbered classified roads are maintained at public expense even when the
# council lists them only as "A18 FROM ... TO ...".
CLASSIFIED_HIGHWAYS = {"motorway", "trunk", "primary", "secondary", "tertiary"}
UK_CLASSIFIED_REF = re.compile(r"\b[ABM]\d{1,4}\b")

SPACE_LEISURE_TYPES = {"park", "recreation_ground", "nature_reserve", "common"}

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
# List of Streets normalisation
# --------------------------------------------------------------------------
def normalise_street_name(value: str) -> str:
    """Uppercase, strip punctuation and expand the common abbreviations."""
    text = (value or "").upper().replace("&", " AND ")
    # Keep letters/digits only, so "ST. JOHN'S" and "ST JOHNS" agree.
    text = re.sub(r"[^A-Z0-9]+", " ", text)
    tokens = [STREET_ABBREVIATIONS.get(token, token) for token in text.split()]
    return " ".join(tokens)


def street_name_keys(description: str) -> set[str]:
    """
    Lookup keys for one List of Streets row.

    The council writes long descriptions such as
    "A18 FROM JAQUES BANK TO A161" or "LINK ROAD BETWEEN ST MARYS LANE AND
    BECK HILL". The road name portion is everything before FROM / BETWEEN.
    """
    keys: set[str] = set()
    if not description:
        return keys

    full = normalise_street_name(description)
    if full:
        keys.add(full)

    upper = description.upper()
    for separator in (" FROM ", " BETWEEN "):
        index = upper.find(separator)
        if index > 0:
            head = normalise_street_name(description[:index])
            if head:
                keys.add(head)
    return keys


def build_street_index(rows: list[tuple[str, str]]) -> set[str]:
    index: set[str] = set()
    for description, _town in rows:
        for key in street_name_keys(description):
            if not key or key in GENERIC_STREET_KEYS:
                continue
            if len(key.replace(" ", "")) < 3:
                continue
            index.add(key)
    return index


def load_council_streets(csv_path: Path | None) -> list[tuple[str, str]]:
    """Return [(street_name, town), ...] from a local CSV or the council feed."""
    if csv_path is not None:
        print(f"Reading List of Streets CSV {csv_path}")
        rows: list[tuple[str, str]] = []
        with csv_path.open(newline="", encoding="utf-8-sig") as handle:
            reader = csv.DictReader(handle)
            fields = {name.strip().lower(): name for name in (reader.fieldnames or [])}
            name_field = (
                fields.get("street name")
                or fields.get("street_name")
                or fields.get("description")
                or fields.get("name")
            )
            town_field = fields.get("town") or fields.get("locality") or fields.get("loc")
            if name_field is None:
                sys.exit(
                    "Streets CSV needs a 'Street Name' (or 'description') column; "
                    f"found {reader.fieldnames}"
                )
            for record in reader:
                name = (record.get(name_field) or "").strip()
                town = (record.get(town_field) or "").strip() if town_field else ""
                if name:
                    rows.append((name, town))
        print(f"  {len(rows)} streets")
        return rows

    print(f"Fetching List of Streets from {COUNCIL_STREETS_URL}")
    try:
        payload = json.loads(http_get(COUNCIL_STREETS_URL, timeout=120))
        data = payload.get("data") or []
        rows = []
        for record in data:
            # [usrn, description, locality, town]
            if isinstance(record, (list, tuple)) and len(record) >= 2:
                name = str(record[1] or "").strip()
                town = str(record[3] or "").strip() if len(record) > 3 else ""
                if name:
                    rows.append((name, town))
        if rows:
            print(f"  {len(rows)} streets")
            return rows
        raise RuntimeError("council feed returned no rows")
    except Exception as error:  # noqa: BLE001 - any network/parse failure
        sys.exit(
            "Could not read the North Lincolnshire List of Streets "
            f"({error}).\nDownload the CSV from {COUNCIL_PAGE} and re-run with "
            "--streets-csv /path/to/streets.csv"
        )


def is_drivable_way(tags: dict) -> bool:
    if tags.get("highway") not in DRIVABLE_HIGHWAYS:
        return False
    if tags.get("access") in EXCLUDED_HIGHWAY_ACCESS:
        return False
    return True


def adopted_match_source(tags: dict, street_index: set[str]) -> str | None:
    """
    'list_of_streets' when the OSM name appears on the council list,
    'classified_ref' for a numbered A/B/M road, else None.

    An unnamed service road or a retail park spine never matches: it has no
    name on the List of Streets and no classified ref.
    """
    name = tags.get("name")
    if name:
        for key in street_name_keys(name):
            if key in street_index:
                return "list_of_streets"

    if tags.get("highway") in CLASSIFIED_HIGHWAYS:
        ref = (tags.get("ref") or "").upper()
        if UK_CLASSIFIED_REF.search(ref):
            return "classified_ref"
    return None


def public_space_type(tags: dict) -> str | None:
    """leisure=park/recreation_ground/nature_reserve/common or landuse=village_green."""
    if tags.get("access") in ("private", "no"):
        return None
    leisure = tags.get("leisure")
    if leisure in SPACE_LEISURE_TYPES:
        return leisure
    if tags.get("landuse") == "village_green":
        return "village_green"
    return None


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
        "[out:json][timeout:300];\n"
        "(\n"
        f'  way["highway"]["access"~"^(private|no|customers|delivery|destination|'
        f'permissive|agricultural|forestry)$"]{bbox};\n'
        f'  way["highway"]["foot"~"^(private|no|permissive)$"]{bbox};\n'
        f'  way["highway"~"^(footway|path|pedestrian|steps|cycleway)$"]'
        f'["access"!~"^(private|no)$"]["foot"!~"^(private|no)$"]{bbox};\n'
        f'  way["power"~"^(line|minor_line)$"]{bbox};\n'
        f'  node["power"~"^(tower|pole)$"]{bbox};\n'
        f'  node["man_made"~"^(mast|tower)$"]["tower:type"!="bell_tower"]{bbox};\n'
        # Adopted-road candidates: every drivable named / numbered way.
        f'  way["highway"~"^(motorway|trunk|primary|secondary|tertiary|unclassified|'
        f'residential|living_street|service)$"]'
        f'["access"!~"^(private|no|customers|delivery|agricultural|forestry)$"]{bbox};\n'
        # Public parks and open access green space.
        f'  way["leisure"~"^(park|recreation_ground|nature_reserve|common)$"]'
        f'["access"!~"^(private|no)$"]{bbox};\n'
        f'  relation["leisure"~"^(park|recreation_ground|nature_reserve|common)$"]'
        f'["access"!~"^(private|no)$"]{bbox};\n'
        f'  way["landuse"="village_green"]["access"!~"^(private|no)$"]{bbox};\n'
        f'  relation["landuse"="village_green"]["access"!~"^(private|no)$"]{bbox};\n'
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
            raw = http_post_form(endpoint, {"data": query}, timeout=420)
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
    sys.exit(
        f"Overpass unavailable: {last_error}\n"
        "Download a Geofabrik / OSM-France .osm.pbf extract for the bbox and "
        "re-run with --osm-pbf /path/to/extract.osm.pbf"
    )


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


def stitch_rings(segments: list[list[tuple[float, float]]]) -> list[list[tuple[float, float]]]:
    """Join way segments end to end into closed rings."""
    remaining = [list(segment) for segment in segments if len(segment) >= 2]
    rings: list[list[tuple[float, float]]] = []
    while remaining:
        current = remaining.pop(0)
        extended = True
        while current[0] != current[-1] and extended and remaining:
            extended = False
            for index, other in enumerate(remaining):
                if other[0] == current[-1]:
                    current.extend(other[1:])
                elif other[-1] == current[-1]:
                    current.extend(list(reversed(other))[1:])
                elif other[-1] == current[0]:
                    current = other[:-1] + current
                elif other[0] == current[0]:
                    current = list(reversed(other))[:-1] + current
                else:
                    continue
                remaining.pop(index)
                extended = True
                break
        if len(current) >= 4 and current[0] == current[-1]:
            rings.append(current)
    return rings


def geometry_from_relation(element: dict) -> Polygon | MultiPolygon | None:
    """Assemble an Overpass multipolygon relation (out geom) into polygons."""
    outer_segments: list[list[tuple[float, float]]] = []
    inner_segments: list[list[tuple[float, float]]] = []
    for member in element.get("members") or []:
        if member.get("type") != "way":
            continue
        points = [
            (float(point["lon"]), float(point["lat"]))
            for point in member.get("geometry") or []
            if "lon" in point and "lat" in point
        ]
        if len(points) < 2:
            continue
        role = (member.get("role") or "outer").lower()
        (inner_segments if role == "inner" else outer_segments).append(points)

    outer_rings = stitch_rings(outer_segments)
    inner_rings = stitch_rings(inner_segments)
    polygons: list[Polygon] = []
    for ring in outer_rings:
        try:
            shell = Polygon(ring)
        except Exception:  # noqa: BLE001 - malformed rings are skipped
            continue
        holes = [inner for inner in inner_rings if shell.contains(Point(inner[0]))]
        try:
            polygon = Polygon(ring, holes)
            if not polygon.is_valid:
                polygon = polygon.buffer(0)
        except Exception:  # noqa: BLE001
            continue
        if isinstance(polygon, Polygon) and not polygon.is_empty:
            polygons.append(polygon)
    if not polygons:
        return None
    geometry = polygons[0] if len(polygons) == 1 else MultiPolygon(polygons)
    return geometry if not geometry.is_empty else None


def element_geometry(element: dict):
    """Shapely geometry for an element, from either source."""
    cached = element.get("_geometry")
    if cached is not None:
        return cached
    if element.get("type") == "relation":
        return geometry_from_relation(element)
    return geometry_from_overpass_way(element)


def geometry_from_osmium_area(area) -> Polygon | MultiPolygon | None:
    polygons: list[Polygon] = []
    for ring in area.outer_rings():
        shell = [(node.lon, node.lat) for node in ring]
        if len(shell) < 4:
            continue
        holes = []
        try:
            for inner in area.inner_rings(ring):
                coordinates = [(node.lon, node.lat) for node in inner]
                if len(coordinates) >= 4:
                    holes.append(coordinates)
        except Exception:  # noqa: BLE001 - unclosed inner ring
            holes = []
        try:
            polygon = Polygon(shell, holes)
            if not polygon.is_valid:
                polygon = polygon.buffer(0)
        except Exception:  # noqa: BLE001
            continue
        if isinstance(polygon, Polygon) and not polygon.is_empty:
            polygons.append(polygon)
    if not polygons:
        return None
    geometry = polygons[0] if len(polygons) == 1 else MultiPolygon(polygons)
    return geometry if not geometry.is_empty else None


def fetch_pbf(pbf_path: Path) -> list[dict]:
    """Apply the same tag filters to a local .osm.pbf extract."""
    if osmium is None:
        sys.exit(
            "pyosmium is needed for --osm-pbf. Install it first:\n"
            "  python3 -m pip --python .venv/bin/python install osmium"
        )

    print(f"Reading {pbf_path} (two passes, this takes a minute)")
    elements: list[dict] = []
    road_count = 0
    space_count = 0
    processor = osmium.FileProcessor(
        str(pbf_path), osmium.osm.NODE | osmium.osm.WAY | osmium.osm.RELATION
    ).with_locations().with_areas()

    for obj in processor:
        if obj.is_node():
            # Most of the ~20 M nodes carry no tags at all: skip them without
            # building a dictionary first.
            if not obj.tags:
                continue
            tags = {tag.k: tag.v for tag in obj.tags}
            if classify_power_node(tags) is None:
                continue
            if not (BBOX[0] <= obj.location.lat <= BBOX[2]):
                continue
            if not (BBOX[1] <= obj.location.lon <= BBOX[3]):
                continue
            elements.append(
                {
                    "type": "node",
                    "id": obj.id,
                    "tags": tags,
                    "lat": obj.location.lat,
                    "lon": obj.location.lon,
                }
            )
            continue

        tags = {tag.k: tag.v for tag in obj.tags}
        if obj.is_area():
            if public_space_type(tags) is None:
                continue
            geometry = geometry_from_osmium_area(obj)
            if geometry is None or not geometry.intersects(BBOX_SHAPE):
                continue
            elements.append(
                {
                    "type": "area",
                    "id": obj.id,
                    "tags": tags,
                    "_geometry": clip_to_bbox(geometry),
                }
            )
            space_count += 1
            continue

        if not obj.is_way():
            continue
        # Keep anything one of the builders below can use: access-tagged ways,
        # overhead lines, and every drivable way that may be adopted.
        if (
            classify_osm(tags) is None
            and tags.get("power") not in ("line", "minor_line")
            and not is_drivable_way(tags)
        ):
            continue
        try:
            coordinates = [(node.lon, node.lat) for node in obj.nodes]
        except osmium.InvalidLocationError:
            continue
        if len(coordinates) < 2:
            continue
        geometry = LineString(coordinates)
        if not geometry.intersects(BBOX_SHAPE):
            continue
        elements.append(
            {
                "type": "way",
                "id": obj.id,
                "tags": tags,
                "_geometry": clip_to_bbox(geometry),
            }
        )
        if is_drivable_way(tags):
            road_count += 1

    print(f"  {road_count} drivable ways, {space_count} public space polygons,"
          f" {len(elements)} elements total")
    return elements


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
CREATE TABLE adopted_roads (
    id           INTEGER PRIMARY KEY,
    osm_id       INTEGER,
    name         TEXT,
    ref          TEXT,
    highway      TEXT,
    match_source TEXT,
    min_lon      REAL,
    max_lon      REAL,
    min_lat      REAL,
    max_lat      REAL,
    wkb          BLOB
);
CREATE TABLE adopted_roads_grid (
    gx      INTEGER,
    gy      INTEGER,
    road_id INTEGER
);
CREATE TABLE public_spaces (
    id         INTEGER PRIMARY KEY,
    name       TEXT,
    space_type TEXT,
    min_lon    REAL,
    max_lon    REAL,
    min_lat    REAL,
    max_lat    REAL,
    wkb        BLOB
);
CREATE TABLE public_spaces_grid (
    gx       INTEGER,
    gy       INTEGER,
    space_id INTEGER
);
"""


# Grid cells are only ever queried inside the build bbox, so never index
# outside it. A handful of OSM ways (long-distance paths, route members) have
# bounding boxes spanning most of the county; without this clamp a single way
# can add millions of useless grid rows.
MIN_GX = math.floor(BBOX[1] / GRID_CELL)
MAX_GX = math.floor(BBOX[3] / GRID_CELL)
MIN_GY = math.floor(BBOX[0] / GRID_CELL)
MAX_GY = math.floor(BBOX[2] / GRID_CELL)


def grid_cells(geometry):
    min_lon, min_lat, max_lon, max_lat = geometry.bounds
    gx_first = max(math.floor(min_lon / GRID_CELL), MIN_GX)
    gx_last = min(math.floor(max_lon / GRID_CELL), MAX_GX)
    gy_first = max(math.floor(min_lat / GRID_CELL), MIN_GY)
    gy_last = min(math.floor(max_lat / GRID_CELL), MAX_GY)
    for gx in range(gx_first, gx_last + 1):
        for gy in range(gy_first, gy_last + 1):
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
    street_index: set[str],
    output: Path,
) -> dict[str, int]:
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
        if element.get("type") == "relation":
            continue
        geometry = element_geometry(element)
        if not isinstance(geometry, (LineString, MultiLineString)):
            continue
        if geometry.is_empty:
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
    # Adopted roads: List of Streets matches + numbered classified roads
    # ------------------------------------------------------------------
    adopted_ids: set[int] = set()
    adopted_count = 0
    adopted_by_source: dict[str, int] = {}
    adopted_grid_rows: list[tuple[int, int, int]] = []
    for element in osm_elements:
        if element.get("type") not in (None, "way"):
            continue
        tags = element.get("tags") or {}
        if not is_drivable_way(tags):
            continue
        source = adopted_match_source(tags, street_index)
        if source is None:
            continue
        osm_id = element.get("id")
        if osm_id is None or osm_id in adopted_ids:
            continue
        geometry = element_geometry(element)
        if geometry is None or geometry.is_empty:
            continue
        if not geometry.intersects(BBOX_SHAPE):
            continue
        adopted_ids.add(osm_id)
        min_lon, min_lat, max_lon, max_lat = geometry.bounds
        cursor.execute(
            "INSERT INTO adopted_roads (osm_id, name, ref, highway, match_source,"
            " min_lon, max_lon, min_lat, max_lat, wkb)"
            " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (
                osm_id,
                tags.get("name"),
                tags.get("ref"),
                tags.get("highway"),
                source,
                min_lon,
                max_lon,
                min_lat,
                max_lat,
                geometry.wkb,
            ),
        )
        road_id = cursor.lastrowid
        for gx, gy in grid_cells(geometry):
            adopted_grid_rows.append((gx, gy, road_id))
        adopted_count += 1
        adopted_by_source[source] = adopted_by_source.get(source, 0) + 1

    cursor.executemany(
        "INSERT INTO adopted_roads_grid (gx, gy, road_id) VALUES (?, ?, ?)",
        adopted_grid_rows,
    )
    cursor.execute("CREATE INDEX idx_adopted_roads_grid ON adopted_roads_grid(gx, gy);")
    cursor.execute("CREATE INDEX idx_adopted_roads_osm ON adopted_roads(osm_id);")

    print(f"  adopted roads: {adopted_count} "
          + ", ".join(f"{k}={v}" for k, v in sorted(adopted_by_source.items())))

    # ------------------------------------------------------------------
    # Public parks / recreation grounds / nature reserves / village greens
    # ------------------------------------------------------------------
    space_count = 0
    space_by_type: dict[str, int] = {}
    space_grid_rows: list[tuple[int, int, int]] = []
    seen_spaces: set[tuple[str, int]] = set()
    for element in osm_elements:
        tags = element.get("tags") or {}
        space_type = public_space_type(tags)
        if space_type is None:
            continue
        element_type = element.get("type") or "way"
        if element_type not in ("way", "area", "relation"):
            continue
        key = (element_type, element.get("id"))
        if key in seen_spaces:
            continue
        geometry = element_geometry(element)
        if geometry is None or geometry.is_empty:
            continue
        if not geometry.intersects(BBOX_SHAPE):
            continue
        polygon = geometry
        if not isinstance(polygon, (Polygon, MultiPolygon)):
            # A closed way is fine; a stray line is not a space.
            continue
        try:
            polygon = polygon.simplify(0.00002, preserve_topology=True)
        except Exception:  # noqa: BLE001
            continue
        if polygon.is_empty or not isinstance(polygon, (Polygon, MultiPolygon)):
            continue
        seen_spaces.add(key)
        min_lon, min_lat, max_lon, max_lat = polygon.bounds
        cursor.execute(
            "INSERT INTO public_spaces (name, space_type, min_lon, max_lon,"
            " min_lat, max_lat, wkb) VALUES (?, ?, ?, ?, ?, ?, ?)",
            (
                tags.get("name"),
                space_type,
                min_lon,
                max_lon,
                min_lat,
                max_lat,
                polygon.wkb,
            ),
        )
        space_id = cursor.lastrowid
        for gx, gy in grid_cells(polygon):
            space_grid_rows.append((gx, gy, space_id))
        space_count += 1
        space_by_type[space_type] = space_by_type.get(space_type, 0) + 1

    cursor.executemany(
        "INSERT INTO public_spaces_grid (gx, gy, space_id) VALUES (?, ?, ?)",
        space_grid_rows,
    )
    cursor.execute("CREATE INDEX idx_public_spaces_grid ON public_spaces_grid(gx, gy);")

    print(f"  public spaces: {space_count} "
          + ", ".join(f"{k}={v}" for k, v in sorted(space_by_type.items())))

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
        geometry = element_geometry(element)
        if not isinstance(geometry, (LineString, MultiLineString)):
            continue
        if geometry.is_empty:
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
    return {
        "prow": prow_count,
        "osm": osm_count,
        "power_lines": power_line_count,
        "power_nodes": power_node_count,
        "adopted_roads": adopted_count,
        "public_spaces": space_count,
    }


# --------------------------------------------------------------------------
# Sanity
# --------------------------------------------------------------------------
def clip_to_bbox(geometry):
    """Trim a geometry to the build bbox so stored WKB stays small."""
    try:
        clipped = geometry.intersection(BBOX_SHAPE)
    except Exception:  # noqa: BLE001 - self-intersecting imports
        return geometry
    if clipped.is_empty:
        return geometry
    if isinstance(clipped, (LineString, MultiLineString, Polygon, MultiPolygon)):
        return clipped
    parts = [
        part
        for part in getattr(clipped, "geoms", [])
        if isinstance(part, (LineString, Polygon))
    ]
    if not parts:
        return geometry
    if all(isinstance(part, LineString) for part in parts):
        return parts[0] if len(parts) == 1 else MultiLineString(parts)
    polygons = [part for part in parts if isinstance(part, Polygon)]
    return polygons[0] if len(polygons) == 1 else MultiPolygon(polygons)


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
    adopted_total = cursor.execute("SELECT COUNT(*) FROM adopted_roads").fetchone()[0]
    space_total = cursor.execute("SELECT COUNT(*) FROM public_spaces").fetchone()[0]
    prow_types = cursor.execute(
        "SELECT route_type, COUNT(*) FROM prow_routes GROUP BY route_type ORDER BY route_type"
    ).fetchall()
    osm_categories = cursor.execute(
        "SELECT category, COUNT(*) FROM osm_ways GROUP BY category ORDER BY category"
    ).fetchall()
    adopted_sources = cursor.execute(
        "SELECT match_source, COUNT(*) FROM adopted_roads"
        " GROUP BY match_source ORDER BY match_source"
    ).fetchall()
    space_types = cursor.execute(
        "SELECT space_type, COUNT(*) FROM public_spaces GROUP BY space_type ORDER BY space_type"
    ).fetchall()

    print("\n=== DATABASE ===")
    print(f"PROW routes    : {prow_total}")
    for route_type, count in prow_types:
        print(f"  {route_type:18s} {count}")
    print(f"OSM access ways: {osm_total}")
    for category, count in osm_categories:
        print(f"  {category:18s} {count}")
    print(f"Adopted roads  : {adopted_total}")
    for source, count in adopted_sources:
        print(f"  {source:18s} {count}")
    print(f"Public spaces  : {space_total}")
    for space_type, count in space_types:
        print(f"  {space_type:18s} {count}")
    print(f"Power lines    : {power_line_total}")
    print(f"Power nodes    : {power_node_total}")
    print(f"Size           : {database.stat().st_size / (1024 * 1024):.2f} MB")

    cursor.execute("CREATE TEMP TABLE IF NOT EXISTS _adopted_ids (osm_id INTEGER PRIMARY KEY)")
    cursor.execute("DELETE FROM _adopted_ids")
    cursor.execute("INSERT OR IGNORE INTO _adopted_ids (osm_id) SELECT osm_id FROM adopted_roads")

    print("\n=== ADOPTED ROAD MATCHING ===")
    for want in ("RUGBY ROAD", "QUEENSWAY", "A18"):
        rows = cursor.execute(
            "SELECT COUNT(*), MAX(match_source) FROM adopted_roads"
            " WHERE UPPER(COALESCE(name, ref, '')) = ?",
            (want,),
        ).fetchone()
        print(f"  {want:12s} -> {rows[0]} adopted way(s) ({rows[1] or 'none'})")

    unnamed = cursor.execute(
        "SELECT COUNT(*) FROM adopted_roads WHERE name IS NULL AND ref IS NULL"
    ).fetchone()[0]
    print(f"  Unnamed adopted ways (must be 0): {unnamed}")
    service_refs = cursor.execute(
        "SELECT COUNT(*) FROM adopted_roads"
        " WHERE highway = 'service' AND match_source = 'classified_ref'"
    ).fetchone()[0]
    print(f"  Service ways counted as classified (must be 0): {service_refs}")

    # Retail park car park aisles within ~2 km of Scunthorpe town centre.
    print("  Car park aisles near Scunthorpe town centre (53.5880, -0.6540):")
    gx = math.floor(-0.6540 / GRID_CELL)
    gy = math.floor(53.5880 / GRID_CELL)
    rows = cursor.execute(
        """
        SELECT o.name, o.highway, o.access_tag,
               EXISTS(SELECT 1 FROM _adopted_ids a WHERE a.osm_id = o.osm_id) AS adopted
        FROM osm_ways o
        JOIN (SELECT DISTINCT way_id FROM osm_grid
              WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?) g ON g.way_id = o.id
        WHERE o.highway = 'service'
        ORDER BY adopted DESC, o.name
        LIMIT 8
        """,
        (gx - 4, gx + 4, gy - 4, gy + 4),
    ).fetchall()
    if not rows:
        print("    no service ways in the window")
    for name, highway, access, adopted in rows:
        print(
            f"    {name or '(unnamed)':38s} highway={highway:8s}"
            f" access={access or '-':10s} adopted={'YES' if adopted else 'no'}"
        )

    print("\n=== PUBLIC SPACES ===")
    for name, space_type in cursor.execute(
        "SELECT name, space_type FROM public_spaces"
        " WHERE name IS NOT NULL ORDER BY RANDOM() LIMIT 5"
    ):
        print(f"  {name} ({space_type})")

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
    adopted_sql = (
        "SELECT COALESCE(name, ref, 'unnamed') || ' (' || match_source || ')', a.wkb"
        " FROM adopted_roads a JOIN adopted_roads_grid g ON g.road_id = a.id"
        " WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?"
    )

    # Runtime check window (3x3 cells) and a wide window for context
    near_prow = nearest(prow_sql, 1)
    wide_prow = nearest(prow_sql, 12)
    near_osm = nearest(osm_sql, 1)
    near_adopted = nearest(adopted_sql, 1)

    print("\n=== SANITY (Scunthorpe) ===")
    print(f"Point                     : {lat:.4f}, {lon:.4f}  cell=({gx},{gy})")
    print(f"Nearest PROW in 3x3 cells : {near_prow[1]} at ~{near_prow[0]:.1f} m" if near_prow[1] != "none"
          else "Nearest PROW in 3x3 cells : none (rural routes, point is urban)")
    print(f"Nearest PROW (wide search) : {wide_prow[1]} at ~{wide_prow[0]:.1f} m")
    print(f"Nearest OSM way 3x3 cells : {near_osm[1]} at ~{near_osm[0]:.1f} m")
    print(f"Nearest adopted road      : {near_adopted[1]} at ~{near_adopted[0]:.1f} m")

    connection.close()


# --------------------------------------------------------------------------
# Entry point
# --------------------------------------------------------------------------
def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prow-dir", type=Path, help="local directory of PROW GeoJSON files")
    parser.add_argument("--osm-json", type=Path, help="local Overpass JSON response")
    parser.add_argument(
        "--osm-pbf",
        type=Path,
        help="local .osm.pbf extract covering the bbox (used when Overpass is blocked)",
    )
    parser.add_argument(
        "--streets-csv",
        type=Path,
        help="local CSV of the List of Streets (Street Name, Town) instead of the council feed",
    )
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT, help="output .db path")
    args = parser.parse_args()

    print("Loading North Lincolnshire List of Streets")
    council_rows = load_council_streets(args.streets_csv)
    street_index = build_street_index(council_rows)
    print(f"  {len(street_index)} normalised street names indexed")

    print("Loading Public Rights of Way")
    prow_sources = load_prow_sources(args.prow_dir)

    if args.osm_pbf is not None:
        print("Loading OpenStreetMap data from the PBF extract")
        osm_elements = fetch_pbf(args.osm_pbf)
    else:
        print("Loading OpenStreetMap access tags")
        osm_elements = fetch_overpass(args.osm_json)

    print("Building database")
    stats = build_database(prow_sources, osm_elements, street_index, args.out)

    print(f"\nTotal PROW routes     : {stats['prow']}")
    print(f"Total OSM access ways : {stats['osm']}")
    print(f"Total adopted roads   : {stats['adopted_roads']}")
    print(f"Total public spaces   : {stats['public_spaces']}")
    print(f"Total power lines     : {stats['power_lines']}")
    print(f"Total power nodes     : {stats['power_nodes']}")
    print(f"Database              : {args.out}")
    print(f"Final size            : {args.out.stat().st_size / (1024 * 1024):.2f} MB")

    sanity_check(args.out, 53.5880, -0.6540)


if __name__ == "__main__":
    main()
