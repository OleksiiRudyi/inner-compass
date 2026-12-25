# Road map for snapping (app/src/main/assets/roads.bin)

Kyiv and suburbs (29.9-31.3 E, 50.1-50.8 N), Overture Maps release 2026-12-16.0, which is built from
OpenStreetMap. Data © OpenStreetMap contributors, ODbL.

    pip install pyarrow shapely
    python3 download.py 29.9 50.1 31.3 50.8 roads.parquet
    python3 build.py roads.parquet ../../app/src/main/assets/roads.bin

Contains everything a car can use, including service roads and courtyard driveways; no footpaths.
To refresh, change the release in download.py (Overture keeps only the newest ones online).
