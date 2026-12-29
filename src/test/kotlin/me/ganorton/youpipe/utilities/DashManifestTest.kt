package me.ganorton.youpipe.utilities

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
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

    private fun audio(
        itag: Int,
        trackId: String = "en",
        bitrate: Int = 128_000,
        trackType: AudioTrackType? = null
    ): AudioStream {
        val itagItem = ItagItem.getItag(itag)
        return AudioStream.Builder()
            .setId(itag.toString())
            .setContent("https://example.com/audio-$itag-$trackId", true)
            .setMediaFormat(itagItem.getMediaFormat())
            .setItagItem(itagItem)
            .setAverageBitrate(bitrate)
            .setAudioTrackId(trackId)
            .setAudioTrackType(trackType)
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
    fun defaultAudioPrefersOriginalTrack() {
        val dub = audio(140, "es.1", 512_000, AudioTrackType.DUBBED)
        val originalLow = audio(140, "en.4", 128_000, AudioTrackType.ORIGINAL)
        val originalHigh = audio(140, "en.4", 256_000, AudioTrackType.ORIGINAL)

        val selected = DashManifest.bestAudio(listOf(dub, originalLow, originalHigh), video(137))

        assertEquals("en.4", selected?.getAudioTrackId())
        assertEquals(256_000, selected?.getAverageBitrate())
    }

    @Test
    fun explicitDubSelectionIsPreserved() {
        val dub = audio(140, "es.1", 256_000, AudioTrackType.DUBBED)
        val original = audio(140, "en.4", 128_000, AudioTrackType.ORIGINAL)

        val selected = DashManifest.bestAudioTrack(listOf(original, dub), video(137), "es.1")

        assertEquals("es.1", selected?.getAudioTrackId())
    }

    @Test
    fun requestedAudioTrackWithSharedItagIsPreserved() {
        val english = audio(140, "en.1", 256_000)
        val spanish = audio(140, "es.1")

        val selected = DashManifest.bestAudioTrack(listOf(english, spanish), video(137), "es.1")

        assertEquals("es.1", selected?.getAudioTrackId())
    }

    @Test
    fun requestedAudioTrackSurvivesNativeMuxContainerChange() {
        val english = audio(140, "en.4", 256_000)
        val spanish = audio(140, "es-US.10")
        val opusSpanish = audio(251, "es-US.10")

        val selected = DashManifest.bestAudioTrack(
            listOf(english, spanish, opusSpanish),
            video(137),
            DashManifest.audioTrackKey(opusSpanish))

        assertEquals(140, selected?.getItag())
        assertEquals("es-US.10", selected?.getAudioTrackId())
    }

    @Test
    fun requestedAudioTrackUsesHighestBitrateVariant() {
        val low = audio(140, "en.1", 128_000)
        val high = audio(140, "en.1", 256_000)

        val selected = DashManifest.bestAudioTrack(listOf(low, high), video(137), "en.1")

        assertEquals(256_000, selected?.getAverageBitrate())
    }

    @Test
    fun numericAudioSelectionRemainsSupported() {
        val aac = audio(140)
        val opus = audio(251)

        val selected = DashManifest.bestAudioTrack(listOf(opus, aac), video(137), "140")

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
