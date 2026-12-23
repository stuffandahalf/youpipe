// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.templates

import io.vertx.core.Vertx
import io.vertx.ext.web.templ.mvel.MVELTemplateEngine
import io.vertx.junit5.VertxExtension
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(VertxExtension::class)
class ChannelSubscribeButtonTemplateTest {

	private fun renderTemplate(vertx: Vertx, isSubscribed: Boolean): String {
		val engine = MVELTemplateEngine.create(vertx, ".templ")
		val context = mapOf<String, Any?>(
			"isSubscribed" to isSubscribed,
			"basePath" to "/channel/test",
			"baseUrl" to "")
		return engine.render(context, "templates/channel/subscribe-btn").await().toString()
	}

	@Test
	fun subscribeFormPreservesScrollPosition(vertx: Vertx) {
		val html = renderTemplate(vertx, false)

		assertTrue(html.contains("action=\"/channel/test/subscribe\""))
		assertTrue(html.contains("hx-target=\"this\""))
		assertTrue(html.contains("hx-swap=\"outerHTML show:none\""))
	}

	@Test
	fun unsubscribeFormPreservesScrollPosition(vertx: Vertx) {
		val html = renderTemplate(vertx, true)

		assertTrue(html.contains("action=\"/channel/test/unsubscribe\""))
		assertTrue(html.contains("hx-target=\"this\""))
		assertTrue(html.contains("hx-swap=\"outerHTML show:none\""))
	}
}
