# Road map of Ukraine / Карта доріг України

The app's road map is in `app/src/main/assets/roads/`: one small file per square of 0.25° × 0.375° (about 28 × 27 km),
named `<row>_<column>.bin`. It covers Ukraine within its internationally recognised borders plus about 10 km.

- **Source:** [Overture Maps](https://overturemaps.org), release 2026-12-16.0; the roads come from OpenStreetMap.
- **What is in it:** everything a car can use, from motorways to courtyard driveways and field tracks. No footpaths.
- **Licence:** © OpenStreetMap contributors, [ODbL](https://opendatacommons.org/licenses/odbl/).

## Rebuild / Оновити

```
pip install pyarrow shapely
python3 tools/roads/build_ukraine.py 2026-12-16.0
```

Use the name of a newer [release](https://docs.overturemaps.org/release-calendar/) to get newer roads: Overture keeps only
the latest ones. It takes several minutes, needs internet and about 5 GB of memory, but no account, and replaces all the
squares. The file format is described at the top of `build_ukraine.py`; `RoadTiles.kt` reads it.

Карта складається з квадратів приблизно 28 × 27 км. Щоб оновити дороги, запусти дві команди вище з назвою нового випуску
Overture, а потім збери апку.
