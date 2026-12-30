// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.managers

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SettingsManagerTest {

	@Test
	fun read_defaultsRefreshIntervalForExistingPreferences() {
		val contents = "{\"fastFetching\":false}"

		val settings = SettingsManager.read(ByteArrayInputStream(contents.toByteArray()))

		assertEquals(SettingsManager.ApplicationSettings(false), settings)
		assertEquals(SettingsManager.DEFAULT_REFRESH_INTERVAL_MINUTES, settings.refreshInterval)
	}

	@Test
	fun write_persistsRefreshInterval() {
		val output = ByteArrayOutputStream()

		SettingsManager.write(output, SettingsManager.ApplicationSettings(true, 240))

		val contents = String(output.toByteArray(), Charsets.UTF_8)
		assertTrue(contents.contains("\"refreshInterval\":240"))
		val settings = SettingsManager.read(ByteArrayInputStream(output.toByteArray()))
		assertEquals(240, settings.refreshInterval)
	}

	@Test
	fun write_includesDefaultRefreshInterval() {
		val output = ByteArrayOutputStream()

		SettingsManager.write(output, SettingsManager.ApplicationSettings(true))

		val contents = String(output.toByteArray(), Charsets.UTF_8)
		assertTrue(contents.contains("\"refreshInterval\":${SettingsManager.DEFAULT_REFRESH_INTERVAL_MINUTES}"))
	}

	@Test
	fun refreshIntervalOptions_containAllSupportedIntervals() {
		assertEquals(listOf(5, 15, 30, 60, 120, 240), SettingsManager.refreshIntervalOptions)
	}
}
