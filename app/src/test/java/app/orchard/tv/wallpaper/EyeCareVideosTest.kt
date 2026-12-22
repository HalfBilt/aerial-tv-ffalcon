package app.orchard.tv.wallpaper

import android.content.Context
import android.media.MediaMetadataRetriever
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class EyeCareVideosTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val root get() = File(context.filesDir, "eye-care-videos")

    private fun upload(): File = File.createTempFile("eye", ".mp4", context.cacheDir).apply {
        writeText("eye-care bytes")
        ShadowMediaMetadataRetriever.addMetadata(absolutePath, MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO, "yes")
        ShadowMediaMetadataRetriever.addMetadata(absolutePath, MediaMetadataRetriever.METADATA_KEY_DURATION, "2000")
    }

    private fun stored(id: String, bytes: Long = 1) = File(root, id).apply {
        mkdirs()
        File(this, "info.json").writeText(JSONObject().put("name", "eyes.mp4").toString())
        RandomAccessFile(File(this, "video.mp4"), "rw").use { it.setLength(bytes) }
    }

    @Test
    fun uploadedEyeCareVideoIsSeparateFromScreensaverVideos() {
        val video = EyeCareVideos.add(context, upload(), "eyes.mp4")
        assertNotNull(video)
        assertEquals("eyes.mp4", video!!.name)
        assertEquals(listOf(video), EyeCareVideos.all(context))
        assertTrue(ScreensaverVideos.all(context).isEmpty())
    }

    @Test
    fun rejectedUploadsDoNotPublish() {
        assertNull(EyeCareVideos.add(context, upload(), "eyes.avi"))
        val info = stored("a".repeat(32))
        assertTrue(EyeCareVideos.delete(context, info.name))
        assertTrue(EyeCareVideos.all(context).isEmpty())
    }

    @Test
    fun libraryKeepsTheLastFreeSpaceAndHasACap() {
        repeat(16) { stored(it.toString().padStart(32, '0')) }
        assertEquals(0L, EyeCareVideos.room(context))
        assertNull(EyeCareVideos.add(context, upload(), "one-more.mp4"))
        assertEquals(16, EyeCareVideos.all(context).size)
    }
}
