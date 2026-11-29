"""Build the mid-range region seed from the official KMA grid workbook and zone workbook ZIPs."""
import argparse
import hashlib
import io
import re
import xml.etree.ElementTree as ET
import zipfile
from collections import defaultdict
from pathlib import Path

NS = {"s": "http://schemas.openxmlformats.org/spreadsheetml/2006/main"}

# KMA forecast-operations regulation Annex 1 and 2026-11-27 mid-range API guide, land code table.
LAND = {
    "서울특별시": "11B00000", "인천광역시": "11B00000", "경기도": "11B00000",
    "대전광역시": "11C20000", "세종특별자치시": "11C20000", "충청남도": "11C20000",
    "충청북도": "11C10000",
    "광주광역시": "11F20000", "전라남도": "11F20000", "전남광주통합특별시": "11F20000",
    "전북특별자치도": "11F10000",
    "대구광역시": "11H10000", "경상북도": "11H10000",
    "부산광역시": "11H20000", "울산광역시": "11H20000", "경상남도": "11H20000",
    "제주특별자치도": "11G00000",
}
WEST_GANGWON = set("양구군 영월군 원주시 인제군 정선군 철원군 춘천시 평창군 화천군 홍천군 횡성군".split())
EAST_GANGWON = set("강릉시 고성군 동해시 삼척시 속초시 양양군 태백시".split())
METRO = {
    "서울특별시": "서울", "인천광역시": "인천", "대전광역시": "대전",
    "세종특별자치시": "세종", "대구광역시": "대구", "부산광역시": "부산", "울산광역시": "울산",
}


def workbook_rows(path):
    with zipfile.ZipFile(path) as archive:
        (name,) = [name for name in archive.namelist() if name.endswith(".xlsx")]
        content = archive.read(name)
    with zipfile.ZipFile(io.BytesIO(content)) as workbook:
        shared = ET.fromstring(workbook.read("xl/sharedStrings.xml"))
        strings = ["".join(item.itertext()) for item in shared]
        sheet = ET.fromstring(workbook.read("xl/worksheets/sheet1.xml"))
    rows = []
    for row in sheet.findall(".//s:row", NS):
        values = {}
        for cell in row.findall("s:c", NS):
            value = cell.find("s:v", NS)
            if value is not None:
                column = cell.attrib["r"].rstrip("0123456789")
                values[column] = strings[int(value.text)] if cell.get("t") == "s" else value.text
        rows.append(values)
    return hashlib.sha256(content).hexdigest(), rows


def land_code(province, district, town):
    if province == "강원특별자치도":
        if district in WEST_GANGWON:
            return "11D10000"
        if district in EAST_GANGWON:
            return "11D20000"
        return None
    if province == "인천광역시":
        if district == "옹진군" and town in {"백령면", "대청면", "연평면"}:
            return None
        if district == "강화군" and town == "서도면":
            return None  # The workbook has no separate administrative row for Udo.
    if province == "경상북도" and district == "울릉군":
        return None
    return LAND.get(province)


def municipality(province, district, town):
    # Split only an official municipality + non-autonomous gu (e.g. 안산시상록구).
    district = re.sub(r"(?<=시).+구$", "", district)
    if province == "인천광역시" and district == "옹진군":
        return "백령도" if town == "백령면" else None
    if province == "경상북도" and district == "울릉군":
        return "독도" if town == "독도" else None
    if province == "제주특별자치도" or district in {"평창군", "영동군", "신안군", "순천시"}:
        # The guide lists other sites within these municipalities; no borough-to-site crosswalk.
        return None
    if district.endswith(("시", "군")):
        return re.sub(r"[시군]$", "", district)
    return METRO.get(province)


def sql_value(value):
    return "null" if value is None else "'" + value + "'"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("grid_zip", type=Path)
    parser.add_argument("zone_zip", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()

    grid_hash, grid_rows = workbook_rows(args.grid_zip)
    zone_hash, zone_rows = workbook_rows(args.zone_zip)
    rows = [row for row in grid_rows if row.get("A") == "kor" and row.get("E", "").strip()]
    assert len({row["B"] for row in rows}) == len(rows) and len(rows) > 3000
    sites = defaultdict(list)
    for row in zone_rows:
        if row.get("C") == "C" and re.fullmatch(r"[0-9A-Z]{8}", row["A"]):
            sites[row["B"]].append(row["A"])

    official_land = {row["A"] for row in zone_rows if row.get("C") == "A"}
    groups = defaultdict(list)
    for row in rows:
        province, district, town = row["C"], row.get("D", ""), row["E"]
        if province not in {*LAND, "강원특별자치도"}:
            raise ValueError(f"Unknown province: {province}")
        land = land_code(province, district, town)
        if land is not None and land not in official_land:
            raise ValueError(f"Unknown land zone: {land}")
        candidates = sites[municipality(province, district, town)]
        temp = candidates[0] if len(candidates) == 1 else None
        groups[land, temp].append(row["B"])

    lines = [
        "-- KMA V3 administrative grid workbook and 2025.12 forecast code workbook.",
        f"-- Grid workbook SHA256: {grid_hash}",
        f"-- Zone workbook SHA256: {zone_hash}",
        "-- Join reviewed national land zones and unique municipality temperature sites by administrative code.",
        "-- Reproduce: python3 scripts/build-mid-range-migration.py GRID.zip MID_GUIDE.zip this-file",
        "alter table weather_region add column mid_land_code varchar(8);",
        "alter table weather_region add column mid_temperature_code varchar(8);",
        "",
        "with official_codes(land_code, temperature_code, admin_codes) as (values",
    ]
    entries = []
    for (land, temp), codes in sorted(groups.items(), key=lambda entry: tuple(code or "" for code in entry[0])):
        if land is None and temp is None:
            continue
        sorted_codes = sorted(codes)
        buckets = [sorted_codes[i:i + 6] for i in range(0, len(sorted_codes), 6)]
        array = ",\n        ".join(",".join(map(sql_value, bucket)) for bucket in buckets)
        entries.append(f"    ({sql_value(land)}, {sql_value(temp)}, array[\n        {array}])")
    lines.extend([",\n".join(entries), ")", "update weather_region region",
                  "set mid_land_code = codes.land_code, mid_temperature_code = codes.temperature_code",
                  "from official_codes codes", "where region.admin_code = any(codes.admin_codes);"])
    args.output.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"total={len(rows)} land={sum(len(ids) for (land, _), ids in groups.items() if land)} "
          f"temperature={sum(len(ids) for (_, temp), ids in groups.items() if temp)} "
          f"land_zones={len({land for land, _ in groups if land})} "
          f"temperature_sites={len({temp for _, temp in groups if temp})}")


if __name__ == "__main__":
    main()
