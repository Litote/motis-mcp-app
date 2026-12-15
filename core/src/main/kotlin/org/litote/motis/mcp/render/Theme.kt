package org.litote.motis.mcp.render

/** The secondary text of the light theme, and the badge of a line without color in both themes. */
private const val GRAY: String = "#5c6370"

/**
 * Theme of the generic images ([DeparturesImage], [JourneyImage]), chosen by the `theme` of their URL: the colors of the
 * light or dark theme of the views (ui/src/shared/style.css). The boards of the countries keep the colors of the stations.
 */
enum class Theme(val value: String, internal val palette: Palette) {
    LIGHT(
        "light",
        Palette(
            background = "#ffffff",
            stripe = "#f4f5f7",
            text = "#1b1d21",
            secondary = GRAY,
            danger = "#c92a2a",
            success = "#2b8a3e",
            warning = "#b35c00",
            border = "#d0d4da",
            badge = GRAY,
            map = "#eef1f4",
            accent = "#4c6ef5",
            selected = "#e4e9fe",
            dark = false,
        ),
    ),
    DARK(
        "dark",
        Palette(
            background = "#1e1f22",
            stripe = "#2a2b2f",
            text = "#e8e9ec",
            secondary = "#a1a6b0",
            danger = "#ff8787",
            success = "#69db7c",
            warning = "#ffc078",
            border = "#45474d",
            badge = GRAY,
            map = "#2a2b2f",
            accent = "#748ffc",
            // the accent at 14% on the background, as --accent-soft
            selected = "#242a40",
            dark = true,
        ),
    ),
    ;

    companion object {
        /** The theme of [value], light by default; null when it names none. */
        fun of(value: String?): Theme? = if (value.isNullOrBlank()) LIGHT else entries.firstOrNull { it.value == value }
    }
}

/** Colors of a [Theme]. */
internal class Palette(
    val background: String,
    val stripe: String,
    val text: String,
    val secondary: String,
    val danger: String,
    val success: String,
    val warning: String,
    val border: String,
    /** The badge of a line without color. */
    val badge: String,
    /** The box of the paths of an itinerary. */
    val map: String,
    /** The itinerary chosen in the view: its accent (--accent of the views), and its row (--accent-soft). */
    val accent: String,
    val selected: String,
    private val dark: Boolean,
) {
    /**
     * The outline of a badge of [color], so that it stands out of the background: on the dark theme, around a dark color
     * (a black line, the blue of the SNCF boards); else null.
     */
    fun badgeOutline(color: String): String? = border.takeIf { dark && LineColors.luminance(color)?.let { it < DARK_LUMINANCE } == true }

    /**
     * The color of a path of [color] (a line of the timeline or of the map): lightened on the dark theme when too dark to
     * be seen on its background, else the color of the line.
     */
    fun path(color: String): String =
        if (dark && LineColors.luminance(color)?.let { it < DARK_LUMINANCE } == true) LineColors.shade(color, PATH_LIGHTENING) else color

    private companion object {
        /** Luminance (0..255) below which a color does not stand out of the dark background. */
        const val DARK_LUMINANCE: Double = 70.0
        const val PATH_LIGHTENING: Double = 0.45
    }
}
