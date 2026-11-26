// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.pages

import io.vertx.core.Vertx
import io.vertx.ext.web.RoutingContext
import io.vertx.core.buffer.Buffer
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Arrays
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

public class StreamPage(basePath: String, vertx: Vertx) : BasePage("$basePath/:id", basePath) {
	/* the extractor holds signed googlevideo URLs valid for hours; reusing it means a
	   seek restart does not pay for another YouTube page fetch. TTL keeps signatures
   fresh, and the size cap evicts the oldest entries so a long-running server does not
   accumulate a parsed extractor (and its stream list) for every video ever watched */
	private data class CachedExtractor(val extractor: StreamExtractor, val fetchedAt: Long)
	private val extractorCache = ConcurrentHashMap<String, CachedExtractor>()
	private val extractorTtlMs = 10L * 60 * 1000
	private val maxCachedExtractors = 64

	/* support endpoints are registered before the tabs so /watch/:id/track is not
	   swallowed by the /watch/:id/:tab route */
	public override val supportHandlers = mapOf(
		"track" to this::handleTrack,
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
		/* bound the cache: evict the stalest entry before adding a new one */
		if (extractorCache.size >= maxCachedExtractors) {
			val oldest = extractorCache.entries.minByOrNull { it.value.fetchedAt }
			if (oldest != null) extractorCache.remove(oldest.key)
		}
		extractorCache[videoId] = CachedExtractor(streamExtractor, System.currentTimeMillis())
		ctx.data<StreamExtractor>().put("extractor", streamExtractor)
	}

	public override fun handle(ctx: RoutingContext) {
		val extractor = ctx.data<StreamExtractor>()["extractor"]

		val streamList = arrayOf(
			extractor!!.getVideoStreams()
				.map { StreamOption(it.getResolution(), true, it.getFormat()?.getMimeType() ?: "video/mp4", it.getContent(), it.getItag(), 0, it.getCodec()) },
			extractor!!.getVideoOnlyStreams()
                /* the player feeds raw WebM tracks into two SourceBuffers; MP4-only
                   streams would need remuxing before MSE append, so they are not offered */
                .filter { isWebmCodec(it.getCodec()) }
				.map { StreamOption(it.getResolution(), false, "video/webm", it.getContent(), it.getItag(), pickAudio(extractor, it.getCodec())?.getItag() ?: 0, it.getCodec()) }).flatMap { it }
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
		/* the best combined stream: what browsers without MSE (and non-JS clients) play */
		ctx.data<String>().put("fallbackUrl", streamList.filter { it.direct }.maxByOrNull { it.quality }?.url ?: "")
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

	/* googlevideo dislikes bare tool user agents */
	private val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

	/* pure-JS playback path: pipe one raw googlevideo track through the server so
	   the browser can fetch it same-origin (googlevideo sends no CORS headers for
	   cross-origin fetch). Bytes pass through untouched: Range requests are
   forwarded, so the player restarts a track at any byte offset without the
   server muxing or transcoding anything */
	public fun handleTrack(ctx: RoutingContext) {
		val extractor = ctx.data<StreamExtractor>()["extractor"]!!
		val itag = (ctx.queryParams()["itag"] ?: "").toIntOrNull()
		if (itag == null || itag <= 0) {
			ctx.response().setStatusCode(400).end("Missing itag parameter")
			return
		}

		val stream = extractor.getVideoStreams().plus(extractor.getVideoOnlyStreams())
			.find { it.getItag() == itag }
			?: extractor.getAudioStreams().find { it.getItag() == itag }
		if (stream == null) {
			ctx.response().setStatusCode(404).end("Stream not available")
			return
		}

		val url = stream.getContent()
		val clen = Regex("clen=(\\d+)").find(url)?.groups[1]?.value?.toLongOrNull()
		val rangeHeader = ctx.request().getHeader("Range")

		ctx.response().putHeader("Content-Type", stream.getFormat()?.getMimeType() ?: "application/octet-stream")
		ctx.response().putHeader("Accept-Ranges", "bytes")
		if (clen != null) ctx.response().putHeader("X-Stream-Length", clen.toString())
		ctx.response().setChunked(true)

		/* dedicated daemon thread: a stream holds its thread for the whole
           connection and would exhaust the pooled Vert.x workers */
		val worker = Thread {
			try {
				var request = HttpRequest.newBuilder(URI.create(url))
					.header("User-Agent", USER_AGENT)
					.timeout(Duration.ofSeconds(30))
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    request = request.header("Range", rangeHeader)
                }
                val upstream = HttpClient.newHttpClient()
                    .send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
                if (upstream.statusCode() == 206) ctx.response().setStatusCode(206)

                val input = upstream.body()
                val buffer = ByteArray(64 * 1024)
                try {
                    while (!ctx.response().closed()) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        /* backpressure: Vert.x buffers unboundedly otherwise, so a
                           client that stops reading would make the server hold the
                           whole track in heap */
                        while (ctx.response().writeQueueFull()) Thread.sleep(50)
                        ctx.response().write(Buffer.buffer(Arrays.copyOf(buffer, read)))
                    }
                } finally {
                    input.close()
                }
                if (!ctx.response().ended()) ctx.response().end()
            } catch (e: Exception) {
                println("TRACK FETCH FAILED itag $itag: $e")
                if (!ctx.response().ended()) ctx.response().setStatusCode(502).end("Track fetch failed")
            }
        }
        worker.isDaemon = true
        worker.start()
    }

	public fun handleStreamsJson(ctx: RoutingContext) {
		val extractor = ctx.data<StreamExtractor>()["extractor"]!!
		val debug = ctx.queryParams()["debug"] == "1"
		ctx.response().putHeader("Content-Type", "application/json")
		val infos = ArrayList<StreamInfo>()
		for (s in extractor.getVideoStreams().plus(extractor.getVideoOnlyStreams())) {
			infos.add(StreamInfo(s.getItag(), s.getCodec(), s.getFormat()?.getMimeType() ?: "", s.getBitrate(), s.getResolution(), if (debug) s.getContent() else ""))
		}
		for (s in extractor.getAudioStreams()) {
			infos.add(StreamInfo(s.getItag(), s.getCodec(), s.getFormat()?.getMimeType() ?: "", s.getBitrate(), null, if (debug) s.getContent() else ""))
		}
		ctx.response().putHeader("Content-Type", "application/json")
		var manifest = ""
		if (debug) {
			try {
				manifest = extractor.getVideoOnlyStreams().plus(extractor.getVideoStreams())
					.map { it.getManifestUrl() }
                    .filterNotNull()
                    .firstOrNull() ?: ""
			} catch (e: Exception) { /* this service version has no manifest */ }
		}
		ctx.response().end(Json.encodeToString(StreamsInfo(extractor.getId(), extractor.getLength(), infos, manifest)))
	}

	@Serializable
	public data class StreamInfo(val itag: Int, val codec: String?, val mime: String, val bitrate: Int, val resolution: String?, val url: String)
	@Serializable
	public data class StreamsInfo(val id: String, val duration: Long, val streams: List<StreamInfo>, val manifestUrl: String = "")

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

