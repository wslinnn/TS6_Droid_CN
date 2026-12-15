package dev.tsdroid.service

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A session rebuilt from the background is refused its full foreground
 * service type on some platform versions. What it falls back to, and in
 * which order, decides whether the session comes back at all.
 */
class ForegroundTypeCandidatesTest {

    private val mediaPlayback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
    private val microphone = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    private val specialUse = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

    @Test
    fun `Android 14 and later give up the microphone, then everything but special use`() {
        val full = mediaPlayback or microphone or specialUse

        assertEquals(
            listOf(full, mediaPlayback or specialUse, specialUse),
            foregroundTypeCandidates(full, Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
    }

    @Test
    fun `Android 10 to 13 only have the microphone to give up`() {
        val full = mediaPlayback or microphone

        assertEquals(
            listOf(full, mediaPlayback),
            foregroundTypeCandidates(full, Build.VERSION_CODES.TIRAMISU),
        )
    }

    @Test
    fun `a type with nothing to give up is tried as it is`() {
        assertEquals(listOf(specialUse), foregroundTypeCandidates(specialUse, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertEquals(listOf(mediaPlayback), foregroundTypeCandidates(mediaPlayback, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }
}
