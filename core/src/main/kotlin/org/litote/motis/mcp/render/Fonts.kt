package org.litote.motis.mcp.render

import java.nio.ByteBuffer

/**
 * A TrueType font embedded in the images, with the advance widths of its glyphs: the layout of an image (truncation of
 * the long names) needs the width of a text before resvg draws it. Kerning is ignored: a text is a little narrower than
 * measured, never wider.
 */
class Font(val data: ByteArray) {
    private val buffer: ByteBuffer = ByteBuffer.wrap(data)
    private val tables: Map<String, Int> =
        (0 until buffer.getShort(4).toUnsignedInt()).associate { index ->
            val record = 12 + 16 * index
            String(data, record, 4, Charsets.US_ASCII) to buffer.getInt(record + 8)
        }

    private val unitsPerEm: Int = buffer.getShort(table("head") + 18).toUnsignedInt()
    private val metricsCount: Int = buffer.getShort(table("hhea") + 34).toUnsignedInt()
    private val advances: IntArray = IntArray(metricsCount) { buffer.getShort(table("hmtx") + 4 * it).toUnsignedInt() }
    private val glyphs: Map<Int, Int> = readCmap()

    private fun table(tag: String): Int = tables[tag] ?: error("no $tag table in the font")

    /** Width of [text] at [size] pixels. */
    fun width(text: String, size: Double): Double =
        text.codePoints().toArray().sumOf { advance(glyphs[it] ?: 0) } * size / unitsPerEm

    /**
     * Depth of the letters below their baseline at [size] pixels (the descender of the font, e.g. the leg of a "p"): a
     * positive length.
     */
    fun descent(size: Double): Double = -buffer.getShort(table("hhea") + 6) * size / unitsPerEm

    /** True when the font has a glyph for every letter of [text]. */
    fun covers(text: String): Boolean = text.codePoints().allMatch { Character.isWhitespace(it) || it in glyphs }

    private fun advance(glyph: Int): Int = advances[minOf(glyph, metricsCount - 1)]

    /** Unicode code point → glyph, from the Unicode subtable of the cmap (format 12, else 4). */
    private fun readCmap(): Map<Int, Int> {
        val cmap = table("cmap")
        val subtables =
            (0 until buffer.getShort(cmap + 2).toUnsignedInt()).map { index ->
                val record = cmap + 4 + 8 * index
                val platform = buffer.getShort(record).toUnsignedInt()
                val encoding = buffer.getShort(record + 2).toUnsignedInt()
                val offset = cmap + buffer.getInt(record + 4)
                Triple(platform, encoding, offset)
            }
        val format = { offset: Int -> buffer.getShort(offset).toUnsignedInt() }
        val full = subtables.firstOrNull { (platform, encoding, offset) -> (platform == 3 && encoding == 10 || platform == 0) && format(offset) == 12 }
        if (full != null) return readFormat12(full.third)
        val basic =
            subtables.firstOrNull { (platform, encoding, offset) -> (platform == 3 && encoding == 1 || platform == 0) && format(offset) == 4 }
                ?: error("no Unicode cmap in the font")
        return readFormat4(basic.third)
    }

    private fun readFormat12(offset: Int): Map<Int, Int> {
        val groups = buffer.getInt(offset + 12)
        return buildMap {
            repeat(groups) { index ->
                val group = offset + 16 + 12 * index
                val start = buffer.getInt(group)
                val end = buffer.getInt(group + 4)
                val glyph = buffer.getInt(group + 8)
                for (code in start..end) put(code, glyph + code - start)
            }
        }
    }

    private fun readFormat4(offset: Int): Map<Int, Int> {
        val segments = buffer.getShort(offset + 6).toUnsignedInt() / 2
        val ends = offset + 14
        val starts = ends + 2 * segments + 2
        val deltas = starts + 2 * segments
        val rangeOffsets = deltas + 2 * segments
        return buildMap {
            repeat(segments) { index ->
                val start = buffer.getShort(starts + 2 * index).toUnsignedInt()
                val end = buffer.getShort(ends + 2 * index).toUnsignedInt()
                val delta = buffer.getShort(deltas + 2 * index).toInt()
                val rangeAddress = rangeOffsets + 2 * index
                val rangeOffset = buffer.getShort(rangeAddress).toUnsignedInt()
                if (start == 0xFFFF) return@repeat
                for (code in start..end) {
                    val glyph = format4Glyph(code, start, delta, rangeOffset, rangeAddress)
                    if (glyph != 0) put(code, glyph)
                }
            }
        }
    }

    /** The glyph of [code] in the segment of a format 4 table starting at [start], 0 when none. */
    private fun format4Glyph(code: Int, start: Int, delta: Int, rangeOffset: Int, rangeAddress: Int): Int {
        if (rangeOffset == 0) return (code + delta) and 0xFFFF
        val glyph = buffer.getShort(rangeAddress + rangeOffset + 2 * (code - start)).toUnsignedInt()
        return if (glyph == 0) 0 else (glyph + delta) and 0xFFFF
    }

    private fun Short.toUnsignedInt(): Int = toInt() and 0xFFFF
}

/** The fonts of the images: Noto Sans (SIL Open Font License, see render/fonts/OFL.txt), the only family of the SVGs. */
object Fonts {
    const val FAMILY: String = "Noto Sans"

    val regular: Font by lazy { Font(resource("NotoSans-Regular.ttf")) }
    val bold: Font by lazy { Font(resource("NotoSans-Bold.ttf")) }

    fun of(bold: Boolean): Font = if (bold) this.bold else regular

    private fun resource(name: String): ByteArray =
        Fonts::class.java.getResourceAsStream("/render/fonts/$name")?.use { it.readBytes() } ?: error("font $name not found")
}

/** [text] cut to [maxWidth] pixels at [size] in [font], with an ellipsis when cut. */
fun fit(text: String, font: Font, size: Double, maxWidth: Double): String {
    if (font.width(text, size) <= maxWidth) return text
    val ellipsis = "…"
    val codePoints = text.codePoints().toArray()
    var count = codePoints.size
    while (count > 0) {
        val candidate = String(codePoints, 0, count).trimEnd() + ellipsis
        if (font.width(candidate, size) <= maxWidth) return candidate
        count--
    }
    return ellipsis
}
