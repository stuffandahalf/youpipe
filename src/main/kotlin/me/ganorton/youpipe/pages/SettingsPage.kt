// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.pages

import io.vertx.ext.web.RoutingContext
import me.ganorton.youpipe.BasePage
import me.ganorton.youpipe.managers.SettingsManager
import me.ganorton.youpipe.managers.SubscriptionManager
import me.ganorton.youpipe.managers.SubscriptionRefreshManager
import me.ganorton.youpipe.utilities.RoutingUtil

public class SettingsPage(
	basePath: String,
	private val refreshManager: SubscriptionRefreshManager = SubscriptionRefreshManager()
) : BasePage(basePath) {
	public override val supportHandlers = mapOf("update" to ::handleUpdate)

	public override fun handle(ctx: RoutingContext) {
		println("SettingsHandler::handle")

		ctx.data<SettingsManager.ApplicationSettings>().put("settings", SettingsManager.data)
		ctx.data<List<Int>>().put("refreshIntervals", SettingsManager.refreshIntervalOptions)
		ctx.data<List<SubscriptionManager.ImportStrategy>>().put("importStrategies", SubscriptionManager.ImportStrategy.entries)
		ctx.data<List<SubscriptionManager.ExportSource>>().put("exportSources", SubscriptionManager.ExportSource.entries)
	}

	public fun handleUpdate(ctx: RoutingContext) {
		val req = ctx.request()
		val currentSettings = SettingsManager.data
		val requestedInterval = req.getFormAttribute("refreshInterval")
		val requestedFastFetching = req.getFormAttribute("fastFetching")
		val newInterval = requestedInterval?.toIntOrNull()
			?.takeIf { it in SettingsManager.refreshIntervalOptions }
			?: currentSettings.refreshInterval
		val newSettings = SettingsManager.ApplicationSettings(
			fastFetching = when {
				requestedFastFetching != null -> requestedFastFetching == "on"
				requestedInterval != null -> currentSettings.fastFetching
				else -> false
			},
			refreshInterval = newInterval)
		SettingsManager.updateData(SettingsManager.ImportStrategy.OVERWRITE, newSettings)

		if (newInterval != currentSettings.refreshInterval) {
			this.refreshManager.reschedule(ctx.vertx())
		}
		RoutingUtil.redirect(ctx, this.basePath)
	}
}

