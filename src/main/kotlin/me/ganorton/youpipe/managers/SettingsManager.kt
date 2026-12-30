// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.managers

import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.ganorton.youpipe.DataManager
import me.ganorton.youpipe.utilities.FileUtility

private val settingsJson = Json {
	encodeDefaults = true
}

public object SettingsManager : DataManager<SettingsManager.ApplicationSettings, SettingsManager.ImportStrategy>("config/preferences.json", ApplicationSettings(true)) {
	public const val DEFAULT_REFRESH_INTERVAL_MINUTES: Int = 15
	public val refreshIntervalOptions: List<Int> = listOf(5, 15, 30, 60, 120, 240)

	public override fun read(stream: InputStream): ApplicationSettings {
		val contents = FileUtility.readStream(stream)
		return settingsJson.decodeFromString<ApplicationSettings>(contents)
	}

	public override fun write(stream: OutputStream, data: ApplicationSettings) =
		stream.write(settingsJson.encodeToString(data).toByteArray())

	public override fun updateData(strategy: ImportStrategy, newData: ApplicationSettings) {
		this.data = newData
		this.store()
	}

	public enum class ImportStrategy {
		OVERWRITE
	}

	@Serializable
	public data class ApplicationSettings(
		val fastFetching: Boolean,
		val refreshInterval: Int = SettingsManager.DEFAULT_REFRESH_INTERVAL_MINUTES
	)
}

