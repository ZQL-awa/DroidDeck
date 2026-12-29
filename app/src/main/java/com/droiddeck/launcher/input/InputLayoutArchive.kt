package com.droiddeck.launcher.input

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal object InputLayoutArchive {
    private const val MANIFEST = "layout.json"
    private const val MAX_METADATA = 1_000_000
    private const val MAX_IMAGE = 2_000_000

    fun fileName(layout: SavedInputLayout) =
        layout.name.filter { it.isLetterOrDigit() || it in " ._-" }.trim().ifBlank { "DroidDeck" } + ".ddlayout"

    private fun images(layout: SavedInputLayout) = (layout.elements + layout.rotated)
        .flatMap { listOf(it.image, it.decoration.backgroundImage) }.filter(String::isNotEmpty).distinct()

    private val managed = Regex("layout_[0-9a-f-]{36}\\.png")

    internal fun importedImages(library: InputLibrary) = library.layouts.flatMap(::images).filterTo(mutableSetOf(), managed::matches)

    internal fun discardUnused(context: Context, names: Iterable<String>, documents: Collection<*>) {
        for (name in names) {
            if (managed.matches(name) && documents.none { it is String && name in it })
                InputButtonImages.discardImport(context, name)
        }
    }

    private fun BitmapFactory.Options.portable() = outMimeType == "image/png" &&
        outWidth in 1..InputButtonImages.MAX_SIZE_PX && outHeight in 1..InputButtonImages.MAX_SIZE_PX

    private fun portableImage(context: Context, name: String): ByteArray {
        val file = requireNotNull(InputButtonImages.file(context, name))
        if (file.length() in 1L..MAX_IMAGE.toLong()) {
            val bytes = file.inputStream().use { it.readLimited(MAX_IMAGE) }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.portable()) {
                requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).recycle()
                return bytes
            }
        }
        // Older imports scaled with display density and can exceed the portable resolution.
        val bitmap = requireNotNull(InputButtonImages.load(context, name))
        val out = ByteArrayOutputStream()
        require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) && out.size() <= MAX_IMAGE)
        return out.toByteArray()
    }

    fun write(context: Context, output: OutputStream, layout: SavedInputLayout, bindings: SavedInputBindings) {
        require(layout.editable && bindings.compatible(layout))
        val metadata = JSONObject().put("version", 1)
            .put("layout", InputLibraries.encodeLayout(layout))
            .put("bindings", InputLibraries.encodeBindings(bindings.copy(name = layout.name)))
            .toString().toByteArray()
        require(metadata.size <= MAX_METADATA)
        ZipOutputStream(output.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(metadata)
            zip.closeEntry()
            for ((index, name) in images(layout).withIndex()) {
                val image = portableImage(context, name)
                zip.putNextEntry(ZipEntry("$index.png"))
                zip.write(image)
                zip.closeEntry()
            }
        }
    }

    private fun InputStream.readLimited(max: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= max)
            bytes.write(buffer, 0, count)
        }
        return bytes.toByteArray()
    }

    fun read(context: Context, input: InputStream, screen: InputLayoutScreen,
        legacy: (String) -> Pair<SavedInputLayout, SavedInputBindings>?): Pair<SavedInputLayout, SavedInputBindings>? {
        val stream = input.buffered()
        stream.mark(2)
        val archive = stream.read() == 'P'.code && stream.read() == 'K'.code
        stream.reset()
        if (!archive) return legacy(stream.readLimited(MAX_METADATA).toString(Charsets.UTF_8))
        val files = mutableMapOf<String, String>()
        try {
            return ZipInputStream(stream).use { zip ->
                require(zip.nextEntry?.name == MANIFEST)
                val metadata = JSONObject(zip.readLimited(MAX_METADATA).toString(Charsets.UTF_8))
                require(metadata.getInt("version") == 1)
                val layout = InputLibraries.decodeLayout(metadata.getJSONObject("layout"))
                val bindings = InputLibraries.decodeBindings(metadata.getJSONObject("bindings"))
                require(layout.editable && bindings.compatible(layout) && bindings.keys.isEmpty())
                require(layout.elements.size <= 64 && layout.rotated.size <= 64)
                for ((index, name) in images(layout).withIndex()) {
                    require(InputButtonImages.validName(name) && zip.nextEntry?.name == "$index.png")
                    val data = zip.readLimited(MAX_IMAGE)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                    require(bounds.portable())
                    requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size)).recycle()
                    if (files.isEmpty()) InputLibraries.sweepImports(context)
                    val local = "layout_${newInputId()}.png"
                    files[name] = local
                    requireNotNull(InputButtonImages.file(context, local)).apply {
                        parentFile?.mkdirs()
                        writeBytes(data)
                    }
                }
                require(zip.nextEntry == null)
                fun remap(items: List<InputSurfaceElement>) = items.map { e ->
                    e.copy(image = files[e.image].orEmpty(),
                        decoration = e.decoration.copy(backgroundImage = files[e.decoration.backgroundImage].orEmpty()))
                }
                val saved = layout.derived(newInputId(), layout.name).copy(screen = screen,
                    elements = remap(layout.elements), rotated = remap(layout.rotated))
                saved to bindings.copy(id = newInputId(), layoutId = saved.id)
            }
        } catch (failure: Exception) {
            files.values.forEach { InputButtonImages.discardImport(context, it) }
            throw failure
        }
    }

    suspend fun importInto(context: Context, screen: InputLayoutScreen, open: () -> InputStream?,
        legacy: (String) -> Pair<SavedInputLayout, SavedInputBindings>?,
        accept: (Pair<SavedInputLayout, SavedInputBindings>) -> Boolean): Boolean {
        var staged: SavedInputLayout? = null
        try {
            val result = withContext(Dispatchers.IO) {
                open()?.use { input ->
                    read(context, input, screen, legacy)?.also { staged = it.first }
                }
            } ?: return false
            if (!accept(result)) return false
            staged = null
            return true
        } finally {
            // Cancellation may prevent withContext from delivering the decoded result.
            staged?.let { layout ->
                withContext(NonCancellable + Dispatchers.IO) { InputLibraries.discardImports(context, images(layout)) }
            }
        }
    }
}
