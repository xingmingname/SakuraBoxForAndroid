package io.nekohasekai.sagernet.appearance

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import io.nekohasekai.sagernet.branding.BrandImages
import io.nekohasekai.sagernet.branding.CustomBrand
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.json.JSONTokener

internal object AppearancePackage {
    const val MAX_METADATA_BYTES = 16 * 1024
    private const val MAX_ASSET_BYTES = 8L * 1024 * 1024
    private const val MAX_ARCHIVE_BYTES = 12L * 1024 * 1024
    private const val MAX_SOURCE_BYTES = 24L * 1024 * 1024
    private const val MAX_STORED_EDGE = 2048
    private const val FORMAT = "sakurabox-appearance"
    private const val METADATA = "theme.json"
    private const val EXPORT_BACKGROUND = "assets/background.webp"
    private val imageEntries = mapOf(
        EXPORT_BACKGROUND to "image/webp",
        "assets/background.png" to "image/png",
        "assets/background.jpg" to "image/jpeg",
        "assets/background.jpeg" to "image/jpeg",
    )
    private val hexColor = Regex("#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})")
    private val supportedKeys = setOf("format", "version", "name", "dark", "shade", "blur", "opacity", "accent", "background")

    data class Document(val profile: AppearanceProfile, val backgroundName: String?)
    fun validAsset(file: File) = file.length() in 1L..MAX_ASSET_BYTES

    fun metadata(profile: AppearanceProfile, backgroundName: String?): ByteArray = JSONObject().apply {
        put("format", FORMAT)
        put("version", 1)
        put("name", profile.name)
        put("dark", profile.dark)
        put("shade", profile.shade)
        put("blur", profile.blur)
        put("opacity", profile.opacity)
        profile.accent?.let { put("accent", String.format(Locale.ROOT, "#%06X", it and 0xffffff)) }
        backgroundName?.let { put("background", it) }
    }.toString().toByteArray(Charsets.UTF_8)

    fun readMetadata(bytes: ByteArray): Document {
        if (bytes.size !in 1..MAX_METADATA_BYTES) throw IOException("Invalid theme manifest size")
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        val reader = JSONTokener(text)
        val json = reader.nextValue() as? JSONObject ?: throw IOException("Invalid theme manifest")
        if (reader.nextClean() != '\u0000' || json.keys().asSequence().any { it !in supportedKeys }) {
            throw IOException("Invalid theme manifest fields")
        }
        if (json.opt("format") != FORMAT || json.opt("version") != 1) throw IOException("Unsupported theme format")
        val name = CustomBrand.cleanName(json.requiredString("name"))
        if (name.isEmpty()) throw IOException("Theme name is required")
        val dark = if (!json.has("dark")) false else json.opt("dark") as? Boolean ?: throw IOException("Invalid theme mode")
        val accent = if (!json.has("accent")) null else {
            val value = json.requiredString("accent")
            if (!hexColor.matches(value)) throw IOException("Invalid theme accent color")
            Color.parseColor(value) or Color.BLACK
        }
        return Document(
            AppearanceProfile("", name, dark, null, json.percent("shade", 68), json.percent("blur", 0),
                json.percent("opacity", 92), accent),
            if (json.has("background")) json.requiredString("background") else null,
        )
    }

    fun readArchive(context: Context, input: InputStream, stage: File): AppearanceProfile {
        val archive = File.createTempFile("appearance-package-", ".zip", context.cacheDir)
        var background: File? = null
        var accepted = false
        try {
            archive.outputStream().use { BoundedInput(input, MAX_ARCHIVE_BYTES).copyTo(it) }
            val count = directoryEntryCount(archive)
            val profile = ZipFile(archive).use { zip ->
                val entries = zip.entries().asSequence().take(4).toList()
                if (entries.size != count || entries.map { it.name }.distinct().size != count) {
                    throw IOException("Invalid theme entry count")
                }
                val manifest = entries.singleOrNull { it.name == METADATA && !it.isDirectory }
                    ?: throw IOException("Missing theme manifest")
                val document = verifiedEntry(zip, manifest, MAX_METADATA_BYTES.toLong()) { readMetadata(it.readBytes()) }
                val image = document.backgroundName
                val mime = image?.let { imageEntries[it] ?: throw IOException("Invalid theme image path") }
                entries.filter { it != manifest }.forEach { entry ->
                    when {
                        entry.name == "assets/" && entry.isDirectory -> verifiedEntry(zip, entry, 0) {
                            if (it.read() != -1) throw IOException("Unexpected directory data")
                        }
                        entry.name == image && mime != null && !entry.isDirectory -> verifiedEntry(zip, entry, MAX_ASSET_BYTES) {
                            background = stageImage(context, it, stage, mime)
                        }
                        else -> throw IOException("Unsupported theme entry")
                    }
                }
                if (image != null && background == null) throw IOException("Missing theme image")
                document.profile.copy(background = background)
            }
            accepted = true
            return profile
        } finally {
            archive.delete()
            if (!accepted) background?.delete()
        }
    }

    // Bound the directory before ZipFile indexes it. Entry names are never used as filesystem paths.
    private fun directoryEntryCount(archive: File): Int = RandomAccessFile(archive, "r").use { file ->
        val footerSize = 22
        val tailSize = minOf(file.length(), footerSize + 65_535L).toInt()
        val tailOffset = file.length() - tailSize
        val tail = ByteArray(tailSize)
        file.seek(tailOffset)
        file.readFully(tail)
        val suffix = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        fun shortAt(index: Int) = suffix.getShort(index).toInt() and 0xffff
        fun unsignedAt(index: Int) = suffix.getInt(index).toLong() and 0xffffffffL
        for (end in tailSize - footerSize downTo 0) {
            if (suffix.getInt(end) != 0x06054b50 || end + footerSize + shortAt(end + 20) != tailSize) continue
            val count = shortAt(end + 10)
            val size = unsignedAt(end + 12)
            val offset = unsignedAt(end + 16)
            if (shortAt(end + 4) != 0 || shortAt(end + 6) != 0 || shortAt(end + 8) != count ||
                count !in 1..3 || size !in 1L..MAX_METADATA_BYTES.toLong() || offset + size != tailOffset + end
            ) throw IOException("Invalid ZIP theme directory")
            return@use count
        }
        throw IOException("Missing ZIP theme directory")
    }

    private inline fun <T> verifiedEntry(zip: ZipFile, entry: ZipEntry, limit: Long, read: (InputStream) -> T): T {
        if (entry.size !in 0L..limit || (entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED)) {
            throw IOException("Invalid ZIP theme entry")
        }
        return CheckedInputStream(zip.getInputStream(entry), CRC32()).use { stream ->
            val value = read(BoundedInput(stream, limit))
            if (stream.checksum.value != entry.crc) throw IOException("Damaged ZIP theme entry")
            value
        }
    }

    fun writeArchive(profile: AppearanceProfile, output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(METADATA))
            zip.write(metadata(profile, EXPORT_BACKGROUND.takeIf { profile.background != null }))
            zip.closeEntry()
            profile.background?.let { background ->
                zip.putNextEntry(ZipEntry(EXPORT_BACKGROUND))
                background.inputStream().use { BoundedInput(it, MAX_ASSET_BYTES).copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    fun stageImage(context: Context, input: InputStream, stage: File, expectedMime: String? = null): File {
        val source = File.createTempFile("appearance-input-", ".image", context.cacheDir)
        try {
            source.outputStream().use {
                BoundedInput(input, if (expectedMime == null) MAX_SOURCE_BYTES else MAX_ASSET_BYTES).copyTo(it)
            }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.path, options)
            val mime = options.outMimeType
            if (mime !in imageEntries.values || (expectedMime != null && mime != expectedMime) ||
                options.outWidth !in 1..32768 || options.outHeight !in 1..32768 ||
                options.outWidth.toLong() * options.outHeight > 48_000_000L
            ) throw IOException("Invalid background image")
            val longest = maxOf(options.outWidth, options.outHeight)
            options.inSampleSize = 1
            while ((longest + options.inSampleSize - 1) / options.inSampleSize > MAX_STORED_EDGE) options.inSampleSize *= 2
            options.inJustDecodeBounds = false
            options.inPreferredConfig = Bitmap.Config.ARGB_8888
            val bitmap = BitmapFactory.decodeFile(source.path, options) ?: throw IOException("Invalid background image")
            try {
                val target = File.createTempFile("stage-", ".webp", stage)
                try {
                    // Keep bytes of an exported background rather than accumulating compression loss.
                    if (expectedMime == "image/webp" && options.inSampleSize == 1) {
                        source.copyTo(target, overwrite = true)
                    } else {
                        val oriented = if (mime == "image/jpeg") BrandImages.orientJpeg(source, bitmap) else bitmap
                        try {
                            writeImage(target, oriented)
                        } finally {
                            if (oriented !== bitmap) oriented.recycle()
                        }
                    }
                    if (!validAsset(target)) throw IOException("Stored image exceeds its size limit")
                    return target
                } catch (error: Exception) {
                    target.delete()
                    throw error
                }
            } finally {
                bitmap.recycle()
            }
        } finally {
            source.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun writeImage(file: File, bitmap: Bitmap) {
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        file.outputStream().use { output ->
            if (!bitmap.compress(format, 88, output)) throw IOException("Could not store background image")
            output.fd.sync()
        }
    }

    private fun JSONObject.requiredString(key: String): String =
        opt(key) as? String ?: throw IOException("Invalid theme string")

    private fun JSONObject.percent(key: String, fallback: Int): Int = if (!has(key)) fallback else
        (opt(key) as? Int)?.takeIf { it in 0..100 } ?: throw IOException("Invalid theme percentage")

    private class BoundedInput(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun read(): Int {
            val byte = super.read()
            if (byte != -1) consume(1)
            return byte
        }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            val read = super.read(buffer, offset, minOf(count.toLong(), remaining + 1).toInt())
            if (read > 0) consume(read.toLong())
            return read
        }

        private fun consume(count: Long) {
            remaining -= count
            if (remaining < 0) throw IOException("Theme data exceeds its size limit")
        }
    }
}
