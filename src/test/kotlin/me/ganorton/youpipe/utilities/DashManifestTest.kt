package me.ganorton.youpipe.utilities

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.VideoStream

class DashManifestTest {
    private fun video(itag: Int): VideoStream {
        val itagItem = ItagItem.getItag(itag)
        return VideoStream.Builder()
            .setId(itag.toString())
            .setContent("https://example.com/video-$itag", true)
            .setMediaFormat(itagItem.getMediaFormat())
            .setItagItem(itagItem)
            .setIsVideoOnly(true)
            .setResolution("1080p")
            .build()
    }

    private fun audio(itag: Int): AudioStream {
        val itagItem = ItagItem.getItag(itag)
        return AudioStream.Builder()
            .setId(itag.toString())
            .setContent("https://example.com/audio-$itag", true)
            .setMediaFormat(itagItem.getMediaFormat())
            .setItagItem(itagItem)
            .setAverageBitrate(128_000)
            .setAudioTrackId("en")
            .build()
    }

    @Test
    fun requestedIncompatibleAudioFallsBackToMatchingContainer() {
        val aac = audio(140)
        val opus = audio(251)

        val selected = DashManifest.bestAudio(listOf(opus, aac), video(137), 251)

        assertEquals(aac.getItag(), selected?.getItag())
    }

    @Test
    fun requestedCompatibleAudioIsPreserved() {
        val aac = audio(140)
        val opus = audio(251)

        val selected = DashManifest.bestAudio(listOf(opus, aac), video(137), 140)

        assertEquals(aac.getItag(), selected?.getItag())
    }

    @Test
    fun incompatibleOnlyAudioIsNotIncluded() {
        assertNull(DashManifest.bestAudio(listOf(audio(251)), video(137)))
    }

    @Test
    fun webmVideoRetainsOpusAudio() {
        val opus = audio(251)

        val selected = DashManifest.bestAudio(listOf(opus, audio(140)), video(248), 251)

        assertEquals(opus.getItag(), selected?.getItag())
    }

    @Test
    fun nativeMuxUsesMp4WhenRequestedWebm() {
        val webm = video(248)
        val mp4 = video(137)

        val selected = DashManifest.nativeMuxVideo(webm, listOf(webm, mp4), emptyList())

        assertEquals(mp4.getItag(), selected.getItag())
    }

    @Test
    fun nativeMuxKeepsRequestedMp4() {
        val mp4 = video(137)
        val webm = video(248)

        val selected = DashManifest.nativeMuxVideo(mp4, listOf(webm, mp4), emptyList())

        assertEquals(mp4.getItag(), selected.getItag())
    }
}
