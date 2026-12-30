// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.managers

import io.vertx.core.Vertx
import io.vertx.junit5.VertxExtension
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

@ExtendWith(VertxExtension::class)
class SubscriptionRefreshManagerTest {

	@Test
	fun startRefreshesImmediatelyAndPeriodically(vertx: Vertx) {
		val refreshCount = AtomicInteger(0)
		val threeRefreshes = CountDownLatch(1)
		val manager = SubscriptionRefreshManager(
			refresh = { _ ->
				if (refreshCount.incrementAndGet() >= 3) {
					threeRefreshes.countDown()
				}
				Unit
			},
			intervalMillis = { 20L })

		try {
			manager.start(vertx)
			assertEquals(1, refreshCount.get())
			assertTrue(threeRefreshes.await(5, TimeUnit.SECONDS))
		} finally {
			manager.stop()
		}
	}

	@Test
	fun rescheduleUsesUpdatedInterval(vertx: Vertx) {
		var intervalMillis = 60_000L
		val refreshCount = AtomicInteger(0)
		val secondRefresh = CountDownLatch(1)
		val manager = SubscriptionRefreshManager(
			refresh = { _ ->
				if (refreshCount.incrementAndGet() >= 2) {
					secondRefresh.countDown()
				}
				Unit
			},
			intervalMillis = { intervalMillis })

		try {
			manager.start(vertx)
			assertEquals(1, refreshCount.get())
			intervalMillis = 20L
			manager.reschedule(vertx)
			assertTrue(secondRefresh.await(5, TimeUnit.SECONDS))
		} finally {
			manager.stop()
		}
	}
}
