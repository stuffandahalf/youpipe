// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.templates

import io.vertx.core.Vertx
import io.vertx.ext.web.templ.mvel.MVELTemplateEngine
import io.vertx.junit5.VertxExtension
import me.ganorton.youpipe.managers.SettingsManager
import me.ganorton.youpipe.managers.SubscriptionManager
import me.ganorton.youpipe.utilities.LinkUtility
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(VertxExtension::class)
class SettingsTemplateTest {

	private fun renderTemplate(vertx: Vertx, settings: SettingsManager.ApplicationSettings): String {
		val engine = MVELTemplateEngine.create(vertx, ".templ")
		val context = mapOf<String, Any?>(
			"settings" to settings,
			"refreshIntervals" to SettingsManager.refreshIntervalOptions,
			"importStrategies" to emptyList<SubscriptionManager.ImportStrategy>(),
			"exportSources" to emptyList<SubscriptionManager.ExportSource>(),
			"linkUtility" to LinkUtility,
			"baseUrl" to "")
		return engine.render(context, "templates/settings").await().toString()
	}

	@Test
	fun rendersEveryRefreshIntervalOption(vertx: Vertx) {
		val html = renderTemplate(vertx, SettingsManager.ApplicationSettings(true, 30))

		assertTrue(html.contains("Subscription Refresh"))
		for (interval in SettingsManager.refreshIntervalOptions) {
			assertTrue(html.contains("$interval minutes"))
		}
		assertTrue(Regex("value=\"30\"\\s+selected=\"selected\"").containsMatchIn(html), html)
	}
}
