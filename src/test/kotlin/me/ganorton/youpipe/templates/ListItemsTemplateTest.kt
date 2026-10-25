// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.templates

import io.vertx.core.Vertx
import io.vertx.ext.web.templ.mvel.MVELTemplateEngine
import io.vertx.junit5.VertxExtension
import me.ganorton.youpipe.PaginationContext
import me.ganorton.youpipe.utilities.LinkUtility
import me.ganorton.youpipe.utilities.TemplateUtility
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response

@ExtendWith(VertxExtension::class)
class ListItemsTemplateTest {

	private companion object {
		val noOpDownloader = object : Downloader() {
			override fun execute(request: Request): Response = throw UnsupportedOperationException("no network access in tests")
		}
		init {
			NewPipe.init(noOpDownloader)
		}
	}

	private fun renderTemplate(vertx: Vertx, variables: Map<String, Any?>): String {
		val engine = MVELTemplateEngine.create(vertx, ".templ")
		return engine.render(variables.toMutableMap(), "templates/common/listItems").await().toString()
	}

	/* minimal context for rendering common/listItems with a pagination form */
	private fun listItemsContext(preloadTabs: Boolean, activeTab: String = "list"): Map<String, Any?> = linkedMapOf(
		"isFragment" to false,
		"pageNum" to 0,
		"query" to "",
		"templateUtility" to TemplateUtility,
		"linkUtility" to LinkUtility,
		"baseUrl" to "",
		"preloadTabs" to preloadTabs,
		"activeTab" to activeTab,
		"listItems" to listOf<InfoItem>(),
		"paginationPath" to "/test/list",
		"paginationContext" to PaginationContext("/test/list", TestPlaylistExtractor("Test Playlist", "https://www.youtube.com/channel/UCBrf3-zN4M5_If2R7obB-eA", "Test Channel", 1, "Test description") as ListExtractor<InfoItem>, null, 0, null))

	@Test
	fun disablesHxBoostAndAddsTabInput_whenPreloadTabs(vertx: Vertx) {
		val html = renderTemplate(vertx, listItemsContext(preloadTabs = true))

		assertTrue(html.contains("action=\"/test/list\""))
		assertTrue(html.contains("hx-boost=\"false\""))
		assertTrue(html.contains("<input type=\"hidden\" name=\"tab\" value=\"list\" />"))
		assertTrue(html.contains("Next Page"))
	}

	@Test
	fun keepsHxBoostAndOmitsTabInput_whenNotPreloadTabs(vertx: Vertx) {
		val html = renderTemplate(vertx, listItemsContext(preloadTabs = false))

		assertTrue(html.contains("action=\"/test/list\""))
		assertFalse(html.contains("hx-boost=\"false\""))
		assertFalse(html.contains("name=\"tab\""))
	}
}
