package org.litote.motis.mcp.render

import java.util.Base64
import java.util.Locale

/** An SVG document of [width]×[height] pixels, built by [Svg.build]: the source of the images rasterized by resvg. */
class Svg internal constructor(val width: Int, val height: Int, val content: String, internal val texts: List<String> = emptyList()) {
    override fun toString(): String = content

    companion object {
        fun build(width: Int, height: Int, background: String? = null, block: SvgBuilder.() -> Unit): Svg {
            val builder = SvgBuilder()
            background?.let { builder.rect(0.0, 0.0, width.toDouble(), height.toDouble(), fill = it) }
            builder.block()
            val content =
                """<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height" """ +
                    """font-family="${Fonts.FAMILY}">${builder.body}</svg>"""
            return Svg(width, height, content, builder.texts)
        }
    }
}

/** Horizontal anchor of a text. */
enum class Anchor(val value: String) { START("start"), MIDDLE("middle"), END("end") }

/** Size in pixels, color and weight of a text. */
data class TextStyle(val size: Double, val fill: String, val bold: Boolean = false)

/** Outline of a shape: its color and its width in pixels. */
data class Stroke(val color: String, val width: Double)

/** Elements of an [Svg]. Coordinates in pixels, colors as CSS colors. */
class SvgBuilder internal constructor() {
    internal val body: StringBuilder = StringBuilder()

    /** The texts written, whole (before an ellipsis cuts them), to check that the fonts can draw them. */
    internal val texts: MutableList<String> = mutableListOf()

    fun rect(x: Double, y: Double, width: Double, height: Double, fill: String, radius: Double = 0.0, stroke: Stroke? = null) {
        body.append("""<rect x="${n(x)}" y="${n(y)}" width="${n(width)}" height="${n(height)}"""")
        if (radius > 0) body.append(""" rx="${n(radius)}"""")
        body.append(""" fill="${attr(fill)}"""")
        stroke?.let { body.append(""" stroke="${attr(it.color)}" stroke-width="${n(it.width)}"""") }
        body.append("/>")
    }

    /**
     * [value] with its baseline at [y], cut with an ellipsis to [maxWidth] when given (measured with the embedded fonts).
     * Returns the width of the text drawn.
     */
    fun text(x: Double, y: Double, value: String, style: TextStyle, anchor: Anchor = Anchor.START, maxWidth: Double? = null): Double {
        texts += value
        val font = Fonts.of(style.bold)
        val shown = maxWidth?.let { fit(value, font, style.size, it) } ?: value
        body.append("""<text x="${n(x)}" y="${n(y)}" font-size="${n(style.size)}" fill="${attr(style.fill)}"""")
        if (style.bold) body.append(""" font-weight="700"""")
        if (anchor != Anchor.START) body.append(""" text-anchor="${anchor.value}"""")
        body.append(""" xml:space="preserve">""").append(escape(shown)).append("</text>")
        return font.width(shown, style.size)
    }

    fun circle(cx: Double, cy: Double, r: Double, fill: String, stroke: Stroke? = null) {
        body.append("""<circle cx="${n(cx)}" cy="${n(cy)}" r="${n(r)}" fill="${attr(fill)}"""")
        stroke?.let { body.append(""" stroke="${attr(it.color)}" stroke-width="${n(it.width)}"""") }
        body.append("/>")
    }

    /** A line through [points] (x, y), round at its ends and corners, dashed every [dash] pixels when given. */
    fun polyline(points: List<Pair<Double, Double>>, color: String, width: Double, dash: Double? = null) {
        if (points.size < 2) return
        body.append("""<polyline points="""")
        points.forEachIndexed { i, (x, y) -> body.append(if (i > 0) " " else "").append(n(x)).append(',').append(n(y)) }
        body.append("""" fill="none" stroke="${attr(color)}" stroke-width="${n(width)}" stroke-linecap="round" stroke-linejoin="round"""")
        dash?.let { body.append(""" stroke-dasharray="${n(it)} ${n(it * 1.6)}"""") }
        body.append("/>")
    }

    /**
     * [value] written from top to bottom, its first letter at the top (writing-mode vertical-rl of CSS): turned a quarter
     * clockwise around ([x], [y]), the top of the letters on the right of [x].
     */
    fun verticalText(x: Double, y: Double, value: String, style: TextStyle) {
        texts += value
        body.append("""<text transform="translate(${n(x)} ${n(y)}) rotate(90)" font-size="${n(style.size)}" fill="${attr(style.fill)}"""")
        if (style.bold) body.append(""" font-weight="700"""")
        body.append(""" xml:space="preserve">""").append(escape(value)).append("</text>")
    }

    /**
     * The SVG document [svg] (a pictogram) drawn in the box [x], [y], [width]×[height], its proportions kept, at the left
     * of the box when [left], else at its center.
     */
    fun image(x: Double, y: Double, width: Double, height: Double, svg: String, left: Boolean = false) {
        val data = Base64.getEncoder().encodeToString(svg.toByteArray(Charsets.UTF_8))
        body.append("""<image x="${n(x)}" y="${n(y)}" width="${n(width)}" height="${n(height)}"""")
        if (left) body.append(""" preserveAspectRatio="xMinYMid meet"""")
        body.append(""" href="data:image/svg+xml;base64,$data"/>""")
    }

    private fun attr(value: String): String = escape(value).replace("\"", "&quot;")

    companion object {
        /** A coordinate: at most 2 decimals, no exponent. */
        internal fun n(value: Double): String =
            if (value == Math.rint(value)) value.toLong().toString() else String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')

        /** [text] without the characters [escape] drops. */
        internal fun drawable(text: String): String = text.filter { it.isAllowedInXml() }

        private fun Char.isAllowedInXml(): Boolean = (this >= ' ' || this == '\t' || this == '\n' || this == '\r') && this != '\uFFFE' && this != '\uFFFF'

        /** [text] escaped for XML, without the characters XML forbids (control characters of a bad feed). */
        internal fun escape(text: String): String =
            buildString(text.length) {
                text.forEach { c ->
                    when {
                        c == '&' -> append("&amp;")
                        c == '<' -> append("&lt;")
                        c == '>' -> append("&gt;")
                        c.isAllowedInXml() -> append(c)
                        else -> Unit // dropped: forbidden in XML
                    }
                }
            }
    }
}
