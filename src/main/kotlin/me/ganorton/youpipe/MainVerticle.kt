// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe

import io.vertx.core.Future
import io.vertx.core.VerticleBase
import io.vertx.core.http.HttpServer
import io.vertx.ext.web.Router
import io.vertx.ext.web.handler.BodyHandler
import io.vertx.ext.web.handler.SessionHandler
import io.vertx.ext.web.handler.StaticHandler
import io.vertx.ext.web.sstore.SessionStore
import org.schabi.newpipe.extractor.NewPipe
import me.ganorton.youpipe.controllers.ApiController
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

		/* handlers */
		val apiController = ApiController("/api").attachTo(router)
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
				/* a handler that already answered (e.g. ApiController's 404 for /api) needs
				 * no decoration and must not fall through to the renderers */
				if (ctx.response().ended()) return@handler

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
