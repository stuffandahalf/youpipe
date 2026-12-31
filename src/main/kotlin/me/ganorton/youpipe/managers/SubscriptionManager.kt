// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.managers

import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import io.vertx.core.Vertx
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.services.youtube.YoutubeService
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeChannelLinkHandlerFactory
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.local.subscription.workers.ImportExportJsonHelper
import org.schabi.newpipe.local.subscription.workers.SubscriptionItem
import me.ganorton.youpipe.DataManager

public object SubscriptionManager : DataManager<List<SubscriptionItem>, SubscriptionManager.ImportStrategy>("config/subscriptions.json", listOf()) {
	public var feedLastUpdated: Instant? = null
		private set
	public var feedFailures: MutableList<SubscriptionItem> = mutableListOf<SubscriptionItem>()
	public var feed: List<StreamInfoItem> = listOf<StreamInfoItem>()
		private set

	/* 2 week cutoff, kludge until performance is improved */
	private val cutoffInstant = Instant.ofEpochSecond(Instant.now().getEpochSecond() - (2 * 7 * 24 * 60 * 60))
	private val service = YoutubeService(0)
	private val linkHandlerFactory = service.getChannelTabLHFactory()

	/* Background refresh state: fetching every subscription takes a while, so it runs on a
	   blocking thread pool and the UI polls the progress. */
	private var vertx: Vertx? = null
	private val refreshRunning = AtomicBoolean(false)
	private val refreshCancelled = AtomicBoolean(false)
	private val refreshTotal = AtomicInteger(0)
	private val refreshProcessed = AtomicInteger(0)
	private var refreshCompletedAt: Instant? = null

	/* The thread doing the fetching, so the stall monitor can interrupt it when aborting */
	private var refreshThread: Thread? = null

	/* Abort a refresh whose progress counter does not advance this many checks in a row */
	private val stallCheckIntervalMs = 1000L
	private val maxStalledChecks = 5
	private var stallTimerId = -1L
	private var stallLastProcessed = 0
	private var stalledChecks = 0

	private var refreshTimerId: Long? = null
	private var refreshTimerVertx: Vertx? = null
	private var scheduledRefresh: (Vertx) -> Unit = { this.startRefresh(it) }
	private var scheduledIntervalMillis: () -> Long = { SettingsManager.data.refreshInterval * 60_000L }

	public override fun read(stream: InputStream): List<SubscriptionItem> =
		ImportExportJsonHelper.readFrom(stream)

	public override fun write(stream: OutputStream, data: List<SubscriptionItem>) =
		ImportExportJsonHelper.writeTo(data, stream)

	public fun importStream(stream: InputStream, source: ExportSource): List<SubscriptionItem> {
		if (source == ExportSource.YOUTUBE) {
			return YoutubeService(0).getSubscriptionExtractor().fromInputStream(stream) as List<SubscriptionItem>
		}
		return this.read(stream)
	}

	public override fun updateData(strategy: ImportStrategy, newData: List<SubscriptionItem>) {
		val mergedData = when (strategy) {
			ImportStrategy.MERGE -> {
				var unifiedData = (this.data + newData)
				unifiedData = unifiedData.filterIndexed { i, d ->
					unifiedData.indexOfFirst { d2 -> d2 == d } != i
				}
				unifiedData.sortedWith { a, b -> a.name.compareTo(b.name) }
			}
			ImportStrategy.OVERWRITE -> newData
			//"intersection" -> 
			else -> {
				System.err.println("Unsupported update strategy \"$strategy\"")
				null
			}
		}
		println("NEW DATA = $mergedData")
		if (mergedData != null) {
			this.data = mergedData
		}
		this.store()
	}


	/* Starts a background refresh of the whole feed. Returns false if one is already running. */
	public fun startRefresh(vertx: Vertx): Boolean {
		if (this.refreshRunning.get()) {
			return false
		}

		this.vertx = vertx
		this.refreshRunning.set(true)
		this.refreshCancelled.set(false)
		this.refreshTotal.set(this.data.size)
		this.refreshProcessed.set(0)
		this.refreshCompletedAt = null

		vertx.executeBlocking({
			this.refreshThread = Thread.currentThread()
			try {
				this.retrieveFeed()
			} catch (e: Exception) {
				println("SubscriptionManager: refresh aborted with $e")
			} finally {
				this.refreshThread = null
			}
		})
			.onComplete({ result ->
				println("SubscriptionManager: background refresh finished (success=${result.succeeded()}, aborted=${this.refreshCancelled.get()})")
				this.stopStallMonitor()
				this.refreshCompletedAt = Instant.now()
				this.refreshRunning.set(false)
			})

		this.startStallMonitor()

		return true
	}

	@Synchronized
	public fun startScheduledRefresh(vertx: Vertx) {
		this.startScheduledRefresh(
			vertx,
			refresh = { this.startRefresh(it) },
			intervalMillis = { SettingsManager.data.refreshInterval * 60_000L })
	}

	@Synchronized
	internal fun startScheduledRefresh(
		vertx: Vertx,
		refresh: (Vertx) -> Unit,
		intervalMillis: () -> Long
	) {
		this.cancelScheduledRefresh()
		this.refreshTimerVertx = vertx
		this.scheduledRefresh = refresh
		this.scheduledIntervalMillis = intervalMillis
		this.scheduledRefresh(vertx)
		this.scheduleRefresh(vertx)
	}

	@Synchronized
	public fun rescheduleRefresh(vertx: Vertx) {
		if (this.refreshTimerVertx == null) {
			return
		}
		this.cancelScheduledRefresh()
		this.refreshTimerVertx = vertx
		this.scheduleRefresh(vertx)
	}

	@Synchronized
	public fun stopScheduledRefresh() {
		this.cancelScheduledRefresh()
		this.refreshTimerVertx = null
	}

	private fun cancelScheduledRefresh() {
		val timer = this.refreshTimerId
		if (timer != null) {
			this.refreshTimerVertx?.cancelTimer(timer)
			this.refreshTimerId = null
		}
	}

	private fun scheduleRefresh(vertx: Vertx) {
		val delay = this.scheduledIntervalMillis()
		require(delay > 0) { "Subscription refresh interval must be positive" }
		val refresh = this.scheduledRefresh
		this.refreshTimerId = vertx.setPeriodic(delay) {
			refresh(vertx)
		}
	}

	/* Checks progress every second; aborts a refresh whose counter has not advanced for maxStalledChecks checks */
	private fun startStallMonitor() {
		this.stallLastProcessed = this.refreshProcessed.get()
		this.stalledChecks = 0
		this.scheduleStallCheck()
	}

	/* Vert.x timers are one-shot, so each check reschedules the next while the refresh is running */
	private fun scheduleStallCheck() {
		val vertx = this.vertx ?: return

		this.stallTimerId = vertx.setTimer(this.stallCheckIntervalMs) { _ ->
			val current = this.refreshProcessed.get()
			if (current != this.stallLastProcessed) {
				this.stallLastProcessed = current
				this.stalledChecks = 0
			} else {
				this.stalledChecks += 1
				if (!this.refreshCancelled.get() && this.stalledChecks >= this.maxStalledChecks) {
					println("SubscriptionManager: no progress for ${this.maxStalledChecks} checks (processed $current of ${this.refreshTotal.get()}), aborting refresh")
					this.refreshCancelled.set(true)

					/* Interrupt the fetch so a hung request cannot keep the refresh alive */
					val thread = this.refreshThread
					if (thread != null) {
						thread.interrupt()
					}
				}
			}

			if (this.refreshRunning.get()) {
				this.scheduleStallCheck()
			}
		}
	}

	private fun stopStallMonitor() {
		if (this.stallTimerId >= 0) {
			this.vertx?.cancelTimer(this.stallTimerId)
			this.stallTimerId = -1L
		}
	}

	public fun isRefreshing(): Boolean = this.refreshRunning.get()

	/* True when the stall monitor aborted the current or most recent refresh */
	public fun wasRefreshAborted(): Boolean = this.refreshCancelled.get()

	/* True once at least one refresh has finished */
	public fun hasRefreshCompleted(): Boolean = this.refreshCompletedAt != null

	public fun refreshProcessedCount(): Int = this.refreshProcessed.get()
	public fun refreshTotalCount(): Int = this.refreshTotal.get()

	/* Fetches the feed for every subscription, recording progress so the UI can poll it.
	   Once the refresh is aborted, the remaining subscriptions are skipped. */
	public fun retrieveFeed(): List<StreamInfoItem> {
		this.feedFailures.clear()
		val fastFetching = SettingsManager.data.fastFetching

		this.feed = SubscriptionManager.data
			.map { item ->
				if (this.refreshCancelled.get()) {
					null
				} else {
					val extractor =
						if (fastFetching)
							this.service.getFeedExtractor(item.url)
						else {
							var channelId = YoutubeChannelLinkHandlerFactory.getInstance().getId(item.url)
							val linkHandler = service.getChannelTabLHFactory().fromQuery(channelId, listOf(ChannelTabs.VIDEOS), "")
							service.getChannelTabExtractor(linkHandler)
						}

					val page = try {
						extractor.fetchPage()
						extractor.getInitialPage()
					} catch (e: Exception) {
						this.feedFailures.add(item)
						null
					}

					this.refreshProcessed.incrementAndGet()

					page
				}
			}
			.filter { it != null }
			.flatMap { it!!.getItems() }
			.map { it as? StreamInfoItem }
			.filter { it != null && it.getUploadDate()?.getInstant()!!.isAfter(cutoffInstant) }
			.map { it as StreamInfoItem }
			.sortedByDescending { it!!.getUploadDate()?.getInstant()!!.getEpochSecond() ?: 0 }

		this.feedLastUpdated = Instant.now()
		return this.feed
	}

	public fun subscribe(item: SubscriptionItem) {
		val index = this.data.indexOf(item)
		val newData = mutableListOf<SubscriptionItem>()
		newData.addAll(this.data)

		if (index < 0) {
			newData.add(item)
		} else {
			newData[index] = item
		}
		newData.sortBy { it.name.lowercase() }
		this.data = newData
		this.store()
	}

	public fun unsubscribe(item: SubscriptionItem) {
		val index = this.data.indexOf(item)
		if (index < 0) {
			return
		}
		this.data = this.data.subList(0, index) + this.data.subList(index + 1, this.data.size)
		this.store()
	}

	public enum class ImportStrategy {
		MERGE,
		OVERWRITE
	}

	public enum class ExportSource {
		YOUTUBE,
		NEWPIPE,
		YOUPIPE
	}
}

