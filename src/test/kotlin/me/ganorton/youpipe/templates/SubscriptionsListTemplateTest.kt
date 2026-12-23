// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.templates

import io.vertx.core.Vertx
import io.vertx.ext.web.templ.mvel.MVELTemplateEngine
import io.vertx.junit5.VertxExtension
import me.ganorton.youpipe.utilities.LinkUtility
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.schabi.newpipe.local.subscription.workers.SubscriptionItem

@ExtendWith(VertxExtension::class)
class SubscriptionsListTemplateTest {

	private val subscription = SubscriptionItem(
		0,
		"https://www.youtube.com/channel/UCBrf3-zN4M5_If2R7obB-eA",
		"Test Channel")

	private fun renderTemplate(vertx: Vertx, subscriptions: List<SubscriptionItem>, baseUrl: String = ""): String {
		val engine = MVELTemplateEngine.create(vertx, ".templ")
		val context = mapOf<String, Any?>(
			"subscriptions" to subscriptions,
			"linkUtility" to LinkUtility,
			"baseUrl" to baseUrl)
		return engine.render(context, "templates/subscriptions/list").await().toString()
	}

	@Test
	fun rendersSubscriptionChannelLinks(vertx: Vertx) {
		val html = renderTemplate(vertx, listOf(subscription))

		assertTrue(html.contains("<a class=\"card\" href=\"/channel/UCBrf3-zN4M5_If2R7obB-eA\">Test Channel</a>"))
	}

	@Test
	fun prefixesSubscriptionChannelLinks(vertx: Vertx) {
		val html = renderTemplate(vertx, listOf(subscription), "/youpipe")

		assertTrue(html.contains("href=\"/youpipe/channel/UCBrf3-zN4M5_If2R7obB-eA\""))
	}

	@Test
	fun rendersEmptyState(vertx: Vertx) {
		val html = renderTemplate(vertx, emptyList())

		assertTrue(html.contains("No subscriptions yet."))
	}
}
