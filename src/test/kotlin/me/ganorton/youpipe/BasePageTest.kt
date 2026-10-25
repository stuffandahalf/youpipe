// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe

import io.vertx.core.DeploymentOptions
import io.vertx.core.Future
import io.vertx.core.ThreadingModel
import io.vertx.core.Vertx
import io.vertx.core.VerticleBase
import io.vertx.core.http.HttpServer
import io.vertx.core.http.RequestOptions
import io.vertx.ext.web.Router
import io.vertx.ext.web.RoutingContext
import io.vertx.junit5.VertxExtension
import java.io.File
import me.ganorton.youpipe.utilities.TemplateLoaderFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(VertxExtension::class)
class BasePageTest {

	companion object {
		/* tab templates rendered by preloadTabs pages; written into the isolated test working dir */
		@JvmStatic
		@BeforeAll
		fun writeTabTemplateFixtures() {
			val dir = File("templates/temptest")
			dir.mkdirs()
			File(dir, "one.templ").writeText("ONE:<@{activeTab}>")
			File(dir, "two.templ").writeText("TWO:<@{activeTab}>")
		}
	}

	@Test
	fun templatePrefix_stripsLeadingSlash() {
		assertEquals("test", TestPage("/test").exposedTemplatePrefix)
	}

	@Test
	fun templatePrefix_prefersTemplateBase() {
		assertEquals("custom/base", TestPage("/test", "/custom/base").exposedTemplatePrefix)
	}

	@Test
	fun attachTo_preloadTabs_registersMainAndSupportRoutes(vertx: Vertx) {
		val router = Router.router(vertx)

		TestPage("/test", preload = true).attachTo(router)

		assertEquals(listOf("/test", "/test/support", "/test/redirect"), router.getRoutes().map { it.getPath() })
	}

	@Test
	fun attachTo_tabbedPage_registersTabRoutes(vertx: Vertx) {
		val router = Router.router(vertx)

		TestPage("/test").attachTo(router)

		assertEquals(listOf("/test", "/test/:tab", "/test/one", "/test/two", "/test/support", "/test/redirect"), router.getRoutes().map { it.getPath() })
	}

	@Test
	fun attachTo_singlePage_registersMainAndSupportRoutes(vertx: Vertx) {
		val router = Router.router(vertx)

		SingleTestPage("/single").attachTo(router)

		assertEquals(listOf("/single", "/single/support"), router.getRoutes().map { it.getPath() })
	}

	@Test
	fun get_preloadTabs_rendersAllTabPanelsWithDefaultTabActive(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test", "/temptest", preload = true))

		val (status, body) = get(vertx, server, "/test")

		assertEquals(200, status)
		assertTrue(body.contains("TabPanel(name=one, html=ONE:<one>, active=true)"), body)
		assertTrue(body.contains("TabPanel(name=two, html=TWO:<two>, active=false)"), body)
		assertTrue(body.contains("pageTemplate=temptest"), body)
		assertTrue(body.contains("preloadTabs=true"), body)
		assertTrue(body.contains("basePath=/test"), body)
		assertTrue(body.contains("handleRan=true"), body)
	}

	@Test
	fun get_preloadTabs_marksRequestedTabActive(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test", "/temptest", preload = true))

		val (status, body) = get(vertx, server, "/test?tab=two")

		assertEquals(200, status)
		assertTrue(body.contains("TabPanel(name=one, html=ONE:<one>, active=false)"), body)
		assertTrue(body.contains("TabPanel(name=two, html=TWO:<two>, active=true)"), body)
	}

	@Test
	fun get_preloadTabs_restoresDataAfterRenderingTabs(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test", "/temptest", preload = true))

		val (status, body) = get(vertx, server, "/test")

		assertEquals(200, status)
		/* data written by tab handlers must not leak into the final render */
		assertTrue(body.contains("leak=null"), body)
		assertTrue(body.contains("activeTab=null"), body)
		assertTrue(body.contains("oneRan=null"), body)
		assertTrue(body.contains("twoRan=null"), body)
	}

	@Test
	fun get_tabbedPage_reroutesToDefaultTab(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test"))

		val (status, body) = get(vertx, server, "/test")

		assertEquals(200, status)
		assertTrue(body.contains("activeTab=one"), body)
		assertTrue(body.contains("tabTemplate=test/one"), body)
		assertTrue(body.contains("oneRan=true"), body)
		assertTrue(body.contains("twoRan=null"), body)
		assertTrue(body.contains("tabPanels=null"), body)
	}

	@Test
	fun get_tabbedPage_nonFragmentRequest_runsMainHandlerBeforeTab(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test"))

		val (status, body) = get(vertx, server, "/test/one")

		assertEquals(200, status)
		assertTrue(body.contains("handleRan=true"), body)
		assertTrue(body.contains("pageTemplate=test"), body)
		assertTrue(body.contains("tabTemplate=test/one"), body)
		assertTrue(body.contains("oneRan=true"), body)
	}

	@Test
	fun get_tabbedPage_fragmentRequest_skipsMainHandler(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test"))

		val (status, body) = get(vertx, server, "/test/one", hxRequest = true)

		assertEquals(200, status)
		assertTrue(body.contains("tabTemplate=test/one"), body)
		assertTrue(body.contains("activeTab=one"), body)
		assertTrue(body.contains("pageTemplate=null"), body)
		assertTrue(body.contains("handleRan=null"), body)
	}

	@Test
	fun get_supportHandler_runsWithUrlPushDisabled(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test"))

		val (status, body) = get(vertx, server, "/test/support")

		assertEquals(200, status)
		assertTrue(body.contains("supportRan=true"), body)
		assertTrue(body.contains("urlUpdateOptions=RouteChangeOptions(route=null, updateMethod=null)"), body)
	}

	@Test
	fun get_supportHandler_redirect_prefixesBaseUrl(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test"), baseUrl = "/proxy")

		val opts = RequestOptions().setHost("localhost").setPort(server.actualPort()).setURI("/test/redirect")
		val res = vertx.createHttpClient().request(opts).await().send().await()

		assertEquals(302, res.statusCode())
		assertEquals("/proxy/somewhere", res.headers().get("Location"))
	}

	@Test
	fun get_supportHandler_redirect_withoutBaseUrl_keepsPath(vertx: Vertx) {
		val server = startServer(vertx, TestPage("/test"))

		val opts = RequestOptions().setHost("localhost").setPort(server.actualPort()).setURI("/test/redirect")
		val res = vertx.createHttpClient().request(opts).await().send().await()

		assertEquals(302, res.statusCode())
		assertEquals("/somewhere", res.headers().get("Location"))
	}

	private fun startServer(vertx: Vertx, page: BasePage, baseUrl: String = ""): HttpServer {
		/* deploy like the production app (-vt) so handlers may await template renders */
		val holder = arrayOfNulls<HttpServer>(1)
		val options = DeploymentOptions().setThreadingModel(ThreadingModel.VIRTUAL_THREAD)
		vertx.deployVerticle(TestServerVerticle(page, baseUrl, holder), options).await()
		return holder[0]!!
	}

	private fun get(vertx: Vertx, server: HttpServer, uri: String, hxRequest: Boolean = false): Pair<Int, String> {
		val opts = RequestOptions().setHost("localhost").setPort(server.actualPort()).setURI(uri)
		if (hxRequest) {
			opts.putHeader("HX-Request", "true")
		}

		val res = vertx.createHttpClient().request(opts).await().send().await()
		return res.statusCode() to res.body().await().toString()
	}
}

/* serialize the routing context keys the tests assert on */
private fun serializeData(ctx: RoutingContext): String {
	val data = ctx.data<Any?>()
	val keys = listOf(
		"pageTemplate", "tabTemplate", "activeTab", "basePath", "preloadTabs",
		"handleRan", "oneRan", "twoRan", "supportRan", "leak", "tabPanels", "urlUpdateOptions")
	return keys.joinToString("&") { key -> "$key=${data[key]}" }
}

public class TestServerVerticle(private val page: BasePage, private val baseUrl: String, private val holder: Array<HttpServer?>) : VerticleBase() {
	override fun start(): Future<*> {
		val router = Router.router(vertx)
		val templateLoaderFactory = TemplateLoaderFactory(vertx, "templates")

		router.route().handler { ctx ->
			ctx.data<TemplateLoaderFactory.TemplateLoader>().put("templateLoader", templateLoaderFactory.create(ctx))
			ctx.data<String>().put("baseUrl", baseUrl)
			ctx.next()
		}
		page.attachTo(router)
		router.route().handler { ctx ->
			ctx.response().end(serializeData(ctx))
		}

		return vertx.createHttpServer().requestHandler(router).listen(0).onSuccess { s -> holder[0] = s }
	}
}

public class TestPage(basePath: String, templateBase: String? = null, preload: Boolean = false) : BasePage(basePath, templateBase) {
	public override val preloadTabs: Boolean = preload
	public override val defaultTab: String = "one"
	public override val tabs: Array<TabHandler> = arrayOf(
		TabHandler("one", { ctx: RoutingContext ->
			ctx.data<String>().put("oneRan", "true")
			ctx.data<String>().put("leak", "from-one")
		}),
		TabHandler("two", { ctx: RoutingContext -> ctx.data<String>().put("twoRan", "true") }))
	public override val supportHandlers: Map<String, (RoutingContext) -> Unit> = mapOf(
		"support" to { ctx: RoutingContext -> ctx.data<String>().put("supportRan", "true") },
		"redirect" to { ctx: RoutingContext -> this.redirect(ctx, "/somewhere") })

	public val exposedTemplatePrefix: String get() = this.templatePrefix

	public override fun handle(ctx: RoutingContext) {
		ctx.data<String>().put("handleRan", "true")
	}
}

public class SingleTestPage(basePath: String) : BasePage(basePath) {
	public override val supportHandlers: Map<String, (RoutingContext) -> Unit> = mapOf(
		"support" to { ctx: RoutingContext -> ctx.data<String>().put("supportRan", "true") })

	public override fun handle(ctx: RoutingContext) { }
}
