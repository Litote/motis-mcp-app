package org.litote.motis.mcp.render

import java.util.Locale

/** An SVG document of [width]×[height] pixels, built by [Svg.build]: the source of the images rasterized by resvg. */
class Svg internal constructor(val width: Int, val height: Int, val content: String) {
    override fun toString(): String = content

    companion object {
        fun build(width: Int, height: Int, background: String? = null, block: SvgBuilder.() -> Unit): Svg {
            val builder = SvgBuilder()
            background?.let { builder.rect(0.0, 0.0, width.toDouble(), height.toDouble(), fill = it) }
            builder.block()
            val content =
                """<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height" """ +
                    """font-family="${Fonts.FAMILY}">${builder.body}</svg>"""
            return Svg(width, height, content)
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
    internal val body = StringBuilder()

    fun rect(x: Double, y: Double, width: Double, height: Double, fill: String, radius: Double = 0.0, stroke: Stroke? = null) {
        body.append("""<rect x="${n(x)}" y="${n(y)}" width="${n(width)}" height="${n(height)}"""")
        if (radius > 0) body.append(""" rx="${n(radius)}"""")
        body.append(""" fill="${attr(fill)}"""")
        stroke?.let { body.append(""" stroke="${attr(it.color)}" stroke-width="${n(it.width)}"""") }
        body.append("/>")
    }

    fun circle(cx: Double, cy: Double, r: Double, fill: String) {
        body.append("""<circle cx="${n(cx)}" cy="${n(cy)}" r="${n(r)}" fill="${attr(fill)}"/>""")
    }

    /**
     * [value] with its baseline at [y], cut with an ellipsis to [maxWidth] when given (measured with the embedded fonts).
     * Returns the width of the text drawn.
     */
    fun text(x: Double, y: Double, value: String, style: TextStyle, anchor: Anchor = Anchor.START, maxWidth: Double? = null): Double {
        val font = Fonts.of(style.bold)
        val shown = maxWidth?.let { fit(value, font, style.size, it) } ?: value
        body.append("""<text x="${n(x)}" y="${n(y)}" font-size="${n(style.size)}" fill="${attr(style.fill)}"""")
        if (style.bold) body.append(""" font-weight="700"""")
        if (anchor != Anchor.START) body.append(""" text-anchor="${anchor.value}"""")
        body.append(""" xml:space="preserve">""").append(escape(shown)).append("</text>")
        return font.width(shown, style.size)
    }

    /** An SVG document [svg] (e.g. a logo) drawn in the box [x], [y], [width], [height], centered in it. */
    fun image(x: Double, y: Double, width: Double, height: Double, svg: String) {
        val data = java.util.Base64.getEncoder().encodeToString(svg.toByteArray())
        body.append(
            """<image x="${n(x)}" y="${n(y)}" width="${n(width)}" height="${n(height)}" preserveAspectRatio="xMidYMid meet" """ +
                """href="data:image/svg+xml;base64,$data"/>""",
        )
    }

    fun group(translateX: Double = 0.0, translateY: Double = 0.0, block: SvgBuilder.() -> Unit) {
        body.append("""<g transform="translate(${n(translateX)} ${n(translateY)})">""")
        block()
        body.append("</g>")
    }

    private fun attr(value: String): String = escape(value).replace("\"", "&quot;")

    companion object {
        /** A coordinate: at most 2 decimals, no exponent. */
        internal fun n(value: Double): String =
            if (value == Math.rint(value)) value.toLong().toString() else String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')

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
