#!/usr/bin/env python3
"""
Build the multi-preacher Gospel of John Kabod Pack from the curated catalog.

Usage:
    py tools/build-john-pack.py [CATALOG_JSON] [OUTPUT_KABOD]

Defaults:
    CATALOG_JSON = tools/john-catalog.json
    OUTPUT_KABOD = app/src/main/assets/kabod/gospel-of-john.kabod

The catalog is a list of items, one per sermon, with keys:
  guid, preacher, title, scripture (display string), ref{startCh,startV,endCh,endV},
  datePreached (YYYY-MM-DD or null), durationSeconds, enclosureUrl, enclosureType,
  enclosureLength, artworkUrl, transcriptUrl, transcriptSelector, church, series,
  notes (list), source

Ordering: canonical passage order (startCh, startV, endCh, endV, then date, then
guid), one strictly increasing partNumber 1..N across all preachers, so part-order
autoplay walks the book passage by passage and the preacher filter can hide whole
voices without breaking the sequence.

guids are permanent: never change one in a revision (state, notes and downloads key
on them). Cross-listed sermons reuse their source feed's guid on purpose (e.g. an
Agape sermon keeps its Squarespace guid) so progress is shared.

YouTube-only items use the app-private enclosure `lofipod-yt://video/<id>`, which
the player resolves at play time; every other enclosure is a direct MP3.

Idempotent: same catalog in, same bytes out.
"""

from __future__ import annotations

import datetime
import re
import json
import os
import sys
from collections import Counter
from xml.sax.saxutils import escape as xml_escape

PACK_ID = "gospel-of-john"
PACK_TITLE = "The Gospel of John"
PACK_AUTHOR = "Various preachers"
PACK_BOOK = "John"
PACK_SOURCE_SITE = "https://www.desiringgod.org/series/the-gospel-of-john"
PACK_VERSION = 1
PACK_REVISION_DATE = "2026-12-12"
# Pack cover (the Kabod packs list shows it). Without a channel image the app
# falls back to the FIRST item's art, i.e. one preacher's video thumbnail. A
# wordless sunrise over clouds, from DG's "In the Beginning Was the Word"
# (John 1:1), square-cropped by the imgix CDN.
PACK_ARTWORK = ("https://dg.imgix.net/in-the-beginning-was-the-word-qhrnjf08-en/landscape/"
                "in-the-beginning-was-the-word-qhrnjf08.jpg?ts=1483484031&fit=crop&w=600&h=600")

# John's verse counts per chapter (BibleCanon.kt) — refs are validated against them.
JOHN_VERSES = [51, 25, 36, 54, 47, 71, 53, 59, 41, 42, 57, 50, 38, 31, 27, 33, 26, 40, 42, 31, 25]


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
        for ch, v in ((r["startCh"], r["startV"]), (r["endCh"], r["endV"])):
            if not (1 <= ch <= 21 and 1 <= v <= JOHN_VERSES[ch - 1]):
                raise SystemExit(f"bad ref {r} on {g}")
        if (r["startCh"], r["startV"]) > (r["endCh"], r["endV"]):
            raise SystemExit(f"reversed ref {r} on {g}")
        url = it["enclosureUrl"]
        if not (url.startswith("https://") or url.startswith("lofipod-yt://video/")):
            raise SystemExit(f"enclosure must be https or lofipod-yt: {g} {url}")


def sort_key(it: dict):
    r = it["ref"]
    return (r["startCh"], r["startV"], r["endCh"], r["endV"], it.get("datePreached") or "9999", it["guid"])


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
    notes = (
        f"v{PACK_VERSION} ({PACK_REVISION_DATE}): {len(items)} sermons on the Gospel of John in passage order — "
        + ", ".join(f"{p} {counts[p]}" for p in order)
        + f". {len(items) - yt} direct MP3s (Desiring God, Apologia Church podcast, SermonAudio, SermonIndex, "
        "church podcasts) and " + f"{yt} YouTube-only sermons resolved in-app. "
        "Cross-listed sermons share their source feed's guid."
    )

    out = []
    w = out.append
    w('<?xml version="1.0" encoding="UTF-8"?>')
    w('<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" '
      'xmlns:kabod="https://lofipod.app/ns/kabod/1">')
    w("  <channel>")
    w(f"    <title>{xml_escape(PACK_TITLE)}</title>")
    w(f"    <link>{xml_escape(PACK_SOURCE_SITE)}</link>")
    w("    <description>" + xml_escape(
        "Sermons on the Gospel of John from several preachers, arranged passage by passage: "
        + ", ".join(order) + ". Use the preacher chips to choose whose sermons are listed.") + "</description>")
    w("    <language>en-US</language>")
    w(f"    <itunes:author>{xml_escape(PACK_AUTHOR)}</itunes:author>")
    w(f'    <itunes:image href="{attr(PACK_ARTWORK)}"/>')
    w(f"    <kabod:packId>{PACK_ID}</kabod:packId>")
    w("    <kabod:archived>false</kabod:archived>")
    w(f"    <kabod:speaker>{xml_escape(PACK_AUTHOR)}</kabod:speaker>")
    w(f"    <kabod:bookOfBible>{PACK_BOOK}</kabod:bookOfBible>")
    w(f"    <kabod:sourceSite>{xml_escape(PACK_SOURCE_SITE)}</kabod:sourceSite>")
    if dates:
        w(f"    <kabod:seriesStart>{dates[0]}</kabod:seriesStart>")
        w(f"    <kabod:seriesEnd>{dates[-1]}</kabod:seriesEnd>")
    w("    <kabod:packSchemaVersion>2</kabod:packSchemaVersion>")
    w(f"    <kabod:packVersion>{PACK_VERSION}</kabod:packVersion>")
    w(f"    <kabod:packRevisionDate>{PACK_REVISION_DATE}</kabod:packRevisionDate>")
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
        w(f'      <kabod:scriptureRef book="John" startCh="{r["startCh"]}" startV="{r["startV"]}" '
          f'endCh="{r["endCh"]}" endV="{r["endV"]}"/>')
        if it.get("transcriptUrl"):
            w(f"      <kabod:transcriptUrl>{xml_escape(it['transcriptUrl'])}</kabod:transcriptUrl>")
            if it.get("transcriptSelector"):
                w(f"      <kabod:transcriptSelector>{xml_escape(it['transcriptSelector'])}</kabod:transcriptSelector>")
        w("    </item>")
    w("  </channel>")
    w("</rss>")
    return "\n".join(out) + "\n"


def main() -> None:
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    catalog = sys.argv[1] if len(sys.argv) > 1 else os.path.join(root, "tools", "john-catalog.json")
    output = sys.argv[2] if len(sys.argv) > 2 else os.path.join(root, "app", "src", "main", "assets", "kabod", f"{PACK_ID}.kabod")
    items = json.load(open(catalog, encoding="utf-8"))
    xml = build(items)
    with open(output, "w", encoding="utf-8", newline="\n") as f:
        f.write(xml)
    counts = Counter(it["preacher"] for it in items)
    print(f"wrote {output}: {len(items)} items; " + ", ".join(f"{k} {v}" for k, v in counts.items()))


if __name__ == "__main__":
    main()
