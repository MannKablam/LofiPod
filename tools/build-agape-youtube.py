#!/usr/bin/env python3
"""
Build the bundled YouTube backlog for Agape Baptist Church (Mebane NC):
the sermons the church posted ONLY to YouTube, which the app merges into
the Agape feed next to the website archive (see YouTubeSupplement in
app/src/main/java/com/lofipod/app/parser/SourcesFileParser.kt).

Usage:
    py tools/build-agape-youtube.py INVENTORY_JSON [OUTPUT_JSON]

INVENTORY_JSON is the research inventory of the channel's uploads
(agape_youtube.json, surveyed 2026-12-12: `afterArchive` = the 38 uploads
after the archive's last post, `items` = all 300 uploads, each with a
`squarespace` match or null, `kind`, `descScripture`, `descSeries`,
`descSeriesIndex`, `lengthSeconds`, `publishDate`). It holds page text
fetched from YouTube and lives outside the repo; this script and its
output are the tracked parts.

OUTPUT_JSON defaults to app/src/main/assets/youtube/agape-youtube.json.

Selection:
  - every `afterArchive` sermon (1 Peter 1-12, The Life of David 1-26),
    the two near-duplicate pairs inside them included ("Abigail Saves the
    Fool", descSeriesIndex 23/24, and "The Cost of David's Lie(s)",
    descSeriesIndex 16/17): they may be two parts, so both stay, titles
    as published;
  - older uploads with no archive match that are sermons: "Judges: Gideon"
    (uploaded twice; NBe8AHlNxYo is kept because it is the dated upload
    with a description — uJaxJWtYixE, 1 s longer, has no publish date)
    and "Visitors of the Newborn King";
  - never the 2020 piano recital or the "Broyles - Brazil" missionary
    update (kind != sermon);
  - archive posts that carry NO audio but whose sermon is on YouTube
    (ARCHIVE_POSTS_WITHOUT_AUDIO): the inventory matches them to their post,
    so the "no archive match" rule alone would drop them. Their date,
    passage, series and speaker come from the post (the speaker IS known
    there), and the date follows the archive's own service-date rule (PM
    service = 16:00 America/New_York) so they sort with the archive.

Series order: the after-archive sermons were uploaded in one March 2026
catch-up batch, not always in sermon order (Life of David #15 went up
before #13). Within each numbered series the batch's real upload times are
re-assigned in seriesIndex order, so date-ordered lists and autoplay walk
a series 1, 2, 3... The set of timestamps is unchanged; only which sermon
carries which one.

Output fields per item: id, title (as published, series prefix and double
spaces kept — the app tidies), publishDate (UTC, ISO-8601), lengthSeconds,
scripture (chapter.verse turned into chapter:verse; non-passages such as
"the Gospels" become null), series, seriesIndex, and speaker only when a
source actually names the preacher. Items are newest first.

Deterministic: same input, same bytes (no timestamps of its own; LF line
endings; fixed key order). Fails loudly when the inventory no longer looks
like the one this selection was made for.
"""

from __future__ import annotations

import datetime
import json
import os
import re
import sys

DEFAULT_OUTPUT = os.path.join("app", "src", "main", "assets", "youtube", "agape-youtube.json")
CHANNEL_ID = "UClfWJdQJpx_GqwkyuVgqH6g"

# Duplicate uploads of one sermon: dropped id -> kept id.
DUPLICATE_UPLOADS = {"uJaxJWtYixE": "NBe8AHlNxYo"}
# Uploads that must never be in the backlog (not sermons).
EXCLUDED = {
    "6cBcEl8maNg": "2020 piano recital",
    "9M-Spwz_TJo": "Broyles - Brazil missionary update",
}
EXPECTED_AFTER_ARCHIVE = 38
EXPECTED_OLDER = {"NBe8AHlNxYo", "Tmltojyc9xM"}
NEAR_DUPLICATE_PAIRS = [("MRe2OzOjq28", "MhCVozMKW9k"), ("VFF5oJD_sKs", "A17pN3NMc1M")]
# Books the descriptions cite; anything else is reported so a new book is
# a deliberate addition, not a silent pass-through.
KNOWN_BOOKS = {"1 Samuel", "1 Peter", "Judges", "John"}
# Archive posts with no audio whose sermon exists only on YouTube. Values come
# from the post (speaker, series line) and the preaching date (PM = 16:00
# America/New_York, the archive's rule); the Gospel of John kabod pack lists
# the same video under the same guid (yt:<id>), so progress is shared.
ARCHIVE_POSTS_WITHOUT_AUDIO = {
    "2mmt7aMXqOg": {
        "title": "Christ Cleanses the Temple",
        "publishDate": "2021-04-11T20:00:00Z",
        "scripture": "John 2:13-25",
        "series": "The Life of Christ",
        "seriesIndex": 13,
        "speaker": "Mike Morrison",
    },
}

ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
CHAPTER_DOT_VERSE = re.compile(r"(\d)\.(\d)")


def fail(msg: str) -> None:
    sys.stderr.write("build-agape-youtube: " + msg + "\n")
    sys.exit(1)


def utc_iso(s: str | None) -> str | None:
    if not s:
        return None
    dt = datetime.datetime.fromisoformat(s)
    if dt.tzinfo is None:
        fail(f"publishDate without an offset: {s}")
    return dt.astimezone(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def scripture(raw: str | None) -> str | None:
    if not raw:
        return None
    s = re.sub(r"\s+", " ", raw).strip().rstrip(".").strip()
    if not s or s.lower().startswith("the "):
        return None  # "the Gospels"
    s = CHAPTER_DOT_VERSE.sub(r"\1:\2", s)
    book = re.match(r"^(.*?)(?:\s+\d.*)?$", s).group(1)
    if book not in KNOWN_BOOKS:
        fail(f"unexpected book {book!r} in scripture {raw!r} (add it to KNOWN_BOOKS if right)")
    return s


def item_out(it: dict) -> dict:
    vid = it["id"]
    if not ID_RE.match(vid):
        fail(f"bad video id {vid!r}")
    length = it.get("lengthSeconds")
    if not isinstance(length, int) or length <= 0:
        fail(f"{vid}: no length")
    date = utc_iso(it.get("publishDate"))
    if date is None:
        fail(f"{vid}: no publishDate")
    series = it.get("descSeries") or it.get("seriesFromTitle")
    out = {
        "id": vid,
        "title": it["title"],
        "publishDate": date,
        "lengthSeconds": length,
        "scripture": scripture(it.get("descScripture")),
        "series": series,
        "seriesIndex": it.get("descSeriesIndex"),
    }
    if it.get("speaker"):
        out["speaker"] = it["speaker"]
    return out


def audio_less_post_item(vid: str, inv_item: dict) -> dict:
    """An archive post without audio, completed from ARCHIVE_POSTS_WITHOUT_AUDIO."""
    meta = ARCHIVE_POSTS_WITHOUT_AUDIO[vid]
    sq = inv_item.get("squarespace") or {}
    if inv_item.get("kind") != "sermon" or sq.get("title") != meta["title"]:
        fail(f"{vid}: no longer matches its audio-less archive post {meta['title']!r}")
    if sq.get("audioLengthSec"):
        fail(f"{vid}: its archive post now has audio; drop it from ARCHIVE_POSTS_WITHOUT_AUDIO")
    merged = dict(inv_item)
    merged.update({
        "title": meta["title"],
        "publishDate": meta["publishDate"].replace("Z", "+00:00"),
        "descScripture": meta["scripture"],
        "descSeries": meta["series"],
        "descSeriesIndex": meta["seriesIndex"],
        "speaker": meta["speaker"],
    })
    return item_out(merged)


def sequence_series(selected: list[dict]) -> None:
    """Within each numbered series, hand the real upload times out in seriesIndex order."""
    by_series: dict[str, list[dict]] = {}
    for s in selected:
        if s.get("series") and s.get("seriesIndex"):
            by_series.setdefault(s["series"], []).append(s)
    for series, group in by_series.items():
        indices = [s["seriesIndex"] for s in group]
        if len(set(indices)) != len(indices):
            fail(f"series {series!r} has repeated seriesIndex values")
        dates = sorted(s["publishDate"] for s in group)
        for s, d in zip(sorted(group, key=lambda s: s["seriesIndex"]), dates):
            s["publishDate"] = d


def main(argv: list[str]) -> None:
    if len(argv) < 2:
        fail("usage: build-agape-youtube.py INVENTORY_JSON [OUTPUT_JSON]")
    src = argv[1]
    out_path = argv[2] if len(argv) > 2 else DEFAULT_OUTPUT
    with open(src, encoding="utf-8") as f:
        inv = json.load(f)

    if inv.get("channel", {}).get("channelId") != CHANNEL_ID:
        fail("inventory is not the Agape channel")
    items = inv["items"]
    by_id = {it["id"]: it for it in items}

    after = [by_id[a["id"]] for a in inv["afterArchive"]]
    if len(after) != EXPECTED_AFTER_ARCHIVE:
        fail(f"expected {EXPECTED_AFTER_ARCHIVE} afterArchive sermons, got {len(after)}")
    for it in after:
        if it.get("squarespace") is not None or it.get("kind") != "sermon":
            fail(f"{it['id']}: afterArchive item is not an unmatched sermon")

    older = [
        it for it in items
        if not it.get("afterArchive")
        and it.get("squarespace") is None
        and it.get("kind") == "sermon"
        and it["id"] not in DUPLICATE_UPLOADS
        and it["id"] not in EXCLUDED
    ]
    if {it["id"] for it in older} != EXPECTED_OLDER:
        fail(f"older unmatched sermons changed: {sorted(it['id'] for it in older)}")
    for dropped, kept in DUPLICATE_UPLOADS.items():
        if dropped not in by_id or kept not in by_id:
            fail(f"duplicate pair {dropped}/{kept} not in inventory")

    selected = [item_out(it) for it in after + older]
    for vid in ARCHIVE_POSTS_WITHOUT_AUDIO:
        if vid not in by_id:
            fail(f"{vid} missing from the inventory")
        selected.append(audio_less_post_item(vid, by_id[vid]))
    sequence_series(selected)
    ids = [s["id"] for s in selected]
    if len(set(ids)) != len(ids):
        fail("duplicate ids in selection")
    for a, b in NEAR_DUPLICATE_PAIRS:
        if a not in ids or b not in ids:
            fail(f"near-duplicate pair {a}/{b} must both be kept")
    for vid in EXCLUDED:
        if vid in ids:
            fail(f"{vid} ({EXCLUDED[vid]}) must be excluded")

    selected.sort(key=lambda s: (s["publishDate"], s["id"]), reverse=True)
    doc = {
        "schemaVersion": 1,
        "channelId": CHANNEL_ID,
        "inventoryDate": inv.get("generated"),
        "note": "YouTube-only Agape sermons (not in the agapebc.org archive). "
                "Generated by tools/build-agape-youtube.py; do not edit by hand.",
        "items": selected,
    }
    text = json.dumps(doc, indent=1, ensure_ascii=False) + "\n"
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print(f"wrote {len(selected)} sermons to {out_path}")


if __name__ == "__main__":
    main(sys.argv)
