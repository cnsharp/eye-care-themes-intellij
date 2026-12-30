package com.cnsharp.intellij

import java.awt.Color
import kotlin.math.round

/**
 * Tiered eye-care shades derived from one base tint, mirroring the sibling
 * VS Code theme (eye-care-themes-vsc/scripts/gen-themes.mjs):
 *   - [editor]:       light editor/terminal background (`bg`)
 *   - [chrome]:       toolbars, sidebars, tabs, menus (`dk`)
 *   - [chromeStrong]: title bar, status bar, main toolbar (`dk2`)
 *
 * Borders and dividers are left to the IDE's own defaults.
 */
internal data class EyeCarePalette(
    val editor: Color,
    val chrome: Color,
    val chromeStrong: Color,
) {
    companion object {
        /** Derive the full palette from the user's (or preset's) base tint. */
        fun from(base: Color): EyeCarePalette = EyeCarePalette(
            editor = blend(base, Color.WHITE, 0.35),
            chrome = darken(base, 0.10),
            chromeStrong = darken(base, 0.16),
        )

        private fun blend(a: Color, b: Color, ratio: Double): Color = Color(
            round(a.red * (1 - ratio) + b.red * ratio).toInt().coerceIn(0, 255),
            round(a.green * (1 - ratio) + b.green * ratio).toInt().coerceIn(0, 255),
            round(a.blue * (1 - ratio) + b.blue * ratio).toInt().coerceIn(0, 255),
        )

        private fun darken(c: Color, factor: Double): Color = Color(
            round(c.red * (1 - factor)).toInt().coerceIn(0, 255),
            round(c.green * (1 - factor)).toInt().coerceIn(0, 255),
            round(c.blue * (1 - factor)).toInt().coerceIn(0, 255),
        )
    }
}

/** Palette for the currently active eye-care theme (preset or custom). */
internal fun currentPalette(): EyeCarePalette = EyeCarePalette.from(currentColor())
