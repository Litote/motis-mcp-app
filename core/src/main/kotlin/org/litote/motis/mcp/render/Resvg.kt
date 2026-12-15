package org.litote.motis.mcp.render

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_FLOAT
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.nio.file.Path

private val logger: KLogger = KotlinLogging.logger {}

/** Path of the resvg library (`libresvg.so`); by default it is searched by name (`LD_LIBRARY_PATH`, e.g. the `lib/` of a Lambda). */
const val RESVG_LIBRARY_ENV: String = "MOTIS_RESVG_LIBRARY"

/** The rendering of an SVG failed (an SVG resvg cannot parse: a bug of the layout). */
class RenderException(message: String) : RuntimeException(message)

/**
 * Rasterizer of the SVG images: [resvg](https://github.com/linebender/resvg) (C API of the `resvg-capi` crate, built
 * by `native/resvg`), called with the Foreign Function and Memory API, on the JVM and in the native image (its
 * downcalls are declared in lambda/src/main/resources/META-INF/native-image/org.litote/motis-mcp-lambda/
 * reachability-metadata.json). Its options hold the embedded [Fonts] only: no system font, the images are the same
 * everywhere.
 *
 * Created once per process; the options are only read by the renderings, which can run concurrently.
 */
class Resvg private constructor(private val lookup: SymbolLookup) {
    private val linker: Linker = Linker.nativeLinker()

    private fun function(name: String, descriptor: FunctionDescriptor): MethodHandle =
        linker.downcallHandle(lookup.find(name).orElseThrow { IllegalStateException("$name not found in the resvg library") }, descriptor)

    private val optionsCreate: MethodHandle = function("resvg_options_create", FunctionDescriptor.of(ADDRESS))
    private val loadFontData: MethodHandle = function("resvg_options_load_font_data", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_LONG))
    private val setFontFamily: MethodHandle = function("resvg_options_set_font_family", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
    private val setSansSerifFamily: MethodHandle = function("resvg_options_set_sans_serif_family", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
    private val parseTree: MethodHandle = function("resvg_parse_tree_from_data", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS))
    private val treeDestroy: MethodHandle = function("resvg_tree_destroy", FunctionDescriptor.ofVoid(ADDRESS))
    private val render: MethodHandle = function("resvg_render", FunctionDescriptor.ofVoid(ADDRESS, TRANSFORM, JAVA_INT, JAVA_INT, ADDRESS))

    // never freed: the options (and their fonts) live as long as the process
    private val options: MemorySegment =
        (optionsCreate.invoke() as MemorySegment).also { options ->
            val arena = Arena.global()
            val family = arena.allocateFrom(Fonts.FAMILY)
            setFontFamily.invoke(options, family)
            setSansSerifFamily.invoke(options, family)
            listOf(Fonts.regular, Fonts.bold).forEach { font ->
                val data = arena.allocate(font.data.size.toLong()).copyFrom(MemorySegment.ofArray(font.data))
                loadFontData.invoke(options, data, font.data.size.toLong())
            }
        }

    /** The pixels of [svg] (premultiplied RGBA, 4 bytes a pixel, [Svg.width] × [Svg.height]). */
    fun render(svg: Svg): ByteArray =
        Arena.ofConfined().use { arena ->
            val source = svg.content.toByteArray()
            val data = arena.allocate(source.size.toLong()).copyFrom(MemorySegment.ofArray(source))
            val treeAddress = arena.allocate(ADDRESS)
            val error = parseTree.invoke(data, source.size.toLong(), options, treeAddress) as Int
            if (error != 0) throw RenderException("resvg could not parse the SVG (error $error)")
            val tree = treeAddress.get(ADDRESS, 0)
            try {
                val size = svg.width.toLong() * svg.height * 4
                val pixmap = arena.allocate(size)
                val transform = arena.allocate(TRANSFORM)
                IDENTITY.forEachIndexed { index, value -> transform.setAtIndex(JAVA_FLOAT, index.toLong(), value) }
                render.invoke(tree, transform, svg.width, svg.height, pixmap)
                pixmap.toArray(JAVA_BYTE)
            } finally {
                treeDestroy.invoke(tree)
            }
        }

    /** [svg] as a PNG image. */
    fun png(svg: Svg): ByteArray = Png.encode(svg.width, svg.height, render(svg))

    companion object {
        /** `resvg_transform`: the matrix a, b, c, d, e, f of six floats, passed by value. */
        private val TRANSFORM: MemoryLayout = MemoryLayout.structLayout(*Array(6) { JAVA_FLOAT })
        private val IDENTITY: FloatArray = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)

        /**
         * The resvg library of [path] (else `libresvg.so` searched by name), or null when it cannot be loaded: the
         * images are then unavailable, the rest of the server works.
         */
        fun load(path: String? = System.getenv(RESVG_LIBRARY_ENV)): Resvg? =
            try {
                val lookup =
                    path?.takeIf { it.isNotBlank() }?.let { SymbolLookup.libraryLookup(Path.of(it), Arena.global()) }
                        ?: SymbolLookup.libraryLookup(System.mapLibraryName("resvg"), Arena.global())
                Resvg(lookup)
            } catch (e: IllegalArgumentException) {
                logger.warn { "resvg library not loaded (${e.message}): no image rendering" }
                null
            } catch (e: RuntimeException) {
                // a function missing (IllegalStateException), the native access denied (IllegalCallerException)…
                logger.warn { "resvg library not usable ($e): no image rendering" }
                null
            } catch (e: LinkageError) {
                // a downcall not registered in the native image (MissingForeignRegistrationError)
                logger.warn { "resvg library not usable ($e): no image rendering" }
                null
            }
    }
}
