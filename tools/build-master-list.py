#!/usr/bin/env python3
"""
Build the master list: every preacher, every source, every sermon the app ships.

Usage:
    python -I tools/build-master-list.py

Reads (the sources of truth):
    app/src/main/assets/kabod/*.kabod     what the app actually ships, item by item
    app/src/main/java/com/lofipod/app/data/Sources.kt
                                          which packs are Kabod packs (one preacher's
                                          numbered series) and which are Sermons by book
    tools/<book>-catalog.json             richer per-sermon fields for the Sermons by
                                          book packs (source, church, series, notes)
    tools/preachers.json                  hand-kept registry: each preacher's sources,
                                          how to enumerate and parse each one, guid
                                          rules, quirks, gaps, refresh recipe

Writes:
    tools/master-sermons.csv              one row per shipped sermon (UTF-8 with BOM so
                                          Excel opens it cleanly); diff-friendly
    tools/master-list.xlsx                the same plus Packs, Preachers, Sources and
                                          Hosts sheets, for reading

Run it after any pack rebuild (build-gospel-pack.py, a new Kabod pack) or registry
edit. It also warns when a preacher in a pack has no registry entry, or a registry
entry claims a pack he is not in.
"""

from __future__ import annotations

import csv
import glob
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter, defaultdict
from email.utils import parsedate_to_datetime

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOLS = os.path.join(ROOT, "tools")
PACKS = os.path.join(ROOT, "app", "src", "main", "assets", "kabod")
SOURCES_KT = os.path.join(ROOT, "app", "src", "main", "java", "com", "lofipod", "app", "data", "Sources.kt")
NS = {"kabod": "https://lofipod.app/ns/kabod/1", "itunes": "http://www.itunes.com/dtds/podcast-1.0.dtd"}
YT_ENC = re.compile(r"^lofipod-yt://video/([A-Za-z0-9_-]{11})")
YT_ART = re.compile(r"i\.ytimg\.com/vi/([A-Za-z0-9_-]{11})/")

CANON = [
    "Genesis", "Exodus", "Leviticus", "Numbers", "Deuteronomy", "Joshua", "Judges", "Ruth",
    "1 Samuel", "2 Samuel", "1 Kings", "2 Kings", "1 Chronicles", "2 Chronicles", "Ezra",
    "Nehemiah", "Esther", "Job", "Psalms", "Proverbs", "Ecclesiastes", "Song of Songs", "Isaiah",
    "Jeremiah", "Lamentations", "Ezekiel", "Daniel", "Hosea", "Joel", "Amos", "Obadiah", "Jonah",
    "Micah", "Nahum", "Habakkuk", "Zephaniah", "Haggai", "Zechariah", "Malachi", "Matthew",
    "Mark", "Luke", "John", "Acts", "Romans", "1 Corinthians", "2 Corinthians", "Galatians",
    "Ephesians", "Philippians", "Colossians", "1 Thessalonians", "2 Thessalonians", "1 Timothy",
    "2 Timothy", "Titus", "Philemon", "Hebrews", "James", "1 Peter", "2 Peter", "1 John",
    "2 John", "3 John", "Jude", "Revelation",
]

COLUMNS = ["Kind", "Pack", "Book", "Part", "Passage", "Start ch", "Start v", "End ch", "End v",
           "Preacher", "Title", "Date preached", "Minutes", "Source", "Church", "Series",
           "YouTube", "Guid", "Audio URL", "Notes"]


def sermons_by_book_ids() -> set[str]:
    s = open(SOURCES_KT, encoding="utf-8").read()
    block = s[s.index("val SERMONS_BY_BOOK"):]
    block = block[:block.index("\n    )\n")]
    return set(re.findall(r'"kabod://([^"]+)"', block))


def text(el, path):
    found = el.find(path, NS)
    return found.text.strip() if found is not None and found.text else None


def minutes(duration: str | None) -> int | None:
    if not duration:
        return None
    parts = [int(p) for p in duration.split(":") if p.isdigit()]
    secs = 0
    for p in parts:
        secs = secs * 60 + p
    return round(secs / 60) if secs else None


def load_catalogs() -> dict[str, dict]:
    by_guid = {}
    for path in glob.glob(os.path.join(TOOLS, "*-catalog.json")):
        try:
            items = json.load(open(path, encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if isinstance(items, list):
            for it in items:
                if isinstance(it, dict) and "guid" in it:
                    by_guid[it["guid"]] = it
    return by_guid


def read_packs():
    sbb = sermons_by_book_ids()
    catalog = load_catalogs()
    packs, rows = [], []
    for path in glob.glob(os.path.join(PACKS, "*.kabod")):
        ch = ET.parse(path).getroot().find("channel")
        pack_id = text(ch, "kabod:packId")
        book = text(ch, "kabod:bookOfBible") or ""
        kind = "Sermons by book" if pack_id in sbb else "Kabod pack"
        channel_speaker = text(ch, "kabod:speaker") or text(ch, "itunes:author")
        items = ch.findall("item")
        speakers = Counter()
        # A pack whose items all carry one pubDate uses it as a placeholder
        # (William Still's Hosea: 1965-01-01, dates not catalogued), so it
        # says nothing about when a sermon was preached.
        pub_dates = {text(it, "pubDate") for it in items}
        placeholder_dates = len(items) > 1 and len(pub_dates) == 1
        for it in items:
            guid = text(it, "guid")
            enc = it.find("enclosure")
            url = enc.get("url") if enc is not None else ""
            ref = it.find("kabod:scriptureRef", NS)
            art = it.find("itunes:image", NS)
            cat = catalog.get(guid, {})
            preacher = text(it, "kabod:speaker") or channel_speaker
            speakers[preacher] += 1
            date = cat.get("datePreached")
            if not date and text(it, "pubDate") and not placeholder_dates:
                try:
                    date = parsedate_to_datetime(text(it, "pubDate")).date().isoformat()
                except (TypeError, ValueError):
                    date = None
            yt = YT_ENC.match(url or "")
            yt_art = YT_ART.search(art.get("href", "")) if art is not None else None
            youtube = (f"only: {yt.group(1)}" if yt else f"copy: {yt_art.group(1)}" if yt_art else "")
            rows.append({
                "Kind": kind,
                "Pack": pack_id,
                "Book": book,
                "Part": "" if kind == "Sermons by book" else (text(it, "kabod:partNumber") or ""),
                "Passage": text(it, "kabod:scripture") or "",
                "Start ch": ref.get("startCh") if ref is not None else "",
                "Start v": ref.get("startV") if ref is not None else "",
                "End ch": ref.get("endCh") if ref is not None else "",
                "End v": ref.get("endV") if ref is not None else "",
                "Preacher": preacher or "",
                "Title": text(it, "title") or "",
                "Date preached": date or "",
                "Minutes": minutes(text(it, "itunes:duration")) or "",
                "Source": cat.get("source") or text(ch, "kabod:audioHost") or text(ch, "kabod:sourceSite") or "",
                "Church": cat.get("church") or text(ch, "kabod:church") or "",
                # A Kabod pack's title is its series; a Sermons by book
                # pack's title is the app's collection name, not a series.
                "Series": cat.get("series") or ("" if kind == "Sermons by book" else text(ch, "title")) or "",
                "YouTube": youtube,
                "Guid": guid or "",
                "Audio URL": url,
                "Notes": " ".join(cat.get("notes") or []),
                "_order": int(text(it, "kabod:partNumber") or 0),
            })
        packs.append({
            "Kind": kind, "Pack": pack_id, "Title": text(ch, "title") or "", "Book": book,
            "Sermons": len(items),
            "Preachers": ", ".join(f"{p} ({n})" for p, n in speakers.most_common()),
            "Source site": text(ch, "kabod:sourceSite") or "",
            "Version": text(ch, "kabod:packVersion") or "",
            "Revised": text(ch, "kabod:packRevisionDate") or "",
            "File": os.path.relpath(path, ROOT).replace("\\", "/"),
        })
    canon = {b: i for i, b in enumerate(CANON)}
    kind_order = {"Kabod pack": 0, "Sermons by book": 1}
    packs.sort(key=lambda p: (kind_order[p["Kind"]], canon.get(p["Book"], 99), p["Pack"]))
    pack_pos = {p["Pack"]: i for i, p in enumerate(packs)}
    rows.sort(key=lambda r: (pack_pos[r["Pack"]], r["_order"]))
    for r in rows:
        r.pop("_order")
    return packs, rows


def load_registry():
    path = os.path.join(TOOLS, "preachers.json")
    if not os.path.exists(path):
        return {"preachers": [], "hosts": []}
    return json.load(open(path, encoding="utf-8"))


def check_registry(registry, rows):
    in_packs = defaultdict(Counter)
    for r in rows:
        in_packs[r["Preacher"]][r["Pack"]] += 1
    names = {p["name"] for p in registry.get("preachers", [])}
    warnings = []
    for preacher in sorted(in_packs):
        if preacher not in names:
            warnings.append(f"no registry entry for {preacher} ({dict(in_packs[preacher])})")
    for p in registry.get("preachers", []):
        claimed = {re.split(r"\s*\(", x)[0].strip() for x in p.get("packs", [])}
        actual = set(in_packs.get(p["name"], {}))
        for pack in sorted(claimed - actual):
            warnings.append(f"{p['name']}: registry lists {pack}, but no sermon of his is in it")
        for pack in sorted(actual - claimed):
            warnings.append(f"{p['name']}: is in {pack}, which his registry entry does not list")
    return in_packs, warnings


def write_csv(rows):
    out = os.path.join(TOOLS, "master-sermons.csv")
    with open(out, "w", encoding="utf-8-sig", newline="") as f:
        w = csv.DictWriter(f, fieldnames=COLUMNS, lineterminator="\n")
        w.writeheader()
        w.writerows(rows)
    return out


def write_xlsx(packs, rows, registry, in_packs):
    try:
        from openpyxl import Workbook
        from openpyxl.styles import Alignment, Font, PatternFill
        from openpyxl.utils import get_column_letter
    except ImportError:
        print("openpyxl not installed: skipped master-list.xlsx")
        return None
    wb = Workbook()

    def sheet(title, header, data, widths, wrap=()):
        ws = wb.create_sheet(title)
        ws.append(header)
        for row in data:
            ws.append([row.get(h, "") for h in header] if isinstance(row, dict) else list(row))
        for i, h in enumerate(header, 1):
            c = ws.cell(row=1, column=i)
            c.font = Font(bold=True, color="FFFFFF")
            c.fill = PatternFill("solid", fgColor="2B2E33")
            ws.column_dimensions[get_column_letter(i)].width = widths.get(h, 14)
        top = Alignment(vertical="top", wrap_text=True)
        for col in wrap:
            idx = header.index(col) + 1
            for (cell,) in ws.iter_rows(min_row=2, min_col=idx, max_col=idx):
                cell.alignment = top
        ws.freeze_panes = "B2" if title == "Sermons" else "A2"
        ws.auto_filter.ref = ws.dimensions
        return ws

    wb.remove(wb.active)
    pack_cols = ["Kind", "Pack", "Title", "Book", "Sermons", "Preachers", "Source site", "Version",
                 "Revised", "File"]
    sheet("Packs", pack_cols, packs,
          {"Kind": 16, "Pack": 30, "Title": 34, "Preachers": 70, "Source site": 40, "File": 50},
          wrap=("Preachers",))

    prows = []
    for p in registry.get("preachers", []):
        counts = in_packs.get(p["name"], {})
        prows.append({
            "Preacher": p["name"], "Bio": p.get("bio", ""),
            "Churches": "; ".join(p.get("churches", [])),
            "Sermons shipped": sum(counts.values()),
            "By pack": ", ".join(f"{k} ({v})" for k, v in sorted(counts.items())),
            "Built-in feeds": "\n".join(p.get("builtInFeeds", [])),
            "Inclusion rules": p.get("inclusionRules", ""),
            "Refresh recipe": p.get("refreshRecipe", ""),
            "Gaps": "\n".join(f"- {g}" for g in p.get("gaps", [])),
            "Research files": "\n".join(p.get("researchFiles", [])),
            "Last verified": p.get("lastVerified", ""),
        })
    pcols = ["Preacher", "Bio", "Churches", "Sermons shipped", "By pack", "Built-in feeds",
             "Inclusion rules", "Refresh recipe", "Gaps", "Research files", "Last verified"]
    sheet("Preachers", pcols, prows,
          {"Preacher": 20, "Bio": 40, "Churches": 34, "By pack": 34, "Built-in feeds": 44,
           "Inclusion rules": 60, "Refresh recipe": 70, "Gaps": 60, "Research files": 44},
          wrap=("Bio", "Churches", "By pack", "Built-in feeds", "Inclusion rules", "Refresh recipe",
                "Gaps", "Research files"))

    srows = []
    for p in registry.get("preachers", []):
        for s in p.get("sources", []):
            srows.append({"Preacher": p["name"], **{k[0].upper() + k[1:]: v for k, v in s.items()}})
    scols = ["Preacher", "Name", "Url", "Kind", "Status", "Coverage", "Enumerate", "Parse",
             "GuidRule", "Enclosure", "Artwork", "Quirks", "CopiesElsewhere"]
    sheet("Sources", scols, srows,
          {"Preacher": 20, "Name": 30, "Url": 44, "Kind": 12, "Status": 30, "Coverage": 50,
           "Enumerate": 70, "Parse": 60, "GuidRule": 50, "Enclosure": 50, "Artwork": 30, "Quirks": 60,
           "CopiesElsewhere": 60},
          wrap=scols[1:])

    hcols = ["Host", "Kind", "HowTo", "Limits"]
    sheet("Hosts", hcols, [{"Host": h["host"], "Kind": h["kind"], "HowTo": h["howTo"],
                            "Limits": h["limits"]} for h in registry.get("hosts", [])],
          {"Host": 30, "Kind": 14, "HowTo": 100, "Limits": 60}, wrap=("HowTo", "Limits"))

    sheet("Sermons", COLUMNS, rows,
          {"Kind": 15, "Pack": 26, "Book": 10, "Part": 6, "Passage": 22, "Preacher": 20,
           "Title": 44, "Date preached": 12, "Minutes": 8, "Source": 16, "Church": 34,
           "Series": 44, "YouTube": 20, "Guid": 44, "Audio URL": 60, "Notes": 80})
    out = os.path.join(TOOLS, "master-list.xlsx")
    wb.save(out)
    return out


def main():
    packs, rows = read_packs()
    registry = load_registry()
    in_packs, warnings = check_registry(registry, rows)
    csv_path = write_csv(rows)
    xlsx_path = write_xlsx(packs, rows, registry, in_packs)
    print(f"wrote {os.path.relpath(csv_path, ROOT)}: {len(rows)} sermons in {len(packs)} packs")
    if xlsx_path:
        print(f"wrote {os.path.relpath(xlsx_path, ROOT)}")
    for w in warnings:
        print("WARNING:", w)
    return 0


if __name__ == "__main__":
    sys.exit(main())
