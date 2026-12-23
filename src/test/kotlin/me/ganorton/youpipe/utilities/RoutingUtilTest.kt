// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.utilities

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutingUtilTest {

	@Test
	fun retargetsFullPageFragments() {
		assertTrue(RoutingUtil.shouldRetargetPageFragment(
			true,
			"watch",
			RouteChangeOptions(route = null, updateMethod = "HX-Push-Url")))
	}

	@Test
	fun keepsTabFragmentsOnTheirContainer() {
		assertFalse(RoutingUtil.shouldRetargetPageFragment(
			true,
			null,
			RouteChangeOptions(route = null, updateMethod = "HX-Push-Url")))
	}

	@Test
	fun keepsComponentFragmentsOnTheirOwnTargets() {
		assertFalse(RoutingUtil.shouldRetargetPageFragment(
			true,
			"subscriptions/status",
			RouteChangeOptions(route = null, updateMethod = null)))
		assertFalse(RoutingUtil.shouldRetargetPageFragment(
			true,
			"channel/subscribe-btn",
			RouteChangeOptions(route = null, updateMethod = null)))
	}

	@Test
	fun doesNotRetargetFullDocuments() {
		assertFalse(RoutingUtil.shouldRetargetPageFragment(
			false,
			"watch",
			RouteChangeOptions(route = null, updateMethod = "HX-Push-Url")))
	}

	@Test
	fun requiresRouteChangeOptions() {
		assertFalse(RoutingUtil.shouldRetargetPageFragment(true, "watch", null))
	}
}
