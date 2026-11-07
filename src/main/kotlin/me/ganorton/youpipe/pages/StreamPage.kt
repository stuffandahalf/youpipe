// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.pages

import io.vertx.core.Vertx
import io.vertx.ext.web.RoutingContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeStreamLinkHandlerFactory
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.stream.Stream
import me.ganorton.youpipe.BasePage
import me.ganorton.youpipe.utilities.StreamMuxer

public class StreamPage(basePath: String, vertx: Vertx) : BasePage("$basePath/:id", basePath) {
	private val muxer = StreamMuxer(vertx)

	/* the extractor holds signed googlevideo URLs valid for hours; reusing it means a
	   seek restart does not pay for another YouTube page fetch. TTL keeps signatures fresh */
	private data class CachedExtractor(val extractor: StreamExtractor, val fetchedAt: Long)
	private val extractorCache = ConcurrentHashMap<String, CachedExtractor>()
	private val extractorTtlMs = 10L * 60 * 1000

	/* served at /watch/:id/stream so the muxed file is not caught by the tab routes */
	public override val supportHandlers = mapOf(
		"stream" to this::handleStream,
		"streams.json" to this::handleStreamsJson)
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

		val videoId = ctx.data<String>()["id"]!!
		val cached = extractorCache[videoId]
		if (cached != null && System.currentTimeMillis() - cached.fetchedAt < extractorTtlMs) {
			ctx.data<StreamExtractor>().put("extractor", cached.extractor)
			return
		}

		val linkHandler = YoutubeStreamLinkHandlerFactory.getInstance()
		streamExtractor = this.service.getStreamExtractor(linkHandler.getUrl(videoId))
		streamExtractor.fetchPage()
		streamExtractor.getDescription()
		extractorCache[videoId] = CachedExtractor(streamExtractor, System.currentTimeMillis())
		ctx.data<StreamExtractor>().put("extractor", streamExtractor)
	}

	public override fun handle(ctx: RoutingContext) {
		val extractor = ctx.data<StreamExtractor>()["extractor"]

		val streamList = arrayOf(
			extractor!!.getVideoStreams()
				.map { StreamOption(it.getResolution(), true, it.getFormat()?.getMimeType() ?: "video/mp4", it.getContent(), it.getItag(), 0, it.getCodec()) },
			extractor!!.getVideoOnlyStreams()
                /* vp9 and avc1 both remux without transcoding; VP9 goes into WebM because
                   Firefox-side browsers cannot decode VP9 inside an MP4 container */
				.map { StreamOption(it.getResolution(), false, if (isWebmCodec(it.getCodec())) "video/webm" else "video/mp4", it.getContent(), it.getItag(), pickAudio(extractor, it.getCodec())?.getItag() ?: 0, it.getCodec()) }).flatMap { it }
		ctx.data<List<StreamOption>>().put("streamList", streamList)

		var selectedStream = streamList[0]
		/* use ctx.queryParams(), not request().getParam(): the tab reroute drops the raw
		   request query, but Vert.x preserves the parsed params on the context */
		val selectedStreamEncoded = ctx.queryParams()["stream"]
		if (selectedStreamEncoded != null) {
			try {
				selectedStream = Json.decodeFromString<StreamOption>(selectedStreamEncoded.replace('\'', '"'))
			} catch (e: Exception) {
                println("Invalid stream selection: $e")
            }
        } else {
			val quality = ctx.queryParam("q").getOrNull(0)
			val direct = ctx.queryParam("d").getOrNull(0)?.toBoolean() ?: quality == null
			println("quality=$quality, direct=$direct")
			var stream: StreamOption? = null
			if (quality != null) {
				stream = streamList.find { it.quality == quality && it.direct == direct }
			}
			if (stream != null) {
				selectedStream = stream
			}
		}
		ctx.data<StreamOption>().put("selectedStream", selectedStream)
		ctx.data<Long>().put("duration", extractor.getLength())
		val videoCodec = selectedStream.codec ?: "avc1.42E01E"
		ctx.data<String>().put("mseCodecs", if (isWebmCodec(videoCodec)) "$videoCodec,opus" else "$videoCodec,mp4a.40.2")
		ctx.data<String>().put("thumbnailUrl", extractor.getThumbnails().sortedBy { it.getEstimatedResolutionLevel() }.getOrNull(0)?.getUrl() ?: "")

		if (ctx.data<Boolean>()["primaryEndpoint"] != true) {
			//ctx.data<String>().put("pageTemplate", "watch/player")
			/*ctx.data<RouteChangeOptions>().put("urlUpdateOptions",
				RouteChangeOptions(route="${ctx.data<String>()["basePath"]}?q=${selectedStream.quality}&d=${selectedStream.direct}", updateMethod="HX-Replace-Url"))*/
		}

		println("SELECTED STREAM = $selectedStream")
	}

	/* pairs each video-only stream with the best compatible audio track: VP9 streams
	   are piped as WebM, so they need an opus track that can be copied unmodified */
	private fun isWebmCodec(codec: String?) = listOf("vp9", "vp8").contains(codec?.lowercase())

	private fun pickAudio(extractor: StreamExtractor, videoCodec: String? = null) = 
		if (isWebmCodec(videoCodec))
			extractor.getAudioStreams()
				.filter { it.getCodec() == "opus" }
				.maxByOrNull { it.getBitrate() ?: 0 }
		else
			extractor.getAudioStreams()
				.filter { it.getCodec() == "m4a" || it.getCodec() == "aac" } /* AAC keeps the muxed MP4 broadly playable */
				.maxByOrNull { it.getBitrate() ?: 0 }
		?: extractor.getAudioStreams().maxByOrNull { it.getBitrate() ?: 0 }

	public fun handleStream(ctx: RoutingContext) {
		val extractor = ctx.data<StreamExtractor>()["extractor"]!!
		val params = ctx.queryParams()
		val videoItag = (params["v"] ?: "").toIntOrNull()
		val audioItag = (params["a"] ?: "").toIntOrNull()

		if (videoItag == null || audioItag == null) {
			ctx.response().setStatusCode(400).end("Missing v/a itag parameters")
			return
		}

		/* URLs are rebuilt server-side: Google signatures expire, so never trust client-supplied stream URLs */
		val video = extractor.getVideoStreams().plus(extractor.getVideoOnlyStreams()).find { it.getItag() == videoItag }
		val audio = extractor.getAudioStreams().find { it.getItag() == audioItag }

		if (video == null || audio == null) {
			ctx.response().setStatusCode(404).end("Requested stream not available")
			return
		}

		val isWebm = isWebmCodec(video.getCodec())

		/* the MSE player passes ?start=<sec>: fragmented pipe mode with restart-on-seek */
		val startSec = (params["start"] ?: "").toIntOrNull()

		/* dual-SourceBuffer tracks (?track=v|a&start=<sec>): Chromium cannot parse ffmpeg's
		   muxed VP9+opus WebM (cross-track cluster-relative timecode regressions from opus
		   preroll rounding), but single-track WebM pipes parse cleanly, so the player feeds
		   video and audio into separate SourceBuffers from separate pipes */
		val track = params["track"]
		if (track == "v" || track == "a") {
			if (startSec == null || !isWebm) {
				ctx.response().setStatusCode(400).end("track requires start and a webm stream")
				return
			}
			val trackItag = if (track == "v") videoItag else audioItag
			val trackUrl = if (track == "v") video.getContent() else audio.getContent()
			/* both tracks stream through the parallel feed: ffmpeg's own HTTP stack
			   gets 403'd on the same URLs the feed fetches fine. Audio additionally
			   tolerates a piped seek restart, since the pre-roll it must discard-read
			   is only tens of megabytes */
			muxer.streamSingle(ctx.response(), extractor.getId() + "-" + trackItag + "-" + track, trackUrl, startSec, track == "a")
				.onFailure { err ->
					println("TRACK FAILED: $err")
					if (!ctx.response().ended()) {
						ctx.response().setStatusCode(502).end("Track stream failed")
					}
				}
			return
		}

		if (startSec != null) {
			val cached = muxer.cachedFile(extractor.getId(), videoItag, audioItag, isWebm)
			if (cached != null) {
				/* already muxed: serve the real file so the browser can seek natively */
				serveRange(ctx, cached)
				return
			}
			muxer.streamFragmented(ctx.response(), extractor.getId(), videoItag, audioItag,
				video.getContent(), audio.getContent(), listOf("m4a", "aac").contains(audio.getCodec()?.lowercase()), startSec, isWebm)
				.onFailure { err ->
					println("STREAM FAILED: $err")
					if (!ctx.response().ended()) {
						ctx.response().setStatusCode(502).end("Stream failed")
					}
				}
			return
		}

		muxer.resolve(extractor.getId(), videoItag, audioItag, video.getContent(), audio.getContent(),
			listOf("m4a", "aac").contains(audio.getCodec()?.lowercase()), ctx.response(), isWebm)
			.onSuccess { file -> serveRange(ctx, file) }
			.onFailure { err -> 
				println("MUX FAILED: $err")
				ctx.response().setStatusCode(502).end("Stream muxing failed")
			}
	}

	public fun handleStreamsJson(ctx: RoutingContext) {
		val extractor = ctx.data<StreamExtractor>()["extractor"]!!
		val debug = ctx.queryParams()["debug"] == "1"
		val infos = ArrayList<StreamInfo>()
		for (s in extractor.getVideoStreams().plus(extractor.getVideoOnlyStreams())) {
			infos.add(StreamInfo(s.getItag(), s.getCodec(), s.getFormat()?.getMimeType() ?: "", s.getBitrate(), s.getResolution(), if (debug) s.getContent() else ""))
		}
		for (s in extractor.getAudioStreams()) {
			infos.add(StreamInfo(s.getItag(), s.getCodec(), s.getFormat()?.getMimeType() ?: "", s.getBitrate(), null, if (debug) s.getContent() else ""))
		}
		ctx.response().putHeader("Content-Type", "application/json")
		ctx.response().end(Json.encodeToString(StreamsInfo(extractor.getId(), extractor.getLength(), infos)))
	}

	@Serializable
	public data class StreamInfo(val itag: Int, val codec: String?, val mime: String, val bitrate: Int, val resolution: String?, val url: String)
	@Serializable
	public data class StreamsInfo(val id: String, val duration: Long, val streams: List<StreamInfo>)

	/* sendFile has no built-in range support; browsers need 206 responses to seek */
	private fun serveRange(ctx: RoutingContext, file: File) {
		val size = file.length()
		ctx.response().putHeader("Content-Type", if (file.extension == "webm") "video/webm" else "video/mp4")
		ctx.response().putHeader("Accept-Ranges", "bytes")

		val rangeHeader = ctx.request().getHeader("Range")
		if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) {
			println("SERVE FULL ${file.name} (no Range header)")
			ctx.response().sendFile(file.absolutePath)
			return
		}
		println("SERVE RANGE ${file.name}: $rangeHeader")

		val spec = rangeHeader.substring(6).split(",")[0].trim()
		val parts = spec.split("-")
		val start = parts[0].toLongOrNull() ?: 0L
		var end = parts.getOrNull(1)?.toLongOrNull() ?: size - 1
		if (start < 0 || start >= size) {
			ctx.response().setStatusCode(416).end("Range not satisfiable")
			return
		}
		if (end >= size) end = size - 1

		ctx.response().setStatusCode(206)
			.putHeader("Content-Range", "bytes $start-$end/$size")
			.sendFile(file.absolutePath, start, end - start + 1)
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

	@Serializable
	public data class StreamOption private constructor(val quality: String, val direct: Boolean, val mimeType: String, val codec: String?) {
		public var url: String = ""
		private set
		public var videoItag: Int = 0
		private set
		public var audioItag: Int = 0
		private set

		public constructor(quality: String, direct: Boolean, mimeType: String, url: String, videoItag: Int, audioItag: Int, codec: String?) : this(quality, direct, mimeType, codec) {
			this.url = url
			this.videoItag = videoItag
			this.audioItag = audioItag
		}

		public fun toJson(): String = Json.encodeToString(this).replace('"', '\'')
	}
}

