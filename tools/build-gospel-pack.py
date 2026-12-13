#!/usr/bin/env python3
"""
Build a multi-preacher gospel Kabod Pack (John, Matthew) from its curated catalog.

Usage:
    py tools/build-gospel-pack.py john|matthew [CATALOG_JSON] [OUTPUT_KABOD]

Defaults: tools/<book>-catalog.json -> app/src/main/assets/kabod/gospel-of-<book>.kabod

The catalog is a list of items, one per sermon, with keys:
  guid, preacher, title, scripture (display string), ref{startCh,startV,endCh,endV},
  datePreached (YYYY-MM-DD or null), durationSeconds, enclosureUrl, enclosureType,
  enclosureLength, artworkUrl, transcriptUrl, transcriptSelector, church, series,
  notes (list), source, and optionally placement ("end")

Ordering: canonical passage order (startCh, startV, endCh, endV, then date, then
guid), one strictly increasing partNumber 1..N across all preachers, so part-order
autoplay walks the book passage by passage and the preacher filter can hide whole
voices without breaking the sequence.

guids are permanent: never change one in a revision (state, notes and downloads key
on them). Cross-listed sermons reuse their source feed's guid on purpose (e.g. an
Agape sermon keeps its Squarespace guid) so progress is shared. The app keys pack
items by guid ALONE (episode_kabod), so a guid may appear in only one bundled pack:
the build refuses a guid that another bundled pack already carries.

YouTube-only items use the app-private enclosure `lofipod-yt://video/<id>`, which
the player resolves at play time; every other enclosure is a direct MP3.

Idempotent: same catalog in, same bytes out. (Was tools/build-john-pack.py; that
name remains as a shim for the John pack.)
"""

from __future__ import annotations

import datetime
import re
import json
import os
import sys
from collections import Counter
from xml.sax.saxutils import escape as xml_escape

# Verse counts per chapter (BibleCanon.kt) — refs are validated against them.
JOHN_VERSES = [51, 25, 36, 54, 47, 71, 53, 59, 41, 42, 57, 50, 38, 31, 27, 33, 26, 40, 42, 31, 25]
MATTHEW_VERSES = [25, 23, 17, 25, 48, 34, 29, 34, 38, 42, 30, 50, 58, 36, 39, 28, 27, 35, 30, 34,
                  46, 46, 39, 51, 46, 75, 66, 20]

PACKS = {
    "john": dict(
        id="gospel-of-john",
        title="The Gospel of John",
        about="the Gospel of John",
        book="John",
        verses=JOHN_VERSES,
        source_site="https://www.desiringgod.org/series/the-gospel-of-john",
        version=2,
        revision_date="2026-12-13",
        # Pack cover for app versions before the engraved covers (v0.11.10
        # shows assets/kabod_art/john.webp instead): a wordless sunrise from
        # DG's "In the Beginning Was the Word" (John 1:1).
        artwork=("https://dg.imgix.net/in-the-beginning-was-the-word-qhrnjf08-en/landscape/"
                 "in-the-beginning-was-the-word-qhrnjf08.jpg?ts=1483484031&fit=crop&w=600&h=600"),
        sources_phrase=("Desiring God, Apologia Church podcast, SermonAudio, SermonIndex, "
                        "Calvary Chapel Modesto, church podcasts"),
    ),
    "matthew": dict(
        id="gospel-of-matthew",
        title="The Gospel of Matthew",
        about="the Gospel of Matthew",
        book="Matthew",
        verses=MATTHEW_VERSES,
        source_site="https://www.mljtrust.org/",
        version=2,
        revision_date="2026-12-13",
        artwork=None,  # the app shows assets/kabod_art/matthew.webp
        sources_phrase=None,  # computed from the catalog's sources
    ),
}

SOURCE_NAMES = {
    "mljtrust": "MLJ Trust", "desiringgod": "Desiring God", "apologia-podcast": "Apologia Church podcast",
    "sermonaudio": "SermonAudio", "sermonindex": "SermonIndex", "agape": "Agape Baptist Church",
    "bethany": "Bethany Bible Church", "podbean": "church podcasts",
    "ccmodesto": "Calvary Chapel Modesto", "gracechurch": "Grace Community Church",
    "founders": "Founders Ministries", "cbts": "Covenant Baptist Theological Seminary",
    "pinelands": "Pinelands Baptist Church",
}

PACK_AUTHOR = "Various preachers"
P: dict = {}


def attr(s: str) -> str:
    return xml_escape(s, {'"': "&quot;"})


def rfc822(date: str) -> str:
    # Noon UTC, not midnight: the app shows dates in the device's zone, and
    # midnight UTC is the previous evening anywhere in the Americas. Noon
    # keeps the preaching date from UTC-11 to UTC+11.
    d = datetime.date.fromisoformat(date)
    return d.strftime("%a, %d %b %Y 12:00:00 GMT")


def hms(seconds: int) -> str:
    h, rem = divmod(int(seconds), 3600)
    m, s = divmod(rem, 60)
    return f"{h}:{m:02d}:{s:02d}"


# Sermons that are also in a feed built into the app (Sources.PODCASTS) must
# carry that feed's own guid, so progress, notes and downloads are shared:
# (enclosure URL prefix, guid pattern the built-in feed produces).
CROSS_LISTED = [
    # Agape Baptist Church: SquarespaceBlogFetcher's websiteId:collectionId:itemId.
    ("https://static1.squarespace.com/", re.compile(r"^55148f12e4b0179c6ec5cdf9:5de715af379f6e349512ee57:[0-9a-f]{24}$")),
    # Bethany Bible Church media library: the feed's permalink guid.
    ("https://d2114hmso7dut1.cloudfront.net/customers/b644a1dc-9a80-11ec-9c45-0614187498c1/",
     re.compile(r"^https://www\.bethanybiblechurch\.org/file/[0-9a-f-]{36}$")),
    # Calvary Chapel Modesto: a Sunday Morning / Sunday Evening feed item's
    # UUID guid, else the Series Engine guid (what the Topical Studies and
    # Thru the Bible feeds give a message), else an own id for a file that is
    # in no feed and no archive (the 2000-series Thru the Bible files).
    ("https://ccmodesto.sfo2.digitaloceanspaces.com/mp3/",
     re.compile(r"^(?:[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}"
                r"|https://ccmodesto\.com\?enmse_mid=\d+|(?:matt|john)-ccm-[a-z0-9]+)$")),
]


def validate(items: list[dict]) -> None:
    seen = set()
    for it in items:
        g = it["guid"]
        if g in seen:
            raise SystemExit(f"duplicate guid {g}")
        seen.add(g)
        for prefix, guid_re in CROSS_LISTED:
            if it["enclosureUrl"].startswith(prefix) and not guid_re.match(g):
                raise SystemExit(f"{g}: enclosure is in a built-in feed; use that feed's guid")
        r = it["ref"]
        verses = P["verses"]
        for ch, v in ((r["startCh"], r["startV"]), (r["endCh"], r["endV"])):
            if not (1 <= ch <= len(verses) and 1 <= v <= verses[ch - 1]):
                raise SystemExit(f"bad ref {r} on {g}")
        if (r["startCh"], r["startV"]) > (r["endCh"], r["endV"]):
            raise SystemExit(f"reversed ref {r} on {g}")
        url = it["enclosureUrl"]
        if not (url.startswith("https://") or url.startswith("lofipod-yt://video/")):
            raise SystemExit(f"enclosure must be https or lofipod-yt: {g} {url}")


def sort_key(it: dict):
    # Optional "placement": "end" puts a whole-book sermon (e.g. a series
    # finale on all of Matthew) after the passage-by-passage run instead of
    # right after 1:1.
    r = it["ref"]
    return (it.get("placement") == "end", r["startCh"], r["startV"], r["endCh"], r["endV"],
            it.get("datePreached") or "9999", it["guid"])


def description(it: dict) -> str:
    lines = [f"{it['preacher']} on {it['scripture']}."]
    if it.get("church"):
        lines.append(it["church"] + ".")
    if it.get("series"):
        lines.append(f"Series: {it['series']}.")
    if it.get("datePreached"):
        lines.append(f"Preached {it['datePreached']}.")
    lines.extend(it.get("notes") or [])
    return " ".join(lines)


def build(items: list[dict]) -> str:
    validate(items)
    items = sorted(items, key=sort_key)
    counts = Counter(it["preacher"] for it in items)
    order = []
    for it in items:  # preachers in order of first appearance
        if it["preacher"] not in order:
            order.append(it["preacher"])
    dates = sorted(it["datePreached"] for it in items if it.get("datePreached"))
    yt = sum(1 for it in items if it["enclosureUrl"].startswith("lofipod-yt://"))
    phrase = P["sources_phrase"] or ", ".join(dict.fromkeys(
        SOURCE_NAMES.get(it["source"], it["source"]) for it in items if it["source"] != "youtube"))
    notes = (
        f"v{P['version']} ({P['revision_date']}): {len(items)} sermons on {P['about']} in passage order — "
        + ", ".join(f"{p} {counts[p]}" for p in order)
        + f". {len(items) - yt} direct MP3s ({phrase}) and "
        + f"{yt} YouTube-only sermons resolved in-app. "
        "Cross-listed sermons share their source feed's guid."
    )

    out = []
    w = out.append
    w('<?xml version="1.0" encoding="UTF-8"?>')
    w('<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" '
      'xmlns:kabod="https://lofipod.app/ns/kabod/1">')
    w("  <channel>")
    w(f"    <title>{xml_escape(P['title'])}</title>")
    w(f"    <link>{xml_escape(P['source_site'])}</link>")
    w("    <description>" + xml_escape(
        f"Sermons on {P['about']} from several preachers, arranged passage by passage: "
        + ", ".join(order) + ". Use the preacher chips to choose whose sermons are listed.") + "</description>")
    w("    <language>en-US</language>")
    w(f"    <itunes:author>{xml_escape(PACK_AUTHOR)}</itunes:author>")
    if P["artwork"]:
        w(f'    <itunes:image href="{attr(P["artwork"])}"/>')
    w(f"    <kabod:packId>{P['id']}</kabod:packId>")
    w("    <kabod:archived>false</kabod:archived>")
    w(f"    <kabod:speaker>{xml_escape(PACK_AUTHOR)}</kabod:speaker>")
    w(f"    <kabod:bookOfBible>{P['book']}</kabod:bookOfBible>")
    w(f"    <kabod:sourceSite>{xml_escape(P['source_site'])}</kabod:sourceSite>")
    if dates:
        w(f"    <kabod:seriesStart>{dates[0]}</kabod:seriesStart>")
        w(f"    <kabod:seriesEnd>{dates[-1]}</kabod:seriesEnd>")
    w("    <kabod:packSchemaVersion>2</kabod:packSchemaVersion>")
    w(f"    <kabod:packVersion>{P['version']}</kabod:packVersion>")
    w(f"    <kabod:packRevisionDate>{P['revision_date']}</kabod:packRevisionDate>")
    w(f"    <kabod:partTotal>{len(items)}</kabod:partTotal>")
    w(f"    <kabod:advertisedTotal>{len(items)}</kabod:advertisedTotal>")
    w(f"    <kabod:contentNotes>{xml_escape(notes)}</kabod:contentNotes>")

    for n, it in enumerate(items, start=1):
        r = it["ref"]
        w("    <item>")
        w(f"      <title>{xml_escape(it['title'])}</title>")
        if it.get("datePreached"):
            w(f"      <pubDate>{rfc822(it['datePreached'])}</pubDate>")
        w(f'      <guid isPermaLink="false">{xml_escape(it["guid"])}</guid>')
        length = it.get("enclosureLength")
        length_attr = f' length="{int(length)}"' if length else ""
        w(f'      <enclosure url="{attr(it["enclosureUrl"])}" type="{attr(it["enclosureType"])}"{length_attr}/>')
        if it.get("durationSeconds"):
            w(f"      <itunes:duration>{hms(it['durationSeconds'])}</itunes:duration>")
        if it.get("artworkUrl"):
            w(f'      <itunes:image href="{attr(it["artworkUrl"])}"/>')
        w(f"      <description>{xml_escape(description(it))}</description>")
        w(f"      <kabod:partNumber>{n}</kabod:partNumber>")
        w(f"      <kabod:speaker>{xml_escape(it['preacher'])}</kabod:speaker>")
        w(f"      <kabod:scripture>{xml_escape(it['scripture'])}</kabod:scripture>")
        w(f'      <kabod:scriptureRef book="{P["book"]}" startCh="{r["startCh"]}" startV="{r["startV"]}" '
          f'endCh="{r["endCh"]}" endV="{r["endV"]}"/>')
        if it.get("transcriptUrl"):
            w(f"      <kabod:transcriptUrl>{xml_escape(it['transcriptUrl'])}</kabod:transcriptUrl>")
            if it.get("transcriptSelector"):
                w(f"      <kabod:transcriptSelector>{xml_escape(it['transcriptSelector'])}</kabod:transcriptSelector>")
        w("    </item>")
    w("  </channel>")
    w("</rss>")
    return "\n".join(out) + "\n"


def other_pack_guids(kabod_dir: str, own_file: str) -> dict:
    """guid -> pack file for every OTHER bundled pack (guids must be unique across packs)."""
    found = {}
    for name in sorted(os.listdir(kabod_dir)):
        if not name.endswith(".kabod") or name == own_file:
            continue
        text = open(os.path.join(kabod_dir, name), encoding="utf-8").read()
        for g in re.findall(r"<guid[^>]*>([^<]+)</guid>", text):
            found[g.replace("&amp;", "&")] = name
    return found


def main() -> None:
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    if len(sys.argv) < 2 or sys.argv[1] not in PACKS:
        raise SystemExit("usage: build-gospel-pack.py john|matthew [CATALOG_JSON] [OUTPUT_KABOD]")
    key = sys.argv[1]
    P.update(PACKS[key])
    kabod_dir = os.path.join(root, "app", "src", "main", "assets", "kabod")
    catalog = sys.argv[2] if len(sys.argv) > 2 else os.path.join(root, "tools", f"{key}-catalog.json")
    output = sys.argv[3] if len(sys.argv) > 3 else os.path.join(kabod_dir, f"{P['id']}.kabod")
    items = json.load(open(catalog, encoding="utf-8"))
    others = other_pack_guids(kabod_dir, os.path.basename(output))
    clash = [(it["guid"], others[it["guid"]]) for it in items if it["guid"] in others]
    if clash:
        raise SystemExit("guids already in another bundled pack: " + ", ".join(f"{g} ({f})" for g, f in clash[:10]))
    xml = build(items)
    with open(output, "w", encoding="utf-8", newline="\n") as f:
        f.write(xml)
    counts = Counter(it["preacher"] for it in items)
    print(f"wrote {output}: {len(items)} items; " + ", ".join(f"{k} {v}" for k, v in counts.items()))


if __name__ == "__main__":
    main()
