package app.orchard.tv.wallpaper

import android.content.Context
import android.media.MediaMetadataRetriever
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/** The owner's local eye-care films for the kids break screen. Nothing is fetched from the network. */
object EyeCareVideos {
    const val MAX_FILE_BYTES = ScreensaverVideos.MAX_FILE_BYTES
    private const val KEEP_FREE_BYTES = 1024L * 1024 * 1024
    private const val MIN_KEEP_FREE_BYTES = 256L * 1024 * 1024
    private const val MAX_VIDEOS = 16
    private val idPattern = Regex("[a-f0-9]{32}")

    private fun directory(context: Context) = File(context.filesDir, "eye-care-videos").apply { mkdirs() }

    /** Call off the main thread, including when assembling the phone page's state. */
    @Synchronized
    fun all(context: Context): List<ScreensaverVideo> = directory(context).listFiles().orEmpty()
        .filter { it.isDirectory && idPattern.matches(it.name) }
        .mapNotNull { dir ->
            runCatching {
                val file = File(dir, "video.mp4").takeIf { it.isFile && it.length() > 0 } ?: return@runCatching null
                val name = JSONObject(File(dir, "info.json").readText()).getString("name")
                ScreensaverVideo(dir.name, name, file)
            }.getOrNull()
        }.sortedBy { it.id }

    private val inFlight = mutableMapOf<File, Long>()

    @Synchronized
    fun room(context: Context, pending: Long = 0): Long {
        val films = all(context)
        if (films.size + inFlight.size >= MAX_VIDEOS) return 0
        val stored = films.sumOf { it.file.length() }
        val reserved = inFlight.values.sum()
        val written = inFlight.entries.sumOf { (part, length) -> minOf(part.length(), length) }
        val dir = directory(context)
        return roomForUpload(dir.usableSpace + pending, dir.totalSpace, stored, reserved, written)
    }

    internal fun roomForUpload(usable: Long, total: Long, stored: Long, reserved: Long, written: Long): Long {
        val free = (usable - (reserved - written)).coerceAtLeast(0L)
        val library = stored + reserved
        return minOf((free + library) / 2 - library, free - keepFree(total), MAX_FILE_BYTES).coerceAtLeast(0)
    }

    internal fun keepFree(totalBytes: Long): Long =
        if (totalBytes <= 0) KEEP_FREE_BYTES else minOf(KEEP_FREE_BYTES, totalBytes / 8).coerceAtLeast(MIN_KEEP_FREE_BYTES)

    /** A film sent as the request body, [length] bytes, written straight into its own library. */
    fun receive(context: Context, input: InputStream, length: Long, name: String): ScreensaverVideo? {
        if (length <= 0 || titleOf(name) == null) return null
        val part = File(directory(context), "import-${UUID.randomUUID().toString().replace("-", "")}.part")
        synchronized(this) {
            if (length > room(context)) return null
            inFlight[part] = length
        }
        return try {
            part.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                var left = length
                while (left > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (n < 0) return null
                    out.write(buffer, 0, n)
                    left -= n
                }
            }
            synchronized(this) {
                inFlight.remove(part)
                add(context, part, name)
            }
        } catch (e: IOException) {
            Log.w("AerialEyeCare", "eye-care video upload broke off", e)
            null
        } finally {
            synchronized(this) { inFlight.remove(part) }
            part.delete()
        }
    }

    @Synchronized
    fun add(context: Context, upload: File, name: String): ScreensaverVideo? {
        val root = directory(context)
        root.listFiles()?.filter {
            it.name.startsWith("import-") && it != upload && it !in inFlight &&
                it.lastModified() < System.currentTimeMillis() - 3_600_000
        }?.forEach { it.deleteRecursively() }
        val size = upload.length()
        if (size <= 0 || size > room(context, pending = size)) return null
        val title = titleOf(name) ?: return null
        val metadata = MediaMetadataRetriever()
        val valid = try {
            metadata.setDataSource(upload.absolutePath)
            metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" &&
                (metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) > 0
        } catch (_: Exception) { false } finally { runCatching { metadata.release() } } || hasVideoTrack(upload)
        if (!valid) {
            Log.w("AerialEyeCare", "eye-care video refused: no video track found in $size bytes")
            return null
        }

        val id = UUID.randomUUID().toString().replace("-", "")
        val staging = File(root, "import-$id")
        val target = File(root, id)
        return try {
            check(staging.mkdir())
            val film = File(staging, "video.mp4")
            if (!upload.renameTo(film)) upload.copyTo(film)
            File(staging, "info.json").writeText(JSONObject().put("name", title).toString())
            check(staging.renameTo(target))
            ScreensaverVideo(id, title, File(target, "video.mp4"))
        } catch (e: Exception) {
            Log.w("AerialEyeCare", "could not store an eye-care video", e)
            null
        } finally { staging.deleteRecursively() }
    }

    private fun hasVideoTrack(file: File): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 16) return false
        val extractor = android.media.MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount).any {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: Exception) { false } finally { runCatching { extractor.release() } }
    }

    @Synchronized
    fun delete(context: Context, id: String): Boolean {
        if (!idPattern.matches(id)) return false
        val dir = File(directory(context), id)
        return dir.isDirectory && dir.deleteRecursively()
    }

    private const val MAX_TITLE_LENGTH = 120

    internal fun titleOf(name: String): String? {
        val fileName = name.substringAfterLast('/').substringAfterLast('\\')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0) return null
        val extension = fileName.substring(dot)
        if (extension.lowercase() !in setOf(".mp4", ".mov")) return null
        var end = minOf(dot, MAX_TITLE_LENGTH - extension.length)
        if (end in 1 until dot && Character.isHighSurrogate(fileName[end - 1])) end--
        return fileName.substring(0, end) + extension
    }
}
