# Third-party data notices

BoundaryChecker bundles third-party datasets in `app/src/main/assets/`. Those
datasets are **not** covered by the MIT licence in [LICENSE](LICENSE) — they stay
under their own upstream terms, including two commercial restrictions. This file
records the attribution and conditions required to redistribute them.

If you fork, rebuild, or ship this app, you must carry these notices forward.

| Bundled file | Source | Licence |
| --- | --- | --- |
| `inspire_plots.db` | HM Land Registry INSPIRE Index Polygons | Open Government Licence v3.0 |
| `airspace_zones.db` | NATS UK AIS UAS Flight Restrictions + OpenAIP UK airspace | Unrestricted use / **not for resale**; CC BY-NC 4.0 |
| `access_layers.db` | OpenStreetMap (Overpass), North Lincolnshire PROW via ROWMaps | ODbL 1.0; OGL v3.0 |
| `boundaries.geojson` | Synthetic sample polygon written for this project | MIT (same as code) |

`boundaries.geojson` is a synthetic placeholder polygon written for this project
and is not derived from any survey or third-party dataset.

---

## 1. HM Land Registry — INSPIRE Index Polygons

`app/src/main/assets/inspire_plots.db` is an adaptation of the HM Land Registry
INSPIRE Index Polygons dataset, converted from the source GML into a portable
SQLite database for offline use. The source data is available under the
[Open Government Licence v3.0](https://www.nationalarchives.gov.uk/doc/open-government-licence/version/3/),
which permits commercial and non-commercial reuse subject to attribution.

Required attribution statement:

> This information is subject to Crown copyright and database rights 2026 and is reproduced with the permission of HM Land Registry.

## 2. Ordnance Survey — polygon geometry

The INSPIRE polygons include associated geometry (x, y coordinates) whose rights
sit with Ordnance Survey. Required statement:

> The polygons (including the associated geometry, namely x, y co-ordinates) are subject to Crown copyright and database rights 2026 Ordnance Survey AC0000851063.

Source conditions:
<https://use-land-property-data.service.gov.uk/datasets/inspire>

## 3. OpenAIP — UK airspace

`app/src/main/assets/airspace_zones.db` includes UK airspace derived from
[OpenAIP](https://www.openaip.net/), licensed under the
[Creative Commons Attribution-NonCommercial 4.0 International licence](https://creativecommons.org/licenses/by-nc/4.0/).

Required attribution:

> Data used comes from openAIP and is licensed under the Creative Commons Attribution-NonCommercial 4.0 International License. Visit https://www.openaip.net and contribute to better aviation data, free for everyone to use and share.

**This data is NonCommercial.** It may not be used in a way primarily intended
for or directed towards commercial advantage or monetary compensation, and it may
not be sold as data. This restriction applies to the OpenAIP-derived records in
`airspace_zones.db` and is inherited by anyone who redistributes this repository.
See <https://www.openaip.net/legal> for the full conditions.

## 4. OpenStreetMap — ODbL 1.0

`app/src/main/assets/access_layers.db` contains data derived from
OpenStreetMap, extracted via the Overpass API and reformatted into SQLite.
OpenStreetMap data is licensed under the
[Open Data Commons Open Database License (ODbL) 1.0](https://opendatacommons.org/licenses/odbl/1-0/).

Required attribution:

> © OpenStreetMap contributors. Data available under the Open Database License.

See <https://www.openstreetmap.org/copyright>.

Because `access_layers.db` is a Derivative Database under the ODbL, it is
redistributed here under the ODbL and must remain available under those terms.
It cannot be relicensed under the MIT licence.

## 5. North Lincolnshire Council Public Rights of Way — ROWMaps

The rights-of-way layer in `access_layers.db` is derived from North Lincolnshire
Council public rights of way data published via [ROWMaps](https://www.rowmaps.com/),
released under the Open Government Licence v3.0.

> Contains public sector information licensed under the Open Government Licence v3.0.

## 6. NATS UK AIS — UAS Flight Restrictions

`app/src/main/assets/airspace_zones.db` also contains the NATS UK AIS UAS Flight
Restrictions dataset (ENR 5.1 prohibited, restricted and danger areas, including
aerodrome Flight Restriction Zones). Its published ISO 19115 metadata record
states access and usage restrictions as **Unrestricted**, with:

> Restrictions: Use limitations: For aviation use only. Commercial restrictions: Not for resale.

Source: <https://nats-uk.ead-it.com/cms-nats/opencms/en/uas-restriction-zones>
and <https://nats-uk.ead-it.com/cms-nats/opencms/en/Publications/digital-datasets>

This is not an open licence. It permits use and redistribution, but forbids
resale of the dataset.

---

## Runtime services (not bundled in this repository)

These are queried at runtime and no data is redistributed from them:

- **Open-Meteo** — weather forecast, CC BY 4.0 — <https://open-meteo.com/>
- **postcodes.io** — postcode lookup — <https://postcodes.io/>
- **Nominatim / OpenStreetMap** — place search, ODbL — <https://www.openstreetmap.org/copyright>
- **MapLibre + OpenFreeMap** — base map tiles and style
- **Esri / Maxar / Earthstar Geographics** — satellite imagery basemap
- **NATS PIB** — live NOTAM feed, subject to NATS terms

## Rebuilding the datasets

`scripts/build_inspire_db.py`, `scripts/build_airspace_db.py` and
`scripts/build_access_layers_db.py` re-download the upstream sources. The terms
above apply to any rebuilt database exactly as they do to the committed files.
