// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.templates

import io.vertx.core.Vertx
import io.vertx.ext.web.templ.mvel.MVELTemplateEngine
import io.vertx.junit5.VertxExtension
import me.ganorton.youpipe.TabPanel
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(VertxExtension::class)
class TabsTemplateTest {

	private fun renderTemplate(vertx: Vertx, variables: Map<String, Any?>): String {
		val engine = MVELTemplateEngine.create(vertx, ".templ")
		return engine.render(variables.toMutableMap(), "templates/common/tabs").await().toString()
	}

	@Test
	fun rendersRadioLabelAndPanel_forEveryTabPanel(vertx: Vertx) {
		val html = renderTemplate(vertx, mapOf("tabPanels" to listOf(
			TabPanel("one", "ONE_HTML", true),
			TabPanel("two", "TWO_HTML", false))))

		assertTrue(html.contains("<input type=\"radio\" name=\"tab\" id=\"tab-one\" class=\"tab-radio\" checked=\"checked\" />"))
		assertTrue(html.contains("<input type=\"radio\" name=\"tab\" id=\"tab-two\" class=\"tab-radio\""))
		assertFalse(html.contains("id=\"tab-two\" class=\"tab-radio\" checked=\"checked\""))
		assertTrue(html.contains("<label for=\"tab-one\">one</label>"))
		assertTrue(html.contains("<label for=\"tab-two\">two</label>"))
		assertTrue(html.contains("<section id=\"panel-one\" class=\"panel\">ONE_HTML</section>"))
		assertTrue(html.contains("<section id=\"panel-two\" class=\"panel\">TWO_HTML</section>"))
	}

	@Test
	fun rendersTabSwitchCssRules_forEveryTabPanel(vertx: Vertx) {
		val html = renderTemplate(vertx, mapOf("tabPanels" to listOf(
			TabPanel("one", "ONE_HTML", true),
			TabPanel("two", "TWO_HTML", false))))

		assertTrue(html.contains("#tab-one:checked ~ .tabs label[for=\"tab-one\"]"))
		assertTrue(html.contains("#tab-two:checked ~ .tabs label[for=\"tab-two\"]"))
		assertTrue(html.contains("#tab-one:checked ~ #panel-one"))
		assertTrue(html.contains("#tab-two:checked ~ #panel-two"))
	}

	@Test
	fun rendersNoControls_whenNoTabPanels(vertx: Vertx) {
		val html = renderTemplate(vertx, mapOf("tabPanels" to listOf<TabPanel>()))

		assertFalse(html.contains("type=\"radio\""))
		assertFalse(html.contains("<label"))
		assertFalse(html.contains("<section"))
	}
}
