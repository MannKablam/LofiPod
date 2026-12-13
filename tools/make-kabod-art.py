#!/usr/bin/env python3
"""
Render the Kabod artwork: engraved book names on a gold gradient.

Usage:
    py tools/make-kabod-art.py [--sample OUT_DIR]

Writes (deterministic: same fonts in, same bytes out):
    app/src/main/assets/kabod_art/<slug>.webp      one square tile per book of the
                                                   Bible: its standard abbreviation
                                                   (TMS Style Guide, rev. 5-15-20,
                                                   p. 43 = PDF p. 50, "Bible Books") engraved
                                                   over the engraved book names
    app/src/main/assets/kabod_art_dark/<slug>.webp the same tiles in the dark
                                                   material (white lettering on
                                                   charcoal) for "Sermons by book"
                                                   packs (multi-preacher)
    app/src/main/res/drawable-nodpi/kabod_tile_gold.webp
    app/src/main/res/drawable-nodpi/sermons_tile_dark.webp
                                                   the catalog's two half-width
                                                   tiles: Kabod packs (engraved book
                                                   names) and Sermons by book (page
                                                   rules, no names), both fading
                                                   toward the text column

The app maps a pack's <kabod:bookOfBible> to its tile (KabodArt.kt), so every pack
of a book gets the same cover. Fonts are Windows system serif faces; only the
rendered pixels ship, never the font files.
"""

from __future__ import annotations

import os
import sys

from PIL import Image, ImageChops, ImageDraw, ImageFilter, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
FONTS = "C:/Windows/Fonts"
WORDS_FONT = os.path.join(FONTS, "palab.ttf")     # Palatino Linotype Bold
ABBREV_FONT = os.path.join(FONTS, "palab.ttf")

# (book, TMS abbreviation, asset slug). Canon order; the slug is the book name
# folded to [a-z0-9] so it never depends on the abbreviation.
BOOKS = [
    ("Genesis", "Gen"), ("Exodus", "Exod"), ("Leviticus", "Lev"), ("Numbers", "Num"),
    ("Deuteronomy", "Deut"), ("Joshua", "Josh"), ("Judges", "Judg"), ("Ruth", "Ruth"),
    ("1 Samuel", "1 Sam"), ("2 Samuel", "2 Sam"), ("1 Kings", "1 Kings"), ("2 Kings", "2 Kings"),
    ("1 Chronicles", "1 Chr"), ("2 Chronicles", "2 Chr"), ("Ezra", "Ezra"), ("Nehemiah", "Neh"),
    ("Esther", "Esth"), ("Job", "Job"), ("Psalms", "Pss"), ("Proverbs", "Prov"),
    ("Ecclesiastes", "Eccl"), ("Song of Songs", "Song"), ("Isaiah", "Isa"), ("Jeremiah", "Jer"),
    ("Lamentations", "Lam"), ("Ezekiel", "Ezek"), ("Daniel", "Dan"), ("Hosea", "Hos"),
    ("Joel", "Joel"), ("Amos", "Amos"), ("Obadiah", "Obad"), ("Jonah", "Jonah"),
    ("Micah", "Mic"), ("Nahum", "Nah"), ("Habakkuk", "Hab"), ("Zephaniah", "Zeph"),
    ("Haggai", "Hag"), ("Zechariah", "Zech"), ("Malachi", "Mal"),
    ("Matthew", "Matt"), ("Mark", "Mark"), ("Luke", "Luke"), ("John", "John"), ("Acts", "Acts"),
    ("Romans", "Rom"), ("1 Corinthians", "1 Cor"), ("2 Corinthians", "2 Cor"), ("Galatians", "Gal"),
    ("Ephesians", "Eph"), ("Philippians", "Phil"), ("Colossians", "Col"),
    ("1 Thessalonians", "1 Thess"), ("2 Thessalonians", "2 Thess"), ("1 Timothy", "1 Tim"),
    ("2 Timothy", "2 Tim"), ("Titus", "Titus"), ("Philemon", "Phlm"), ("Hebrews", "Heb"),
    ("James", "Jas"), ("1 Peter", "1 Pet"), ("2 Peter", "2 Pet"), ("1 John", "1 John"),
    ("2 John", "2 John"), ("3 John", "3 John"), ("Jude", "Jude"), ("Revelation", "Rev"),
]
# A book with a single chapter cited as a whole reads better as "Ps" on a cover
# than "Pss"; the guide's own rule is about citations (Ps one psalm, Pss many).
COVER_ABBREV = {"Psalms": "Ps"}


def slug(book: str) -> str:
    return "".join(c for c in book.lower() if c.isalnum())


# Gold: the app's brand gold (0xFFD4A017) with deeper and brighter neighbours.
GOLD_STOPS = [
    (0.00, (0x6E, 0x50, 0x0C)),
    (0.22, (0xB0, 0x82, 0x16)),
    (0.45, (0xF3, 0xCE, 0x5E)),
    (0.58, (0xE2, 0xB4, 0x3A)),
    (0.80, (0xB5, 0x87, 0x18)),
    (1.00, (0x7C, 0x5A, 0x0E)),
]


# Charcoal for "Sermons by book": the dark material the white lettering sits on.
DARK_STOPS = [
    (0.00, (0x10, 0x11, 0x13)),
    (0.30, (0x22, 0x24, 0x28)),
    (0.48, (0x3A, 0x3D, 0x43)),
    (0.60, (0x2B, 0x2E, 0x33)),
    (0.82, (0x1C, 0x1E, 0x21)),
    (1.00, (0x0E, 0x0F, 0x11)),
]

# How a material takes a cut: the colour of the shade above a groove, the lip
# of light below it, the floor of the cut and its lit wall, plus the sheen.
GOLD = dict(stops=GOLD_STOPS, sheen=(0xFF, 0xF0, 0xB8), sheen_amt=70,
            shade=(0x3A, 0x28, 0x02), lip=(0xFF, 0xF6, 0xD2), floor=(0x06, 0x05, 0x02),
            wall=(0x7A, 0x5C, 0x16))
DARK = dict(stops=DARK_STOPS, sheen=(0x70, 0x74, 0x7C), sheen_amt=38,
            shade=(0x00, 0x00, 0x00), lip=(0x8A, 0x8F, 0x98), floor=(0x07, 0x08, 0x09),
            wall=(0x34, 0x37, 0x3C))


def lerp(a, b, t):
    return tuple(round(x + (y - x) * t) for x, y in zip(a, b))


def gold_gradient(w: int, h: int, mat=None) -> Image.Image:
    """Diagonal multi-stop gradient, top-left deep to a bright band to bottom-right deep."""
    mat = mat or GOLD
    stops = mat["stops"]
    # Build a 1-D ramp and project it along the diagonal.
    n = 1024
    ramp = []
    for i in range(n):
        t = i / (n - 1)
        for (t0, c0), (t1, c1) in zip(stops, stops[1:]):
            if t0 <= t <= t1:
                ramp.append(lerp(c0, c1, (t - t0) / (t1 - t0)))
                break
    line = Image.new("RGB", (n, 1))
    line.putdata(ramp)
    big = line.resize((w + h, 1), Image.BILINEAR)
    # Output pixel (x, y) samples the ramp at x + y: a 45-degree diagonal.
    out = big.transform((w, h), Image.AFFINE, (1, 1, 0, 0, 0, 0), resample=Image.BILINEAR)
    # A soft sheen: brighten a wide blurred band across the upper third.
    sheen = Image.new("L", (w, h), 0)
    ImageDraw.Draw(sheen).ellipse((-w * 0.2, -h * 0.55, w * 1.2, h * 0.45), fill=mat["sheen_amt"])
    sheen = sheen.filter(ImageFilter.GaussianBlur(max(w, h) * 0.08))
    out = Image.composite(Image.new("RGB", (w, h), mat["sheen"]), out, sheen)
    return out


def tracked_text_mask(size, items, font, tracking):
    """L mask with each (x, y, text) drawn letter by letter with extra tracking."""
    mask = Image.new("L", size, 0)
    d = ImageDraw.Draw(mask)
    for x, y, text in items:
        cx = x
        for ch in text:
            d.text((cx, y), ch, font=font, fill=255)
            cx += font.getlength(ch) + tracking
    return mask


def tracked_width(text, font, tracking):
    return sum(font.getlength(ch) + tracking for ch in text) - tracking


def _shift(mask, dx, dy):
    out = Image.new("L", mask.size, 0)
    out.paste(mask, (dx, dy))
    return out


def engrave(base: Image.Image, mask: Image.Image, depth: int, ink: float, glint: float,
            mat=None) -> Image.Image:
    """Cut [mask] into [base], lit from the upper left.

    ink   - opacity of the black on the floor of the cut (0..1)
    glint - opacity of the light caught on the surface just below the cut (0..1)

    Outside the cut: a thin shade above/left and a bright lip below/right (the
    classic letterpress read). Inside: the lower-right wall of the groove faces
    the light, so a band along that edge is lifted from black toward dark gold.
    """
    mat = mat or GOLD
    w, h = base.size
    soft = mask.filter(ImageFilter.GaussianBlur(max(1, depth * 0.18)))
    lip = ImageChops.subtract(_shift(soft, depth, depth), soft)
    shade = ImageChops.subtract(_shift(soft, -depth, -depth), soft)
    wall = ImageChops.subtract(soft, _shift(soft, -depth, -depth))
    out = base.convert("RGB")
    out = Image.composite(Image.new("RGB", (w, h), mat["shade"]), out,
                          shade.point(lambda v: int(v * 0.32)))
    out = Image.composite(Image.new("RGB", (w, h), mat["lip"]), out,
                          lip.point(lambda v: int(v * glint)))
    out = Image.composite(Image.new("RGB", (w, h), mat["floor"]), out,
                          mask.point(lambda v: int(v * ink)))
    out = Image.composite(Image.new("RGB", (w, h), mat["wall"]), out,
                          ImageChops.multiply(wall, mask).point(lambda v: int(v * 0.45 * ink)))
    return out


def word_rows(w: int, h: int, font, tracking, row_h, start_book=0, stagger=0.37):
    """Rows of book names in canon order (wrapping Revelation -> Genesis), each row
    shifted so words fall off the edges. Items are (x, y, NAME, book index)."""
    sep = "   "
    items = []
    i = start_book
    y = -row_h * 0.35
    row = 0
    while y < h:
        x = -((row * stagger) % 1.0) * w * 0.45
        while x < w:
            name = BOOKS[i % len(BOOKS)][0].upper()
            items.append((round(x), round(y), name, i % len(BOOKS)))
            x += tracked_width(name + sep, font, tracking)
            i += 1
        y += row_h
        row += 1
    return items


def surrounding_rows(w, h, font, tracking, row_h, book, band_top, band_bottom):
    """Rows of the books on either side of [book], laid around the band
    (band_top..band_bottom) its cover plate covers. The row just above the band
    ENDS with the book right before it, fully visible at the right; rows further
    up continue backwards. The row just below STARTS with the book right after
    it, at the left; rows further down continue forwards. Outer ends of rows run
    off the edges. The canon does not wrap: nothing is engraved before Genesis
    or after Revelation, so those covers keep plain gold on that side."""
    sep = "   "
    n = len(BOOKS)
    margin = w * 0.07
    items = []
    # Above: fill each row right-to-left with earlier books.
    i = book - 1
    y = band_top - row_h
    row = 0
    while y > -row_h:
        x_end = w - margin - (row % 2) * w * 0.18
        x = x_end
        while x > -w * 0.6 and i >= 0:
            name = BOOKS[i][0].upper()
            wd = tracked_width(name, font, tracking)
            x -= wd
            items.append((round(x), round(y), name, i))
            x -= tracked_width(sep, font, tracking)
            i -= 1
        y -= row_h
        row += 1
    # Below: fill each row left-to-right with later books.
    i = book + 1
    y = band_bottom
    row = 0
    while y < h:
        x = margin - (row % 2) * w * 0.18
        while x < w and i < n:
            name = BOOKS[i][0].upper()
            items.append((round(x), round(y), name, i))
            x += tracked_width(name + sep, font, tracking)
            i += 1
        y += row_h
        row += 1
    return items


def render_background(w, h, scale, word_px, start_book, ink, glint, rows_fn=None, mat=None,
                      fade=None):
    """Gradient with engraved book names. [rows_fn](W, H, font, tracking,
    row_h) supplies the layout; the default flows the canon from [start_book].
    [fade](W, H) returns an L mask (255 = full cut) that softens the lettering
    where text will sit on top of it."""
    mat = mat or GOLD
    W, H = w * scale, h * scale
    base = gold_gradient(W, H, mat)
    font = ImageFont.truetype(WORDS_FONT, word_px * scale)
    tracking = word_px * scale * 0.14
    row_h = round(word_px * scale * 1.42)
    if rows_fn is None:
        rows = word_rows(W, H, font, tracking, row_h, start_book)
    else:
        rows = rows_fn(W, H, font, tracking, row_h)
    mask = tracked_text_mask((W, H), [(x, y, t) for x, y, t, _ in rows], font, tracking)
    if fade is not None:
        mask = ImageChops.multiply(mask, fade(W, H))
    return engrave(base, mask, depth=max(2, round(word_px * scale * 0.06)), ink=ink, glint=glint,
                   mat=mat)


def white_letters(img: Image.Image, mask: Image.Image, depth: int) -> Image.Image:
    """Inlaid white lettering for the dark material: a soft shadow below and
    right, then warm white with a faint top-to-bottom fall-off."""
    w, h = img.size
    shadow = _shift(mask, depth, depth).filter(ImageFilter.GaussianBlur(depth * 0.9))
    out = Image.composite(Image.new("RGB", (w, h), (0, 0, 0)), img.convert("RGB"),
                          shadow.point(lambda v: int(v * 0.75)))
    ramp = Image.linear_gradient("L").resize((w, h)).point(lambda v: 255 - v // 6)
    white = Image.merge("RGB", [ramp.point(lambda v, c=c: int(v * c / 255)) for c in (0xF7, 0xF5, 0xEF)])
    return Image.composite(white, out, mask)


def render_tile(book: str, abbrev: str, size=1024, scale=2, mat=None) -> Image.Image:
    mat = mat or GOLD
    dark = mat is DARK
    idx = [b for b, _ in BOOKS].index(book)
    S = size * scale
    # The abbreviation and its plate come first: the background is laid out
    # around the band the plate covers.
    fpx = round(S * (0.30 if len(abbrev) <= 4 else 0.23 if len(abbrev) <= 6 else 0.19))
    font = ImageFont.truetype(ABBREV_FONT, fpx)
    tw = font.getlength(abbrev)
    l, t, r, b = font.getbbox(abbrev)
    th = b - t
    cx, cy = S / 2, S / 2
    pad_x, pad_y = fpx * 0.26, fpx * 0.13
    box = (cx - tw / 2 - pad_x, cy - th / 2 - pad_y, cx + tw / 2 + pad_x, cy + th / 2 + pad_y)
    gap = S * 0.012

    def rows(W, H, wfont, tracking, row_h):
        return surrounding_rows(W, H, wfont, tracking, row_h, idx,
                                band_top=box[1] - gap, band_bottom=box[3] + gap)

    img = render_background(size, size, scale, word_px=58, start_book=idx,
                            ink=0.75 if dark else 0.55, glint=0.35 if dark else 0.55,
                            rows_fn=rows, mat=mat)
    # Engraved frame, inset.
    frame = Image.new("L", (S, S), 0)
    m = round(S * 0.045)
    ImageDraw.Draw(frame).rectangle((m, m, S - m, S - m), outline=255, width=round(S * 0.008))
    img = engrave(img, frame, depth=round(S * 0.004), ink=0.85, glint=0.5 if dark else 0.7, mat=mat)
    # Plate: clean material with an engraved rule around it.
    plate = Image.new("L", (S, S), 0)
    ImageDraw.Draw(plate).rounded_rectangle(box, radius=fpx * 0.12, fill=255)
    img = Image.composite(gold_gradient(S, S, mat), img, plate.filter(ImageFilter.GaussianBlur(S * 0.004)))
    edge = ImageChops.subtract(plate, plate.filter(ImageFilter.MinFilter(9)))
    img = engrave(img, edge, depth=round(S * 0.003), ink=0.55, glint=0.45 if dark else 0.6, mat=mat)
    txt = Image.new("L", (S, S), 0)
    ImageDraw.Draw(txt).text((cx - tw / 2 - l, cy - th / 2 - t), abbrev, font=font, fill=255)
    if dark:
        img = white_letters(img, txt, depth=max(3, round(fpx * 0.03)))
    else:
        img = engrave(img, txt, depth=max(3, round(fpx * 0.022)), ink=0.95, glint=0.85)
    return img.resize((size, size), Image.LANCZOS)


def corner_fade(W, H):
    """Lettering fades out toward the left, where the tile's text column sits
    (with a little tilt toward the upper left): nothing there, full strength
    only along the right edge."""
    # A 0..255 ramp that runs mostly left to right: 85 percent x, 15 percent y.
    gx = Image.linear_gradient("L").rotate(90, expand=True).resize((W, H))
    gy = Image.linear_gradient("L").resize((W, H))
    ramp = Image.blend(gy, gx, 0.85)
    return ramp.point(lambda v: int(255 * max(0.0, (v / 255 - 0.40) / 0.60) ** 1.4))


def render_pages_tile(mat, w=700, h=540, scale=2) -> Image.Image:
    """Background of the Sermons by book tile: no book names (user direction,
    v0.11.11), just fine engraved rules like the fore-edge of a book's pages,
    fading toward the text column on the left like the Kabod tile's lettering."""
    W, H = w * scale, h * scale
    base = gold_gradient(W, H, mat)
    rules = Image.new("L", (W, H), 0)
    d = ImageDraw.Draw(rules)
    step = round(H / 34)
    y = step // 2
    i = 0
    while y < H:
        # Every fifth rule a touch heavier, as signatures group pages.
        d.line((0, y, W, y), fill=255, width=max(2, round(scale * (1.6 if i % 5 == 0 else 1.0))))
        y += step
        i += 1
    rules = ImageChops.multiply(rules, corner_fade(W, H))
    img = engrave(base, rules, depth=max(2, round(scale * 1.5)), ink=0.75, glint=0.3, mat=mat)
    return img.resize((w, h), Image.LANCZOS)


def render_catalog_tile(mat, start_book, w=700, h=540, scale=2) -> Image.Image:
    """Background of one half-width catalog tile: the canon engraved small,
    fading toward the corner where the tile's own text is drawn."""
    dark = mat is DARK
    img = render_background(w, h, scale, word_px=27, start_book=start_book,
                            ink=0.7 if dark else 0.42, glint=0.25 if dark else 0.4,
                            mat=mat, fade=corner_fade)
    return img.resize((w, h), Image.LANCZOS)


def save_webp(img: Image.Image, path: str, quality=82):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    img.save(path, "WEBP", quality=quality, method=6)


def main():
    if len(sys.argv) >= 3 and sys.argv[1] == "--sample":
        out = sys.argv[2]
        os.makedirs(out, exist_ok=True)
        render_catalog_tile(GOLD, 0).save(os.path.join(out, "sample_tile_gold.png"))
        render_pages_tile(DARK).save(os.path.join(out, "sample_tile_dark.png"))
        for book in ("Matthew", "John", "Romans", "Leviticus"):
            abbrev = dict(BOOKS)[book]
            render_tile(book, abbrev, size=768).save(os.path.join(out, f"sample_{slug(book)}.png"))
            render_tile(book, abbrev, size=768, mat=DARK).save(
                os.path.join(out, f"sample_{slug(book)}_dark.png"))
        print("samples in", out)
        return
    assets = os.path.join(ROOT, "app", "src", "main", "assets")
    for book, abbrev in BOOKS:
        a = COVER_ABBREV.get(book, abbrev)
        save_webp(render_tile(book, a, size=768), quality=80,
                  path=os.path.join(assets, "kabod_art", f"{slug(book)}.webp"))
        save_webp(render_tile(book, a, size=768, mat=DARK), quality=80,
                  path=os.path.join(assets, "kabod_art_dark", f"{slug(book)}.webp"))
    res = os.path.join(ROOT, "app", "src", "main", "res", "drawable-nodpi")
    # The Kabod tile engraves the canon from Genesis; the Sermons by book tile
    # carries no book names at all (user direction), only page rules.
    save_webp(render_catalog_tile(GOLD, 0), os.path.join(res, "kabod_tile_gold.webp"))
    save_webp(render_pages_tile(DARK), os.path.join(res, "sermons_tile_dark.webp"))
    print(f"wrote {len(BOOKS)} gold + {len(BOOKS)} dark tiles + 2 catalog tiles")


if __name__ == "__main__":
    main()
