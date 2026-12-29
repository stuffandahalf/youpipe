// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.utilities

import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Base64

/*
 * Builds a single DASH manifest (MPD) that pairs a video-only stream with an
 * audio-only stream. YouTube serves high-quality video as separate video and
 * audio tracks; Shaka Player merges the two AdaptationSets back together at
 * playback time, so no server-side muxing is required.
 *
 * Every BaseURL points at our own proxy (/api/stream) rather than googlevideo.com
 * directly: a browser cannot fetch cross-origin segment ranges from YouTube with
 * fetch() (which is what Shaka uses), so we relay the range requests through the
 * app. See ApiController for the proxy route; the paths are prefixed with the base
 * URL so the manifest stays valid behind a reverse proxy.
 */
public object DashManifest {
	private const val PROXY_PATH = "/api/stream"

    /* Containers ranked low -> high, matching NewPipe's ListHelper: MP4 (H.264) is
     * the most broadly decodable, then WebM (VP9), then 3GP. */
    private val VIDEO_FORMAT_RANK = listOf(MediaFormat.v3GPP, MediaFormat.WEBM, MediaFormat.MPEG_4)

    /* Audio containers that pair cleanly with each video container. Shaka muxes the
     * two AdaptationSets in the browser, so they have to share a family. */
    private val AUDIO_FOR_VIDEO = mapOf(
        MediaFormat.MPEG_4 to listOf(MediaFormat.M4A),
        MediaFormat.WEBM to listOf(MediaFormat.WEBMA_OPUS, MediaFormat.WEBMA, MediaFormat.OPUS),
        MediaFormat.v3GPP to listOf(MediaFormat.M4A)
    )

    public fun containerFor(video: VideoStream, audio: AudioStream?): String {
        val webmVideo = video.getCodec()?.lowercase() in listOf("vp9", "vp8")
        val webmAudio = audio == null || audio.getCodec()?.lowercase() in listOf("opus", "vorbis")
        return if (webmVideo && webmAudio) "webm" else "mp4"
    }

	/* Encode a googlevideo URL into a single, query-safe path segment. The app's base
	 * URL (the path the app is mounted under when behind a reverse proxy) is prepended
	 * so the manifest works whether the app is served directly or under a preset path. */
	public fun proxyUrl(url: String, baseUrl: String): String {
		val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(url.toByteArray())
        return "${LinkUtility.buildUrl(baseUrl, PROXY_PATH)}?u=$encoded"
    }

    /* YouTube offers every resolution in more than one container (1080p is both
     * itag 137 MP4 and itag 248 WebM), which shows up as duplicate entries in the
     * quality picker. Collapse each resolution to one stream: best container first,
     * then highest frame rate, then highest bitrate. */
    public fun bestPerResolution(videoStreams: List<VideoStream>): List<VideoStream> {
        val best = HashMap<String, VideoStream>()

        for (stream in videoStreams) {
            /* "1080p60" and "1080p" are the same resolution, so normalize the key */
            val key = stream.getResolution()?.replace("p\\d+$".toRegex(), "p") ?: ""
            val current = best[key]
            if (current == null || compare(stream, current) > 0) {
                best[key] = stream
            }
        }

        return best.values.sortedWith(
            compareByDescending<VideoStream> { it.getHeight() }
                .thenComparing(compareByDescending<VideoStream> { it.getFps() })
                .thenComparing(compareByDescending<VideoStream> { it.getBitrate() })
        )
    }

    /* Higher is better. */
    private fun compare(a: VideoStream, b: VideoStream): Int {
        val format = formatRank(a.getFormat()) - formatRank(b.getFormat())
        if (format != 0) return format

        val fps = a.getFps() - b.getFps()
        if (fps != 0) return fps

        return a.getBitrate() - b.getBitrate()
    }

    private fun formatRank(format: MediaFormat?): Int {
        val index = VIDEO_FORMAT_RANK.indexOf(format)
        return if (index < 0) -1 else index
    }

    public fun nativeMuxVideo(
        requested: VideoStream,
        videoOnly: List<VideoStream>,
        combined: List<VideoStream>
    ): VideoStream {
        if (requested.getFormat() == MediaFormat.MPEG_4) return requested
        val mp4Videos = bestPerResolution(videoOnly.filter { it.getFormat() == MediaFormat.MPEG_4 })
        return mp4Videos.find { it.getResolution() == requested.getResolution() }
            ?: mp4Videos.firstOrNull()
            ?: bestPerResolution(combined.filter { it.getFormat() == MediaFormat.MPEG_4 }).firstOrNull()
            ?: requested
    }

    public fun compatibleAudio(audioStreams: List<AudioStream>, video: VideoStream): List<AudioStream> {
        val preferred = AUDIO_FOR_VIDEO[video.getFormat()] ?: listOf(MediaFormat.M4A)
        return audioStreams.filter { it.getFormat() in preferred }
    }

    public fun audioTrackKey(stream: AudioStream): String =
        stream.getAudioTrackId()?.takeIf { it.isNotBlank() }
            ?: stream.getAudioLocale()?.toString()
            ?: stream.getItag().toString()

    /* Pick the audio track whose container matches the chosen video so Shaka can
     * mux them cleanly (webm video -> opus/weba audio, mp4 video -> m4a audio). */
    public fun bestAudio(
        audioStreams: List<AudioStream>,
        video: VideoStream,
        requestedAudioItag: Int? = null
    ): AudioStream? = selectAudio(audioStreams, video, requestedAudioItag?.toString())

    public fun bestAudioTrack(
        audioStreams: List<AudioStream>,
        video: VideoStream,
        requestedAudio: String
    ): AudioStream? = selectAudio(audioStreams, video, requestedAudio)

    private fun selectAudio(
        audioStreams: List<AudioStream>,
        video: VideoStream,
        requestedAudio: String?
    ): AudioStream? {
        val compatible = compatibleAudio(audioStreams, video)
        if (requestedAudio != null) {
            val requestedItag = requestedAudio.toIntOrNull()
            val matches = if (requestedItag != null) {
                compatible.filter { it.getItag() == requestedItag }
            } else {
                compatible.filter { audioTrackKey(it) == requestedAudio }
            }
            matches.maxByOrNull { maxOf(it.getBitrate(), it.getAverageBitrate()) }?.let { return it }
        }

        val defaultPool = compatible.filter { it.getAudioTrackType() == AudioTrackType.ORIGINAL }
        return (if (defaultPool.isNotEmpty()) defaultPool else compatible)
            .maxByOrNull { maxOf(it.getBitrate(), it.getAverageBitrate()) }
    }

    public fun build(extractor: StreamExtractor, videoStream: VideoStream, audioStream: AudioStream?, baseUrl: String): String {
        val duration = extractor.getLength()
        if (duration <= 0) {
            return ""
        }

        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" ")
        sb.append("minBufferTime=\"PT1.5S\" profiles=\"urn:mpeg:dash:profile:isoff-main:2011\" ")
        sb.append("type=\"static\" mediaPresentationDuration=\"PT").append(duration).append("S\">\n")
        sb.append("  <Period>\n")

        val videoItag = videoStream.getItagItem()
        if (videoItag != null) {
            sb.append(adaptationSet(videoStream, videoItag, true, baseUrl))
        }

        val audioItag = audioStream?.getItagItem()
        if (audioStream != null && audioItag != null) {
            sb.append(adaptationSet(audioStream, audioItag, false, baseUrl))
        }

        sb.append("  </Period>\n</MPD>")
        return sb.toString()
    }

    private fun adaptationSet(stream: Stream, itag: ItagItem, isVideo: Boolean, baseUrl: String): String {
        val mimeType = itag.getMediaFormat()?.getMimeType() ?: (if (isVideo) "video/mp4" else "audio/mp4")
        val codec = itag.getCodec() ?: ""

        val sb = StringBuilder()
        sb.append("    <AdaptationSet id=\"").append(itag.id).append("\" ")
        sb.append("mimeType=\"").append(mimeType).append("\" ")
        sb.append("codecs=\"").append(codec).append("\" ")
        sb.append("segmentAlignment=\"true\" startWithSAP=\"1\">\n")
        sb.append("      <Representation id=\"").append(itag.id).append("\" ")
        sb.append("mimeType=\"").append(mimeType).append("\" codecs=\"").append(codec).append("\" ")
        sb.append("bandwidth=\"").append(bitrate(itag)).append("\" ")

        if (isVideo) {
            sb.append("width=\"").append(itag.getWidth()).append("\" ")
            sb.append("height=\"").append(itag.getHeight()).append("\" ")
            if (itag.getFps() > 0) {
                sb.append("frameRate=\"").append(itag.getFps()).append("\" ")
            }
        } else if (itag.getSampleRate() > 0) {
            sb.append("audioSamplingRate=\"").append(itag.getSampleRate()).append("\" ")
        }

        sb.append(">\n")
        sb.append("        <BaseURL>").append(proxyUrl(stream.getContent(), baseUrl)).append("</BaseURL>\n")

        /* Progressive YouTube streams keep the index (moov) box near the start, so a
         * SegmentBase lets Shaka range-request just the media instead of the whole file. */
        if (itag.getInitStart() >= 0 && itag.getIndexEnd() >= 0) {
            sb.append("        <SegmentBase indexRange=\"").append(itag.getIndexStart()).append("-").append(itag.getIndexEnd()).append("\">\n")
            sb.append("          <Initialization range=\"").append(itag.getInitStart()).append("-").append(itag.getInitEnd()).append("\"/>\n")
            sb.append("        </SegmentBase>\n")
        }

        sb.append("      </Representation>\n")
        sb.append("    </AdaptationSet>\n")
        return sb.toString()
    }

    private fun bitrate(itag: ItagItem): Int {
        val b = itag.getBitrate()
        return if (b > 0) b else 1_000_000
    }
}
