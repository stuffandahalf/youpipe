// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.controllers

import io.vertx.core.buffer.Buffer
import io.vertx.ext.web.RoutingContext
import org.schabi.newpipe.extractor.services.youtube.YoutubeService
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeStreamLinkHandlerFactory
import me.ganorton.youpipe.BasePage
import me.ganorton.youpipe.utilities.DashManifest
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

/*
 * Machine endpoints for hybrid playback.
 *
 * /api/manifest?id=<videoId>&v=<itag>  a DASH manifest pairing a video-only track
 *   with the best matching audio-only track, which Shaka merges in the browser.
 * /api/stream?u=<base64 googlevideo url>  relays range requests to googlevideo.com;
 *   a browser cannot fetch those segments cross-origin, so every BaseURL in the
 *   manifest points here instead.
 *
 * There is no page at /api itself: handle() just answers 404. The real work lives in
 * the supportHandlers, which BasePage mounts under the base path.
 */
public class ApiController(basePath: String) : BasePage(basePath) {
    private val ytService = YoutubeService(0)
    private val proxyClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    public override val supportHandlers: Map<String, (RoutingContext) -> Unit> = mapOf(
        "manifest" to ::handleManifest,
        "stream" to ::handleStream
    )

    /* /api has no template of its own, so anything hitting the root is a bad path. */
    public override fun handle(ctx: RoutingContext) {
        ctx.data<String>().put("pageTemplate", null)
        ctx.response().setStatusCode(404).end("no api endpoint at ${ctx.request().path()}")
    }

    private fun handleManifest(ctx: RoutingContext) {
        val id = ctx.queryParam("id").getOrNull(0) ?: ""
        if (id.isEmpty()) {
            ctx.response().setStatusCode(400).end("missing id")
            return
        }

        try {
            val linkHandler = YoutubeStreamLinkHandlerFactory.getInstance().fromId(id)
            val extractor = ytService.getStreamExtractor(linkHandler)
            extractor.fetchPage()

            val videoOnly = extractor.getVideoOnlyStreams()
            val videos = DashManifest.bestPerResolution(
                if (videoOnly.isNotEmpty()) videoOnly else extractor.getVideoStreams()
            )
            if (videos.isEmpty()) {
                ctx.response().setStatusCode(404).end("no playable streams")
                return
            }

            val requestedItag = ctx.queryParam("v").getOrNull(0)?.toIntOrNull()
            val video = videos.find { it.getItag() == requestedItag } ?: videos[0]
            val audio = DashManifest.bestAudio(extractor.getAudioStreams(), video)

            ctx.response().putHeader("Content-Type", "application/dash+xml")
            ctx.response().end(DashManifest.build(extractor, video, audio, origin(ctx)))
        } catch (e: Exception) {
            System.err.println("manifest build failed: ${e}")
            ctx.response().setStatusCode(500).end(e.toString())
        }
    }

    private fun handleStream(ctx: RoutingContext) {
        val encoded = ctx.queryParam("u").getOrNull(0)
        if (encoded == null) {
            ctx.response().setStatusCode(400).end("missing url")
            return
        }

        val url = String(Base64.getUrlDecoder().decode(encoded))
        val host = URI(url).host ?: ""
        if (!host.contains("googlevideo") && !host.contains("youtube")) {
            ctx.response().setStatusCode(403).end("proxy only allows youtube media hosts")
            return
        }

        try {
            val builder = HttpRequest.newBuilder(URI(url))
                .timeout(Duration.ofSeconds(20))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")

            val range = ctx.request().getHeader("Range")
            if (range != null) builder.header("Range", range)

            val res = proxyClient.send(builder.GET().build(), HttpResponse.BodyHandlers.ofByteArray())

            ctx.response().setStatusCode(res.statusCode())
            ctx.response().putHeader("Access-Control-Allow-Origin", "*")
            res.headers().firstValue("Content-Type").ifPresent { ct -> ctx.response().putHeader("Content-Type", ct) }
            res.headers().firstValue("Content-Range").ifPresent { cr -> ctx.response().putHeader("Content-Range", cr) }
            ctx.response().end(Buffer.buffer(res.body()))
        } catch (e: Exception) {
            System.err.println("proxy fetch failed: ${e}")
            ctx.response().setStatusCode(502).end(e.toString())
        }
    }

    /* Segment URLs are absolute so Shaka never has to resolve them against a base. */
    private fun origin(ctx: RoutingContext): String {
        val request = ctx.request()
        val authority = request.authority()?.toString() ?: ""
        val prefix = ctx.data<String>()["baseUrl"] ?: ""
        return if (authority.isEmpty()) prefix else "${request.scheme()}://$authority$prefix"
    }
}
