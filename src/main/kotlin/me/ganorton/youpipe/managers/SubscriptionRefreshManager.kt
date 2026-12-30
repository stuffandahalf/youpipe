// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.managers

import io.vertx.core.Vertx

public class SubscriptionRefreshManager(
	private val refresh: (Vertx) -> Unit = { vertx -> SubscriptionManager.startRefresh(vertx) },
	private val intervalMillis: () -> Long = { SettingsManager.data.refreshInterval * 60_000L }
) {
	private var timerId: Long? = null
	private var vertx: Vertx? = null

	@Synchronized
	public fun start(vertx: Vertx) {
		this.cancelTimer()
		this.vertx = vertx
		this.refresh(vertx)
		this.schedule(vertx)
	}

	@Synchronized
	public fun reschedule(vertx: Vertx) {
		if (this.vertx == null) {
			return
		}
		this.cancelTimer()
		this.vertx = vertx
		this.schedule(vertx)
	}

	@Synchronized
	public fun stop() {
		this.cancelTimer()
		this.vertx = null
	}

	private fun cancelTimer() {
		val timer = this.timerId
		if (timer != null) {
			this.vertx?.cancelTimer(timer)
			this.timerId = null
		}
	}

	private fun schedule(vertx: Vertx) {
		val delay = this.intervalMillis()
		require(delay > 0) { "Subscription refresh interval must be positive" }
		this.timerId = vertx.setPeriodic(delay) {
			this.refresh(vertx)
		}
	}
}
