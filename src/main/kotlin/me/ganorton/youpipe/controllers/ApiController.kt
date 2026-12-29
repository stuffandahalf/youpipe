// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.controllers

import io.vertx.core.buffer.Buffer
import io.vertx.ext.web.RoutingContext
import org.schabi.newpipe.extractor.services.youtube.YoutubeService
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeStreamLinkHandlerFactory
import me.ganorton.youpipe.BasePage
import me.ganorton.youpipe.utilities.DashManifest
import me.ganorton.youpipe.utilities.LinkUtility
import java.io.FileInputStream
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Arrays
import java.util.Base64
import java.util.concurrent.TimeUnit

/*
 * Machine endpoints for hybrid playback.
 *
 * /api/manifest?id=<videoId>&v=<itag>&a=<audioItag-or-track>  a DASH manifest pairing a
 *   video-only track with a matching audio-only track, which Shaka merges in the
 *   browser. The audio track defaults to the best match for the video container but
 *   can be pinned to a specific track (e.g. a dubbing language) with &a=.
 * /api/stream?u=<base64 googlevideo url>  relays range requests to googlevideo.com;
 *   a browser cannot fetch those segments cross-origin, so every BaseURL in the
 *   manifest points here instead. Responses are streamed through rather than
 *   buffered so a slow or large upstream answer cannot stall the player.
 * /api/mux?id=<videoId>&v=<itag>&a=<audioItag-or-track>  no-JS fallback: ffmpeg merges the
 *   video-only and audio-only tracks into a temporary media file, which is returned
 *   with a known content length as a plain <video src>.
 *
 * There is no page at /api itself: handle() just answers 404. The real work lives in
 * the supportHandlers, which BasePage mounts under the base path.
 */
public class ApiController(basePath: String) : BasePage(basePath) {
    private val ytService = YoutubeService(0)
    private val proxyClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    public override val supportHandlers: Map<String, (RoutingContext) -> Unit> = mapOf(
        "manifest" to ::handleManifest,
        "stream" to ::handleStream,
        "mux" to ::handleMux
    )

    /* /api has no template of its own, so anything hitting the root is a bad path. */
    public override fun handle(ctx: RoutingContext) {
        ctx.data<String>().put("pageTemplate", null)
        ctx.response().setStatusCode(404).end("no api endpoint at ${ctx.request().path()}")
    }

    private fun handleManifest(ctx: RoutingContext) {
        ctx.response().putHeader("Cache-Control", "no-store")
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

            val audioStreams = extractor.getAudioStreams()
            val requestedAudio = ctx.queryParam("a").getOrNull(0)
            val audio = requestedAudio?.let {
                DashManifest.bestAudioTrack(audioStreams, video, it)
            } ?: DashManifest.bestAudio(audioStreams, video)

            ctx.response().putHeader("Content-Type", "application/dash+xml")
            ctx.response().end(DashManifest.build(extractor, video, audio, LinkUtility.baseUrl(ctx.request())))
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

        ctx.response().putHeader("Cache-Control", "no-store")
        val builder = HttpRequest.newBuilder(URI(url))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", USER_AGENT)

        val range = ctx.request().getHeader("Range")
        if (range != null) builder.header("Range", range)

        /* Claim the response before handing it to the pump thread: BasePage only lets a
         * support handler fall through to the renderers when the response is neither
         * ended nor chunked, and an unclaimed stream gets 404'd by the static handler. */
        ctx.response().setChunked(true)

        /* Run the (blocking) upstream fetch on a daemon thread so the Vert.x event loop is
         * never held hostage by a slow googlevideo answer, and stream the body straight
         * through instead of buffering it: Shaka asks for segment ranges, and a large or
         * full-body response buffered with ofByteArray used to stall (and time out into a
         * 502) right at the segment the player needed next - the freeze that was
         * reproducible per video because it depends on that video's own stream. */
        val worker = Thread {
            try {
                val res = proxyClient.send(builder.GET().build(), HttpResponse.BodyHandlers.ofInputStream())
                if (res.statusCode() >= 400) {
                    System.err.println("proxy upstream error status=${res.statusCode()} range=$range host=${URI(url).host}")
                }
                ctx.response().setStatusCode(res.statusCode())
                ctx.response().putHeader("Access-Control-Allow-Origin", "*")
                res.headers().firstValue("Content-Type").ifPresent { ct -> ctx.response().putHeader("Content-Type", ct) }
                res.headers().firstValue("Content-Range").ifPresent { cr -> ctx.response().putHeader("Content-Range", cr) }
                res.headers().firstValue("Accept-Ranges").ifPresent { ar -> ctx.response().putHeader("Accept-Ranges", ar) }
                pump(res.body(), ctx)
            } catch (e: Exception) {
                System.err.println("proxy fetch failed: ${e}")
                if (!ctx.response().ended()) ctx.response().setStatusCode(502).end(e.toString())
            }
        }
        worker.isDaemon = true
        worker.start()
    }

    private fun handleMux(ctx: RoutingContext) {
        ctx.response().putHeader("Cache-Control", "no-store")
        val id = ctx.queryParam("id").getOrNull(0) ?: ""
        val videoItag = ctx.queryParam("v").getOrNull(0)?.toIntOrNull()
        if (id.isEmpty() || videoItag == null) {
            ctx.response().setStatusCode(400).end("missing id or v")
            return
        }

        val linkHandler = YoutubeStreamLinkHandlerFactory.getInstance().fromId(id)
        val extractor = ytService.getStreamExtractor(linkHandler)
        extractor.fetchPage()

        val videos = extractor.getVideoOnlyStreams().plus(extractor.getVideoStreams())
        val requestedVideo = videos.find { it.getItag() == videoItag } ?: videos.firstOrNull()
        if (requestedVideo == null) {
            ctx.response().setStatusCode(404).end("no matching video stream")
            return
        }
        val video = DashManifest.nativeMuxVideo(
            requestedVideo, extractor.getVideoOnlyStreams(), extractor.getVideoStreams())

        val audioStreams = extractor.getAudioStreams()
        val requestedAudio = ctx.queryParam("a").getOrNull(0)
        val audio = requestedAudio?.let {
            DashManifest.bestAudioTrack(audioStreams, video, it)
        } ?: DashManifest.bestAudio(audioStreams, video)

        val container = DashManifest.containerFor(video, audio)
        val cmd = mutableListOf("ffmpeg")
        cmd.add("-user_agent"); cmd.add(USER_AGENT)
        cmd.add("-i"); cmd.add(video.getContent())
        if (audio != null) {
            cmd.add("-user_agent"); cmd.add(USER_AGENT)
            cmd.add("-i"); cmd.add(audio.getContent())
        }
        cmd.add("-map"); cmd.add("0:v:0")
        if (audio != null) { cmd.add("-map"); cmd.add("1:a:0") }
        cmd.add("-c"); cmd.add("copy")
        cmd.add("-f"); cmd.add(container)
        if (container == "mp4") {
            cmd.add("-movflags"); cmd.add("frag_keyframe+empty_moov")
        }
        cmd.add("-y")

        ctx.data<Boolean>().put("asyncResponse", true)

        val worker = Thread {
            var process: Process? = null
            var output: Path? = null
            try {
                val muxOutput = Files.createTempFile("youpipe-mux-", ".$container")
                output = muxOutput
                cmd.add(muxOutput.toString())
                val runningProcess = ProcessBuilder(cmd)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start()
                process = runningProcess
                while (runningProcess.isAlive) {
                    if (ctx.response().closed()) {
                        System.err.println("mux client disconnected during ffmpeg")
                        runningProcess.destroy()
                        return@Thread
                    }
                    runningProcess.waitFor(100, TimeUnit.MILLISECONDS)
                }
                if (ctx.response().closed()) return@Thread
                val exitCode = runningProcess.waitFor()
                if (exitCode != 0) {
                    System.err.println("ffmpeg mux exited with status $exitCode")
                    if (!ctx.response().closed() && !ctx.response().ended()) {
                        ctx.response().setStatusCode(502).end("ffmpeg mux failed")
                    }
                    return@Thread
                }
                val length = Files.size(muxOutput)
                if (length <= 0) {
                    System.err.println("ffmpeg mux produced an empty file")
                    if (!ctx.response().closed() && !ctx.response().ended()) {
                        ctx.response().setStatusCode(502).end("empty mux response")
                    }
                    return@Thread
                }
                ctx.response().putHeader("Content-Type", if (container == "webm") "video/webm" else "video/mp4")
                ctx.response().putHeader("Content-Length", length.toString())
                FileInputStream(muxOutput.toFile()).use { input -> pump(input, ctx) }
            } catch (e: Exception) {
                if (!ctx.response().closed()) {
                    System.err.println("mux failed: $e")
                    if (!ctx.response().ended()) ctx.response().setStatusCode(502).end("ffmpeg mux failed")
                }
            } finally {
                process?.destroy()
                output?.toFile()?.delete()
            }
        }
        worker.isDaemon = true
        worker.start()
    }

    /* Copy a source stream into the HTTP response with backpressure so a slow client
     * never makes the server buffer the whole media file in heap. Ends the response
     * when the source is exhausted or the client disconnects. */
    private fun pump(input: InputStream, ctx: RoutingContext) {
        val buffer = ByteArray(64 * 1024)
        try {
            while (!ctx.response().closed()) {
                val read = input.read(buffer)
                if (read <= 0) break
                /* backpressure, but bail out if the client disconnects mid-wait */
                while (ctx.response().writeQueueFull() && !ctx.response().closed()) Thread.sleep(50)
                if (ctx.response().closed()) break
                ctx.response().write(Buffer.buffer(Arrays.copyOf(buffer, read)))
            }
        } catch (e: Exception) {
            if (!ctx.response().closed()) {
                System.err.println("pump failed: $e")
            }
        } finally {
            input.close()
        }
        if (!ctx.response().closed() && !ctx.response().ended()) {
            ctx.response().end()
        }
    }
}
