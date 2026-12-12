package com.lofipod.app.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Colors of the immersive play stage (v0.11.6, ui/screens/ImmersivePlayer.kt).
 *
 * Deliberately fixed, NOT read from the active [LofiThemeSpec]: the stage is
 * pure black in every theme (Daylight included), because the point of it is
 * battery — an OLED pixel draws no power only at true #000000, and every
 * theme's `background` is a tinted near-black or a light paper. The grays
 * are picked against that black, so they can't follow a theme either.
 *
 * Everything on the stage is gray rather than the theme accent on purpose
 * (the same call kntx's Mass Share made): color draws the eye, and at rest
 * the screen should read as "off" with a quiet clock, not as a lit UI. The
 * one colored thing allowed on the stage is the autoplay-confirm countdown
 * ring, which DOES need to be noticed.
 *
 * Contrast figures are WCAG ratios against [Black].
 */
object ImmersiveColors {
    /** The stage backdrop: true black, so OLED pixels switch fully off. */
    val Black = Color(0xFF000000)

    /**
     * Clock readout, transport glyphs, buffering ring: about 4.1:1 —
     * legible at a glance in a dark room, dim enough not to glow. (Inside
     * the 3.3–4.5:1 "ghost" band kntx tuned on device.)
     */
    val Ghost = Color(0xFF6E6E6E)

    /** Episode title: one step above [Ghost] (about 4.9:1) — smaller text, read rather than glanced at. */
    val Title = Color(0xFF7A7A7A)

    /** 1dp transport-button borders: about 1.6:1 — shape without glare, never a fill. */
    val Divider = Color(0xFF303030)

    /** Hairline progress, the unplayed rest of the episode: about 1.4:1. */
    val Track = Color(0xFF262626)

    /** Hairline progress, the played portion: slightly brighter than [Track], about 2.6:1. */
    val Played = Color(0xFF505050)
}
