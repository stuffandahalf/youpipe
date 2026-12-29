// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.pages

import io.vertx.ext.web.RoutingContext
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeStreamLinkHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamExtractor
import me.ganorton.youpipe.BasePage
import me.ganorton.youpipe.utilities.DashManifest
import me.ganorton.youpipe.utilities.LinkUtility
import me.ganorton.youpipe.utilities.RoutingUtil
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

public class StreamPage(basePath: String) : BasePage("$basePath/:id", basePath) {
	public override val defaultTab = "related"
	public override val tabs = arrayOf(
		TabHandler("comments", this::handleComments),
		TabHandler("related", this::handleRelated),
		TabHandler("description", this::handleDescription))

	protected override fun setup(ctx: RoutingContext) {
		super.setup(ctx)

		var streamExtractor = ctx.data<StreamExtractor>()["extractor"]
        if (streamExtractor != null) {
            return
        }

        val linkHandler = YoutubeStreamLinkHandlerFactory.getInstance()
        streamExtractor = this.service.getStreamExtractor(linkHandler.getUrl(ctx.data<String>()["id"]))
        streamExtractor.fetchPage()
        streamExtractor.getDescription()
        ctx.data<StreamExtractor>().put("extractor", streamExtractor)
    }

    public override fun handle(ctx: RoutingContext) {
        val source = ctx.request().getHeader("HX-Source") ?: ""
        if (source.contains("playback-quality-form")) {
            ctx.data<Boolean>().put(RoutingUtil.PRESERVE_SCROLL_KEY, true)
        }
        val extractor = ctx.data<StreamExtractor>()["extractor"]

        /* YouTube serves high-quality video as separate video-only and audio-only
         * tracks; fall back to combined streams when nothing is split. */
        val videoOnly = extractor!!.getVideoOnlyStreams()
        val videos = DashManifest.bestPerResolution(if (videoOnly.isNotEmpty()) videoOnly else extractor.getVideoStreams())
        if (videos.isEmpty()) {
            throw IllegalStateException("no playable streams for this video")
        }

        val streamList = videos.map {
            StreamOption(it.getItag(), it.getResolution() ?: "", it.getFormat()?.getSuffix()?.lowercase() ?: "")
        }
        ctx.data<List<StreamOption>>().put("streamList", streamList)

        var selectedStream = streamList[0]
        /* use ctx.queryParam (not request().getParam) so the selection survives the
         * reroute to the default tab, which resets the request query string */
        val requestedItag = ctx.queryParam("stream").getOrNull(0)?.toIntOrNull()
        if (requestedItag != null) {
            streamList.find { it.itag == requestedItag }?.let { selectedStream = it }
        }

        val video = videos.find { it.getItag() == selectedStream.itag } ?: videos[0]

        ctx.data<StreamOption>().put("selectedStream", selectedStream)

        val baseUrl = ctx.data<String>()["baseUrl"] ?: ""

        /* Audio tracks: YouTube serves each language track at several bitrates, so
         * collapse them to one entry per track (highest bitrate) for the dropdown. */
        val audioStreams = extractor.getAudioStreams()
        val audioList = DashManifest.compatibleAudio(audioStreams, video)
            .groupBy { it.getAudioTrackId() ?: it.getAudioLocale()?.toString() ?: "unknown" }
            .values
            .map { it.maxByOrNull { st -> maxOf(st.getBitrate(), st.getAverageBitrate()) }!! }
            .map {
                AudioOption(
                    it.getItag(),
                    DashManifest.audioTrackKey(it),
                    it.getAudioLocale()?.getDisplayName() ?: it.getAudioTrackId() ?: "Unknown",
                    it.getAudioTrackType()?.name ?: "")
            }
        ctx.data<List<AudioOption>>().put("audioList", audioList)

        val requestedAudio = ctx.queryParam("audio").getOrNull(0)
        val selectedAudio = requestedAudio?.let {
            DashManifest.bestAudioTrack(audioStreams, video, it)
        } ?: DashManifest.bestAudio(audioStreams, video)
        val selectedAudioSelection = selectedAudio?.let { DashManifest.audioTrackKey(it) } ?: ""
        ctx.data<Int>().put("selectedAudioItag", selectedAudio?.getItag() ?: 0)
        ctx.data<String>().put("selectedAudioSelection", selectedAudioSelection)

        val audioSuffix = audioQuery(selectedAudio)

        val manifestUrl = LinkUtility.buildUrl(baseUrl, "/api/manifest")
        ctx.data<String>().put("manifestUrl", "$manifestUrl?id=${ctx.pathParam("id")}&v=${video.getItag()}$audioSuffix")

        val muxVideo = DashManifest.nativeMuxVideo(
            video, videoOnly, extractor.getVideoStreams())
        val muxAudio = selectedAudio?.let {
            DashManifest.bestAudioTrack(
                extractor.getAudioStreams(), muxVideo, DashManifest.audioTrackKey(it))
        } ?: DashManifest.bestAudio(extractor.getAudioStreams(), muxVideo)
        val muxUrl = LinkUtility.buildUrl(baseUrl, "/api/mux") +
            "?id=${ctx.pathParam("id")}&v=${muxVideo.getItag()}${audioQuery(muxAudio)}"
        ctx.data<String>().put("muxUrl", muxUrl)
        ctx.data<String>().put("muxType", "video/${DashManifest.containerFor(muxVideo, muxAudio)}")

        /* direct progressive URL for browsers that cannot run Shaka. YouTube only
         * returns combined streams for low resolutions; use the mux when no combined
         * stream exists so the native fallback retains audio. */
        val combined = extractor.getVideoStreams()
        val fallbackStream = combined.find { it.getResolution() == video.getResolution() } ?: combined.firstOrNull()
        val fallbackUrl = fallbackStream?.getContent() ?: muxUrl
        ctx.data<String>().put("fallbackUrl", fallbackUrl)
        ctx.data<String>().put("thumbnailUrl", extractor.getThumbnails().sortedBy { it.getEstimatedResolutionLevel() }.getOrNull(0)?.getUrl() ?: "")

        println("SELECTED STREAM = $selectedStream")
    }

    public fun handleComments(ctx: RoutingContext) {
        val id = ctx.pathParam("id")
        println("VIDEO ID (COMMENTS) $id")

        val linkHandler = this.service.getCommentsLHFactory().fromId(id)
        val extractor = this.service.getCommentsExtractor(linkHandler)
        val disabled = extractor.isCommentsDisabled()
        ctx.data<Boolean>().put("commentsDisabled", disabled)
        if (disabled) {
            return
        }
        this.paginationHandler(ctx) { ctx -> extractor as ListExtractor<InfoItem> }
    }

    public fun handleRelated(ctx: RoutingContext) {
        val extractor = ctx.data<StreamExtractor>()["extractor"]

        val related = extractor?.getRelatedItems()
        ctx.data<List<InfoItem>>().put("listItems", related?.getItems() ?: listOf<InfoItem>())
    }

    public fun handleDescription(ctx: RoutingContext) {
        val extractor = ctx.data<StreamExtractor>()["extractor"]
        ctx.data<String>().put("description", extractor?.getDescription()?.getContent() ?: "")
        ctx.data<String?>().put("externalUrl", extractor?.getUrl())
    }

    private fun audioQuery(stream: AudioStream?): String =
        stream?.let {
            "&a=${URLEncoder.encode(DashManifest.audioTrackKey(it), StandardCharsets.UTF_8)}"
        } ?: ""

    public data class StreamOption(val itag: Int, val quality: String, val format: String) {
        /* "1080p60 (mp4)" — the container is only shown when we know it */
        public val label: String get() = if (format.isEmpty()) quality else "$quality ($format)"
    }

    /* One entry per audio track/language; the type (e.g. DUBBED) is shown when known. */
    public data class AudioOption(
        val itag: Int,
        val selection: String,
        val language: String,
        val type: String
    ) {
        public val label: String get() = if (type.isEmpty()) language else "$language ($type)"
    }
}
