package org.litote.motis.mcp.render

import org.litote.motis.mcp.dto.TrainDto

/**
 * Colors of the lines, as in the views (ui/src/shared/format.ts): the color of the badge of a line, so that its path on a
 * map matches its badge.
 */
internal object LineColors {
    /** Default colors by mode, for a route without color (MODE_COLORS of the views). */
    private val MODES: Map<String, String> =
        mapOf(
            "WALK" to "#8a8f98", "BIKE" to "#2f9e44", "RENTAL" to "#2f9e44", "CAR" to "#495057", "TRAM" to "#e8590c",
            "SUBWAY" to "#1c7ed6", "METRO" to "#1c7ed6", "BUS" to "#7048e8", "COACH" to "#5f3dc4", "FERRY" to "#0c8599",
            "AIRPLANE" to "#343a40", "HIGHSPEED_RAIL" to "#c92a2a", "LONG_DISTANCE" to "#c92a2a", "NIGHT_RAIL" to "#364fc7",
        )
    private const val DEFAULT: String = "#2b8a3e"

    /** Blue of the SNCF departures boards, behind the logos of the brands (SNCF_BOARD_BLUE of the views). */
    const val SNCF_BLUE: String = "#103e7d"

    /** The text colors on a badge: white on a dark color, dark on a light one. */
    const val WHITE: String = "#ffffff"
    private const val DARK: String = "#111111"

    private val HEX: Regex = Regex("[0-9a-fA-F]{6}")
    private val FILL: Regex = Regex("""fill="(#[0-9a-fA-F]{3,6})"""")
    private val WHITE_OR_BLACK: Regex = Regex("^#(f{3}|f{6}|0{3}|0{6})$", RegexOption.IGNORE_CASE)

    /** A color of a feed (`0088CE`, `#0088ce`) as a CSS color, or null when it is not one. */
    fun hex(value: String?): String? = value?.trim()?.removePrefix("#")?.takeIf { HEX.matches(it) }?.let { "#$it" }

    fun mode(mode: String, routeColor: String?): String = hex(routeColor) ?: MODES[mode] ?: DEFAULT

    /** Color of the pictogram of a line: its first fill other than the white or black of the letter. */
    private fun pictogramColor(svg: String): String? = FILL.findAll(svg).map { it.groupValues[1] }.firstOrNull { !WHITE_OR_BLACK.matches(it) }

    /** Color of the badge of an SNCF train or Île-de-France line, or null when it has none. */
    fun sncf(train: TrainDto?): String? {
        SncfPictograms.line(train?.pictogram)?.let { return pictogramColor(it) }
        return SNCF_BLUE.takeIf { SncfPictograms.logo(train?.logo) != null }
    }

    fun line(mode: String, routeColor: String?, train: TrainDto?): String = sncf(train) ?: mode(mode, routeColor)

    /** The 6 hex digits of a color, without its #: a 3-digit one (#fc0) expanded, as in the views (format.ts). */
    private fun sixDigits(hex: String): String? {
        val value = hex.removePrefix("#")
        val six = if (value.length == 3) value.map { "$it$it" }.joinToString("") else value
        return six.takeIf { HEX.matches(it) }
    }

    /** [hex] mixed with white (positive [amount]) or black (negative), [amount] in -1..1. */
    fun shade(hex: String, amount: Double): String {
        val value = sixDigits(hex) ?: return hex
        val target = if (amount > 0) 255 else 0
        return "#" + (0..2).joinToString("") { i ->
            val c = value.substring(i * 2, i * 2 + 2).toInt(16)
            Math.round(c + (target - c) * Math.abs(amount)).toInt().toString(16).padStart(2, '0')
        }
    }

    /** Text color on [background]: [textColor] when it differs from it, else dark on a light color, white on a dark one. */
    fun textOn(background: String, textColor: String? = null): String {
        if (textColor != null && !textColor.equals(background, ignoreCase = true)) return textColor
        val luminance = luminance(background) ?: return WHITE
        return if (luminance > 160) DARK else WHITE
    }

    /** Perceived luminance of [hex], 0 (black) to 255 (white); null when it is not a color. */
    fun luminance(hex: String): Double? {
        val value = sixDigits(hex) ?: return null
        val (r, g, b) = (0..2).map { value.substring(it * 2, it * 2 + 2).toInt(16) }
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    /**
     * Colors of the legs of a journey, each that of its badge; a vehicle of the same color as the previous one (two ICE in
     * a row) is shaded, lighter or darker when already light, so that the change of vehicle shows (legColors of the views).
     */
    fun legs(legs: List<LegColor>): List<String> {
        var previous: Pair<String, Boolean>? = null
        return legs.map { leg ->
            val base = line(leg.mode, leg.routeColor, leg.train)
            if (!leg.transit) return@map base
            val shaded = previous?.let { (color, wasShaded) -> color.equals(base, ignoreCase = true) && !wasShaded } ?: false
            previous = base to shaded
            if (!shaded) base else shade(base, if (textOn(base) == DARK) -0.3 else 0.35)
        }
    }

    class LegColor(val mode: String, val routeColor: String?, val train: TrainDto?, val transit: Boolean)
}

/**
 * Badge of a line as in the views (lineBadge of ui/src/shared/format.ts): the pictogram of an Île-de-France line, the
 * logo of an SNCF brand with the number of the train on the blue of the SNCF boards, else [label] on the color of the
 * line. [height] is the height of the badge, its text sized from it.
 */
internal class LineBadge(
    private val mode: String,
    private val label: String,
    private val routeColor: String?,
    private val routeTextColor: String?,
    private val train: TrainDto?,
    private val height: Double,
    maxWidth: Double = height * 7,
    /** The colors of the image: a dark badge outlined on the dark theme. */
    private val palette: Palette = Theme.LIGHT.palette,
) {
    private val size: Double = height * 0.6
    private val pictogram: String? = SncfPictograms.line(train?.pictogram)
    private val logo: String? = SncfPictograms.logo(train?.logo).takeIf { pictogram == null }
    private val padding: Double = size * 0.5
    private val logoWidth: Double = height * 1.8
    private val text: String =
        when {
            pictogram != null -> ""
            logo != null -> train?.number?.let { fit(it, Fonts.bold, size, maxWidth - logoWidth - padding * 3) }.orEmpty()
            else -> fit(label, Fonts.bold, size, maxWidth - padding * 2)
        }

    val width: Double =
        when {
            pictogram != null -> height
            logo != null -> padding * 2 + logoWidth + if (text.isEmpty()) 0.0 else padding + Fonts.bold.width(text, size)
            else -> maxOf(height * 1.4, Fonts.bold.width(text, size) + padding * 2)
        }

    /** The outline of the badge of [color] on the dark theme ([Palette.badgeOutline]). */
    private fun outline(color: String): Stroke? = palette.badgeOutline(color)?.let { Stroke(it, 2.0) }

    /** The texts of the badge, to check that the fonts can draw them. */
    val texts: List<String> get() = listOf(text).filter { it.isNotEmpty() }

    /** Draws the badge with its left at [x], centered on [center]. */
    fun draw(svg: SvgBuilder, x: Double, center: Double) {
        val top = center - height / 2
        when {
            pictogram != null -> svg.image(x, top, height, height, pictogram)
            logo != null -> {
                svg.rect(x, top, width, height, LineColors.SNCF_BLUE, radius = height * 0.18, stroke = outline(LineColors.SNCF_BLUE))
                svg.image(x + padding, top + height * 0.15, logoWidth, height * 0.7, logo, left = true)
                if (text.isNotEmpty()) svg.text(x + padding * 2 + logoWidth, center + size * 0.36, text, TextStyle(size, LineColors.WHITE, bold = true))
            }
            else -> {
                val color = LineColors.mode(mode, routeColor)
                // the text color of the line only on its own color
                val textColor = LineColors.textOn(color, LineColors.hex(routeTextColor)?.takeIf { LineColors.hex(routeColor) != null })
                svg.rect(x, top, width, height, color, radius = height * 0.18, stroke = outline(color))
                svg.text(x + width / 2, center + size * 0.36, text, TextStyle(size, textColor, bold = true), anchor = Anchor.MIDDLE)
            }
        }
    }
}

/** Name of a mode in the language of [messages] ("Walk", "Bike"), as in the views (modeLabel). */
internal fun modeLabel(mode: String, messages: Messages): String =
    messages.optional("mode.$mode") ?: (mode.take(1) + mode.drop(1).lowercase().replace('_', ' '))
