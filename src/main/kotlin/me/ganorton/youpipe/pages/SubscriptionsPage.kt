// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.pages

import io.vertx.ext.web.RoutingContext
import java.io.FileInputStream
import java.time.Instant
import kotlinx.serialization.json.Json
import org.schabi.newpipe.extractor.feed.FeedExtractor
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.local.subscription.workers.SubscriptionItem
import me.ganorton.youpipe.BasePage
import me.ganorton.youpipe.managers.SettingsManager
import me.ganorton.youpipe.managers.SubscriptionManager
import me.ganorton.youpipe.utilities.RoutingUtil

public class SubscriptionsPage(basePath: String, subscriptionsPath: String) : BasePage(basePath) {
	public override val defaultTab = "list"
	public override val tabs = arrayOf(
		TabHandler("list", this::handleList),
		TabHandler("feed", this::handleFeed))

	public override val supportHandlers: Map<String, (RoutingContext) -> Unit> = mapOf(
		"import" to ::handleImport,
		"refresh" to ::handleRefreshFeed,
		"export" to ::handleExport)

	public override fun handle(ctx: RoutingContext) { }

	public fun handleList(ctx: RoutingContext) {
		ctx.data<List<SubscriptionItem>>().put("subscriptions", SubscriptionManager.data)
		ctx.data<List<SubscriptionManager.ImportStrategy>>().put("importStrategies", SubscriptionManager.ImportStrategy.entries)
		ctx.data<List<SubscriptionManager.ExportSource>>().put("exportSources", SubscriptionManager.ExportSource.entries)
	}

	public fun handleFeed(ctx: RoutingContext) {
		println("SubscriptionHandler::handleAllSubscriptions")

		println("RESULT COUNT = ${SubscriptionManager.feed.size}, FAILURES = ${SubscriptionManager.feedFailures}")
		ctx.data<Instant>().put("feedLastUpdated", SubscriptionManager.feedLastUpdated)
		ctx.data<List<SubscriptionItem>>().put("failures", SubscriptionManager.feedFailures)
		ctx.data<List<StreamInfoItem>>().put("listItems", SubscriptionManager.feed)
	}

	public fun handleImport(ctx: RoutingContext) {
		val importStrategy = ctx.request().getParam("importStrategy")
		val exportSource = ctx.request().getParam("exportSource")
		val importedContents = ctx.fileUploads()
			.flatMap { file ->
				val subs = FileInputStream(file.uploadedFileName()).use { SubscriptionManager.importStream(it, SubscriptionManager.ExportSource.valueOf(exportSource)) }
				file.delete()
				subs
			}

		SubscriptionManager.updateData(SubscriptionManager.ImportStrategy.valueOf(importStrategy), importedContents)
		RoutingUtil.redirect(ctx, this.basePath)
	}

	public fun handleRefreshFeed(ctx: RoutingContext) {
		println("SubscriptionHandler::handleRefreshFeed (THIS WILL TAKE A WHILE)")
		SubscriptionManager.retrieveFeed()
		if (ctx.data<Boolean>()["isFragment"] == true) {
			/* render the refreshed feed fragment directly so the tab content updates in place;
			   avoids relying on a server redirect, which is fragile behind a reverse proxy */
			ctx.data<Instant>().put("feedLastUpdated", SubscriptionManager.feedLastUpdated)
			ctx.data<List<SubscriptionItem>>().put("failures", SubscriptionManager.feedFailures)
			ctx.data<List<StreamInfoItem>>().put("listItems", SubscriptionManager.feed)
			ctx.data<String>().put("tabTemplate", "${this.templatePrefix}/feed")
		} else {
			RoutingUtil.redirect(ctx, "$basePath/feed")
		}
	}

	public fun handleExport(ctx: RoutingContext) {
		ctx.response()
			.putHeader("Content-Type", "application/json")
			.putHeader("Content-Disposition", "attachment; filename=\"subscriptions.json\"")
			.end(Json.encodeToString(SubscriptionManager.data))
	}

	public fun handleAdd(ctx: RoutingContext) {
		println("SubscriptionHandler::handleAdd")
	}

	public fun handleRemove(ctx: RoutingContext) {
		println("SubscriptionHandler::handleRemove")
	}
}

