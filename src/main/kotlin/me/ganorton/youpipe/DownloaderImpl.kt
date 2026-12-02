// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response

public class DownloaderImpl : Downloader() {
	private val http = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(10))
		.build()

	/* YouTube occasionally returns a truncated JSON body; retrying usually gets a complete one */
	private val maxAttempts = 3

	public override fun execute(request: Request): Response? {
		println("%s REQUEST TO %s".format(request.httpMethod(), request.url()))

		val builder = HttpRequest.newBuilder(URI.create(request.url()))

		request.headers().forEach { header, values ->
			/* java.net.http refuses a handful of headers outright */
			if (header.lowercase() in listOf("connection", "expect", "range", "te")) {
				return@forEach
			}
			for (value in values) {
				builder.header(header, value)
			}
		}

		val bodyPublisher = if (request.dataToSend() == null)
			HttpRequest.BodyPublishers.noBody()
		else
			HttpRequest.BodyPublishers.ofByteArray(request.dataToSend())

		/* Bound request duration so a hung fetch cannot stall a background refresh forever */
		val req = builder.method(request.httpMethod(), bodyPublisher).timeout(Duration.ofSeconds(20)).build()

		for (attempt in 1..this.maxAttempts) {
			/* A refresh that has been aborted interrupts this thread; do not retry */
			if (Thread.currentThread().isInterrupted()) {
				return null
			}

			try {
				val res = this.http.send(req, HttpResponse.BodyHandlers.ofString())
				val body = res.body()
				val headers = res.headers().map()
				val contentType = headers.get("content-type")?.firstOrNull() ?: ""

				if (res.statusCode() == 200 && contentType.contains("json") && !body.startsWith("{")) {
					if (attempt < this.maxAttempts) {
						System.err.println("DownloaderImpl: incomplete JSON body (${body.length} bytes) from ${request.url()}, retrying (attempt $attempt)")
						Thread.sleep(1000L * attempt)
						continue
					}
				}

				/* java.net.http does not expose the status phrase */
				return Response(res.statusCode(), "", headers, body, res.uri().toString())
			} catch (e: Exception) {
				if (attempt < this.maxAttempts) {
					System.err.println("DownloaderImpl: request to ${request.url()} failed (${e.javaClass.simpleName}), retrying (attempt $attempt)")
					Thread.sleep(1000L * attempt)
					continue
				}
				throw e
			}
		}

		return null
	}
}
