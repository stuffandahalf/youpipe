// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.pages

import io.vertx.core.Vertx
import io.vertx.ext.web.Router
import io.vertx.junit5.VertxExtension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(VertxExtension::class)
class SubscriptionsPageTest {

	@Test
	fun isTabbedPageWithListAndFeed() {
		val page = SubscriptionsPage("/subscriptions", "subscriptions.json")

		assertEquals("list", page.defaultTab)
		assertTrue(page.preloadTabs)
		assertEquals(listOf("list", "feed"), page.tabs.map { it.tabName })
	}

	@Test
	fun supportHandlers_handleImportAndFeedRefresh() {
		val page = SubscriptionsPage("/subscriptions", "subscriptions.json")

		assertEquals(setOf("import", "refresh"), page.supportHandlers.keys)
	}

	@Test
	fun attachTo_registersMainAndSupportRoutes(vertx: Vertx) {
		val router = Router.router(vertx)

		SubscriptionsPage("/subscriptions", "subscriptions.json").attachTo(router)

		assertEquals(listOf("/subscriptions", "/subscriptions/import", "/subscriptions/refresh"), router.getRoutes().map { it.getPath() })
	}
}
