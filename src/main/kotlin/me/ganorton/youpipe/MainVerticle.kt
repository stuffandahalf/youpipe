// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe

import io.vertx.core.Future
import io.vertx.core.VerticleBase
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpServer
import io.vertx.ext.web.Router
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.ext.web.handler.SessionHandler
import io.vertx.ext.web.handler.StaticHandler
import io.vertx.ext.web.sstore.SessionStore
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.YoutubeService
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeStreamLinkHandlerFactory
import me.ganorton.youpipe.pages.ChannelPage
import me.ganorton.youpipe.pages.ErrorPage
import me.ganorton.youpipe.pages.PlaylistPage
import me.ganorton.youpipe.pages.SearchPage
import me.ganorton.youpipe.pages.SettingsPage
import me.ganorton.youpipe.pages.StreamPage
import me.ganorton.youpipe.pages.SubscriptionsPage
import me.ganorton.youpipe.utilities.LinkUtility
import me.ganorton.youpipe.utilities.TemplateLoaderFactory
import me.ganorton.youpipe.utilities.TemplateUtility
import me.ganorton.youpipe.utilities.DashManifest
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

class MainVerticle : VerticleBase() {
	override fun start() : Future<*> {
		val templateDir = "templates"
		val templateExt = ".templ"
		val staticDir = "static"

		val settingsFile = "settings.json"
		val subscriptionFile = "subscriptions.json"

		val server: HttpServer = vertx.createHttpServer()
		val router: Router = Router.router(vertx)

		val sessionStore = SessionStore.create(vertx)

		val bodyHandler = BodyHandler.create()
		val templateLoaderFactory = TemplateLoaderFactory(vertx, templateDir)
		val sessionHandler = SessionHandler.create(sessionStore)
		val staticHandler = StaticHandler.create(staticDir)

		NewPipe.init(DownloaderImpl())


		/* site entrypoint */
		router.route("/").handler { ctx ->
			ctx.data<String>().put("pageTemplate", "home")
			ctx.next()
		}

		/* playlists overview (playlists themselves are served by PlaylistPage) */
		router.route("/playlists").handler { ctx ->
			ctx.data<String>().put("pageTemplate", "playlists")
			ctx.next()
		}

		router.route()
		.handler(sessionHandler)
		.handler(bodyHandler)
		.handler { ctx ->
			/* setup routing options */
			ctx.data<RouteChangeOptions>().put("urlUpdateOptions", RouteChangeOptions(ctx.data<String>()["basePath"]))

			/* add template utilities */
			ctx.data<Boolean>().put("isFragment", ctx.request().getHeader("HX-Request") != null)
			ctx.data<String>().put("templateRoot", templateDir)
			ctx.data<TemplateUtility>().put("templateUtility", TemplateUtility)
			ctx.data<LinkUtility>().put("linkUtility", LinkUtility)

			if (ctx.data<String>()["baseUrl"] == null) {
				ctx.data<String>().put("baseUrl", LinkUtility.baseUrl(ctx.request()))
			}

			/* repopulate search bar if refreshed */
			val query = ctx.queryParams()["query"] ?: ""
			ctx.data<String>().put("query", query)
			ctx.next()
		}

		/* hybrid playback: a DASH manifest pairs the split video/audio tracks, and
         * the proxy relays range requests so Shaka never touches googlevideo.com
         * directly (which a browser cannot fetch cross-origin). */
		val ytService = YoutubeService(0)
		val proxyClient = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.build()

		router.get("/api/manifest").handler { ctx ->
			val id = ctx.queryParam("id").getOrNull(0) ?: ""
            if (id.isEmpty()) {
                ctx.response().setStatusCode(400).end("missing id")
                return@handler
            }

            try {
                val linkHandler = YoutubeStreamLinkHandlerFactory.getInstance().fromId(id)
                val extractor = ytService.getStreamExtractor(linkHandler)
                extractor.fetchPage()

                val videoOnly = extractor.getVideoOnlyStreams()
                val videos = DashManifest.bestPerResolution(if (videoOnly.isNotEmpty()) videoOnly else extractor.getVideoStreams())
                if (videos.isEmpty()) {
                    ctx.response().setStatusCode(404).end("no playable streams")
                    return@handler
                }

                val requestedItag = ctx.queryParam("v").getOrNull(0)?.toIntOrNull()
                val video = videos.find { it.getItag() == requestedItag } ?: videos[0]
                val audio = DashManifest.bestAudio(extractor.getAudioStreams(), video)

                ctx.response().putHeader("Content-Type", "application/dash+xml")
                ctx.response().end(DashManifest.build(extractor, video, audio))
            } catch (e: Exception) {
                System.err.println("manifest build failed: ${e}")
                ctx.response().setStatusCode(500).end(e.toString())
            }
        }

		router.get("/api/stream").handler { ctx ->
			val encoded = ctx.queryParam("u").getOrNull(0)
            if (encoded == null) {
                ctx.response().setStatusCode(400).end("missing url")
                return@handler
            }

            val url = String(Base64.getUrlDecoder().decode(encoded))
            val host = URI(url).host ?: ""
            if (!host.contains("googlevideo") && !host.contains("youtube")) {
                ctx.response().setStatusCode(403).end("proxy only allows youtube media hosts")
                return@handler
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

		/* handlers */
		val channelPage = ChannelPage("/channel").attachTo(router)
		val playlistPage = PlaylistPage("/playlist").attachTo(router)
		val searchPage = SearchPage("/search").attachTo(router)
		val settingsPage = SettingsPage("/settings").attachTo(router)
		val streamPage = StreamPage("/watch").attachTo(router)
		val subscriptionsPage = SubscriptionsPage("/subscriptions", subscriptionFile).attachTo(router)
		val errorPage = ErrorPage("/error").attachTo(router)

		val endpoints = router.getRoutes().map { r -> r.getPath() }

		/* template handler */
		router.route("/*")
			.handler { ctx ->
				/* set browser url to current request url unless handler set otherwise */
				val opts = ctx.data<RouteChangeOptions>()["urlUpdateOptions"]
				if (opts?.updateMethod != null) {
					val route = opts.route ?: LinkUtility.buildUrl(ctx.data<String>()["baseUrl"] ?: "", ctx.request().uri())
                    ctx.response().putHeader(opts.updateMethod, route)
                } else {
                    ctx.response().putHeader("HX-Push-Url", "false")
                }
                ctx.next()
            }
            .handler { ctx ->
                /* template handling */

                // hierarchy
                // - index.templ
                // - data.pageTemplate
                // - data.tabTemplates

                val templateLoader = templateLoaderFactory.create(ctx)
                ctx.data<TemplateLoaderFactory.TemplateLoader>().put("templateLoader", templateLoader)

                val isFragment = ctx.data<Boolean>()["isFragment"] ?: false
                val rootTemplate = "index"
                val pageTemplate = ctx.data<String>()["pageTemplate"]
                val tabTemplate = ctx.data<String>()["tabTemplate"]

                ctx.data<String>().put("pageTemplate", pageTemplate ?: tabTemplate ?: null)

                /* don't try to render static assets */
                val path = ctx.request().path()
                if (path != "/" && pageTemplate == null && tabTemplate == null) {
                    println("SKIP RENDER ($path)")
                    ctx.next()
                    return@handler
                }

                println("TEMPLATES ($isFragment) - $rootTemplate - $pageTemplate - $tabTemplate")

                //try {
                    /* tab fragments render the full container so the nav reflects the active tab */
                    val template = if (!isFragment) rootTemplate else (pageTemplate ?: "common/tabs")
                    val content = templateLoader.load(template!!)
                    ctx.end(content)
                /*} catch (err: Throwable) {
                    System.err.println(err.toString())
                    ctx.next()
                }*/
            }

		/* fallback to static content if all else failed */
		router.route("/*").handler(staticHandler)

		return server
			.requestHandler(router)
			.listen(8888)
			.onSuccess { http ->
				println("HTTP server started on port 8888")
            }
    }

}

public data class RouteChangeOptions(
	var route: String? = null,
	var updateMethod: String? = "HX-Push-Url")
