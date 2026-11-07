// Copyright (C) 2026 Gregory Norton
// SPDX-License-Identifier: GPL-3.0-only

package me.ganorton.youpipe.utilities

import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.http.HttpServerResponse
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

public class StreamMuxer(private val vertx: Vertx, private val cacheDir: String = "cache/streams") {

	/* owns ffmpeg lifecycle: supersede-on-rerequest, close-driven teardown, reaping */
	private val muxers = MuxerManager(vertx)

	init {
		/* leftover per-key FIFOs persist across runs (they are shared and must not be
		   deleted by a run racing a superseding one); sweep away only FIFOs whose
		   key has no live ffmpeg run anymore */
		vertx.setPeriodic(30000) {
			val live = muxers.liveKeys()
			for (fifo in File(cacheDir).listFiles() ?: emptyArray()) {
				if (fifo.isFile && fifo.name.endsWith(".fifo")) {
					val key = fifo.name.removeSuffix(".fifo")
					if (key !in live) fifo.delete()
				}
			}
		}
	}

	companion object {
		/* googlevideo is picky about bare tool user agents */
		private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
		private const val MUX_TIMEOUT_MINUTES = 10L
		/* cap on streamed fragment size: without it ffmpeg buffers a whole GOP
		   (~2s of media) before flushing the first moof+mdat, which is the delay
		   between a scrub and playback resuming after a pipe restart */
		private const val STREAM_FRAGMENT_SIZE = 262144
		/* googlevideo throttles each connection independently (measured ~3.5 MB/s per
		   connection, scaling nearly linearly with parallelism), while a 1080p stream
		   can need more than that to keep up with realtime playback */
		private const val DOWNLOAD_WORKERS = 3
		private const val DOWNLOAD_CHUNK = 1 shl 20
	}

	/* one future per in-flight mux so concurrent requests share a single ffmpeg run */
	private val inflight = ConcurrentHashMap<String, Future<File>>()
	/* keys whose cache file is currently being populated by a streaming run */
	private val streamingCache = ConcurrentHashMap<String, Boolean>()

	public fun resolve(videoId: String, videoItag: Int, audioItag: Int, videoUrl: String, audioUrl: String, audioIsMp4: Boolean, response: HttpServerResponse, isWebm: Boolean = false): Future<File> {
		val key = "$videoId-$videoItag-$audioItag"
		val target = File(cacheDir, "$key.${if (isWebm) "webm" else "mp4"}")

		if (target.isFile) {
			return Future.succeededFuture(target)
		}

		val job = inflight.computeIfAbsent(key) { _ -> this.mux(videoUrl, audioUrl, audioIsMp4, target, response, isWebm) }
		job.onSuccess { _ -> this.inflight.remove(key) }
		job.onFailure { _ -> this.inflight.remove(key) }
		return job
	}

	/* returns the muxed cache file if one already exists, without starting a mux */
	public fun cachedFile(videoId: String, videoItag: Int, audioItag: Int, isWebm: Boolean = false): File? {
		val target = File(cacheDir, "$videoId-$videoItag-$audioItag.${if (isWebm) "webm" else "mp4"}")
		return if (target.isFile) target else null
	}

	/* FFmpeg writes stts entries as (sample_count, sample_delta) while ISO 14496-3
	   specifies (sample_delta, sample_count). Chromium parses strictly per spec, which
	   makes native seeking on ffmpeg-muxed files stall mid-GOP. Swap the pairs when
	   ffmpeg's ordering is detected: only one interpretation matches stsz's sample count. */
	private fun fixSttsOrder(file: File) {
		var patched = false
		java.io.RandomAccessFile(file, "rw").use { raf ->
			patched = this.walkBoxes(raf, 0L, file.length())
		}
		if (patched) {
			println("Fixed stts sample order in ${file.name}")
		}
	}

	private fun fourcc(s: String) =
		(s[0].toInt() shl 24) or (s[1].toInt() shl 16) or (s[2].toInt() shl 8) or s[3].toInt()

	private fun walkBoxes(raf: java.io.RandomAccessFile, start: Long, end: Long): Boolean {
		var patched = false
		var pos = start
		while (pos + 8 <= end) {
			raf.seek(pos)
			var size = raf.readInt().toLong() and 0xFFFFFFFFL
			val type = raf.readInt()
			if (size == 1L) size = raf.readLong()
			if (size < 8 || pos + size > end) return patched
			if (type == fourcc("moov") || type == fourcc("trak") ||
				type == fourcc("mdia") || type == fourcc("minf")) {
				/* call first: patched || walkBoxes(...) would skip later tracks */
				patched = this.walkBoxes(raf, pos + 8, pos + size) || patched
			} else if (type == fourcc("stbl")) {
				patched = this.patchStbl(raf, pos + 8, pos + size) || patched
			}
			pos += size
		}
		return patched
	}

	private fun patchStbl(raf: java.io.RandomAccessFile, start: Long, end: Long): Boolean {
		var sttsPos = -1L
		var sampleCount = -1
		var pos = start
		while (pos + 8 <= end) {
			raf.seek(pos)
			var size = raf.readInt().toLong() and 0xFFFFFFFFL
			val type = raf.readInt()
			if (size == 1L) size = raf.readLong()
			if (size < 8 || pos + size > end) break
			if (type == fourcc("stts")) {
				sttsPos = pos
			} else if (type == fourcc("stsz")) {
				raf.skipBytes(4) // version + flags
				if (raf.readInt() == 0) { // default sample size; count follows when zero
					sampleCount = raf.readInt()
				}
			}
			pos += size
		}
		if (sttsPos < 0 || sampleCount <= 0) return false

		raf.seek(sttsPos + 12)
		val entries = raf.readInt()
		if (entries <= 0 || entries > 1_000_000) return false

		var sumFirst = 0L
		var sumSecond = 0L
		for (i in 0 until entries) {
			raf.seek(sttsPos + 16 + i * 8L)
			sumFirst += raf.readInt().toLong() and 0xFFFFFFFFL
			sumSecond += raf.readInt().toLong() and 0xFFFFFFFFL
		}

		if (sumFirst == sampleCount.toLong() && sumSecond != sampleCount.toLong()) {
			for (i in 0 until entries) {
				raf.seek(sttsPos + 16 + i * 8L)
				val a = raf.readInt().toLong() and 0xFFFFFFFFL
				val b = raf.readInt().toLong() and 0xFFFFFFFFL
				raf.seek(sttsPos + 16 + i * 8L)
				raf.writeInt(b.toInt())
				raf.writeInt(a.toInt())
			}
			return true
		}
		return false
	}

	/* -c copy means no transcoding: ffmpeg only remultiplexes the two containers.
	   VP9/VP8 streams are piped as WebM because browsers on the Firefox side cannot
   decode VP9 inside an MP4 container, and opus audio needs no re-encode there */
	private fun buildCommand(videoUrl: String, audioUrl: String, audioIsMp4: Boolean, startSec: Int, movflags: String, output: String, fragSize: Int = 0, isWebm: Boolean = false): ArrayList<String> {
		val command = ArrayList<String>(listOf(
			"ffmpeg",
			"-hide_banner",
			"-loglevel", "error"))

		/* -user_agent is an HTTP protocol option; ffmpeg errors out when the input
		   is a local FIFO fed by our own downloader */
		if (videoUrl.startsWith("http")) {
			command.addAll(listOf("-user_agent", USER_AGENT))
		}

		/* -ss must precede EACH input: ffmpeg options are positional per-input, so a
		   single leading -ss would seek only the video and leave the audio at 0 */
		if (startSec > 0) {
			command.addAll(listOf("-ss", startSec.toString(), "-i", videoUrl))
			command.addAll(listOf("-ss", startSec.toString(), "-i", audioUrl))
		} else {
			command.addAll(listOf("-i", videoUrl, "-i", audioUrl))
		}

		if (isWebm) {
			command.addAll(listOf("-c", "copy"))
		} else if (audioIsMp4) {
			command.add("-c")
			command.add("copy")
		} else {
			/* opus/webm audio cannot ride into an MP4 unmodified; re-encode only the small audio track */
			command.add("-c:v")
			command.add("copy")
			command.add("-c:a")
			command.add("aac")
		}

		if (!isWebm && fragSize > 0) {
			command.addAll(listOf("-frag_size", fragSize.toString()))
		}

		if (isWebm) {
			command.addAll(listOf("-f", "webm", output))
		} else {
			command.addAll(listOf("-movflags", movflags, "-f", "mp4", output))
		}
		return command
	}

	/* the signed googlevideo URL carries the exact byte length of the stream */
	private fun streamLength(url: String): Long? {
		val match = Regex("clen=(\\d+)").find(url)
		return match?.groups[1]?.value?.toLongOrNull()
	}

	private fun makeFifo(path: String): Boolean {
		val fifo = File(path)
		if (fifo.exists()) {
			/* a leftover regular file (crashed run) would silently masquerade as a pipe */
		 if (Files.isRegularFile(fifo.toPath())) fifo.delete() else return true
		}
		val mk = ProcessBuilder(listOf("mkfifo", path)).start()
		return mk.waitFor(5, TimeUnit.SECONDS) && mk.exitValue() == 0
	}

	/* download url into out using pipelined range requests: the workers fetch 1 MiB
	   blocks ahead of the writer, which hands them to ffmpeg in order. ffmpeg's own
	   HTTP stack uses a single connection per input, so this multiplies throughput */
	private fun parallelFeed(label: String, url: String, totalBytes: Long, out: FileOutputStream, stopped: AtomicBoolean): Boolean {
		val client = HttpClient.newHttpClient()
		val blocks = ((totalBytes + DOWNLOAD_CHUNK - 1) / DOWNLOAD_CHUNK).toInt()
		val nextBlock = AtomicInteger(0)
		val fetched = ConcurrentHashMap<Int, ByteArray>()
		val workers = ArrayList<Thread>()

		for (w in 0 until DOWNLOAD_WORKERS) {
			val worker = Thread {
				while (!stopped.get()) {
                    val block = nextBlock.getAndIncrement()
                    if (block >= blocks) break
                    val from = block.toLong() * DOWNLOAD_CHUNK
                    val to = minOf(totalBytes - 1, from + DOWNLOAD_CHUNK - 1)
                    var data: ByteArray? = null
                    /* YouTube throttles bursts of connections; back off progressively
                       on failures rather than giving up and truncating the stream */
                    var delay = 500L
                    for (attempt in 0 until 6) {
                        try {
                            val request = HttpRequest.newBuilder(URI.create(url))
                                .header("User-Agent", USER_AGENT)
                                .header("Range", "bytes=$from-$to")
                                /* a stalled googlevideo response must not hold the whole
                                   first block hostage: retry sooner instead of waiting 30s */
                                .timeout(Duration.ofSeconds(8))
                                .GET()
                                .build()
                            val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                            if (response.statusCode() == 206 || response.statusCode() == 200) {
                                data = response.body()
                                break
                            }
                        } catch (_: Exception) {
                        }
                        Thread.sleep(delay)
                        delay = minOf(8000L, delay * 2)
                    }
                    if (data == null) {
                        println("range fetch failed at block $block/$blocks")
                        stopped.set(true)
                        break
                    }
                    fetched[block] = data
                }
            }
            worker.isDaemon = true
            workers.add(worker)
            worker.start()
        }

        try {
            var written = 0
            var stallLogged = false
            val start = System.currentTimeMillis()
            while (!stopped.get() && written < blocks) {
                val data = fetched[written]
                if (data == null) {
                    if (!stallLogged && System.currentTimeMillis() - start > 5000) {
                        println("feed $label: first block still pending after 5s")
                        stallLogged = true
                    }
                    Thread.sleep(20)
                    continue
                }
                out.write(data)
                written++
            }
            /* only a feed that delivered every block produced a complete stream */
            return written >= blocks
        } catch (_: IOException) {
            /* ffmpeg died (scrub or client disconnect): stop the workers */
            stopped.set(true)
            return false
        } finally {
            stopped.set(true)
            try { out.close() } catch (_: Exception) {}
        }
    }

	/* single-track WebM pipe for the dual-SourceBuffer MSE path. Chromium's WebM cluster
	   parser compares cluster-relative block timecodes across ALL tracks, and ffmpeg's
	   muxed VP9+opus output deterministically interleaves a video block 1ms below the
	   previous audio block (opus preroll is stripped on demux and re-added on mux, which
	   rounds audio timecodes up against 33ms video frames), so a muxed pipe can never
	   parse. Single-track streams have no cross-track ordering to violate - the same
	   structure YouTube DASH uses with its separate video/audio SourceBuffers. */
	public fun streamSingle(response: HttpServerResponse, key: String, url: String, startSec: Int, preRollOk: Boolean): Future<Void> {
		val fifo = File(cacheDir, "$key.fifo")
		val len = streamLength(url)
		/* every fetch goes through the parallel feed's HttpClient: YouTube's edge
		   intermittently 403s ffmpeg's own HTTP stack on the same URLs that the feed
		   fetches fine (pot-token enforcement on the extracted URLs), so ffmpeg is
		   only ever given a FIFO. A seek restart that must not re-download the whole
		   pre-roll (video: gigabytes) is the one exception and lets ffmpeg range-seek
		   the URL directly; audio's pre-roll is small enough to discard-read instead */
		val piped = (startSec == 0 || preRollOk) && len != null && makeFifo(fifo.absolutePath)

		val command = ArrayList<String>(listOf(
			"ffmpeg",
			"-hide_banner",
			"-loglevel", "error"))

		/* -user_agent is an HTTP protocol option; ffmpeg errors out when the input
		   is a local FIFO fed by our own downloader */
		if (!piped) {
			command.addAll(listOf("-user_agent", USER_AGENT))
		}
		if (startSec > 0) {
			command.addAll(listOf("-ss", startSec.toString()))
		}
		command.addAll(listOf("-i", if (piped) fifo.absolutePath else url))
		command.addAll(listOf("-c", "copy", "-f", "webm", "pipe:1"))

		response.putHeader("Content-Type", "video/webm")
		response.putHeader("Cache-Control", "no-store")
		/* the byte count is unknown until ffmpeg finishes */
		response.setChunked(true)
		/* flush the head immediately: ffmpeg produces nothing until the parallel feed
		   delivers its first block, and YouTube intermittently stalls that for tens of
		   seconds - without a written head the browser's fetch promise never resolves */
		response.writeHead()

		println("Streaming track $key from ${startSec}s (parallel: $piped)")

		/* run the copy loop on a dedicated thread, NOT a pooled executeBlocking worker:
		   a stream blocks its thread for its whole lifetime, and enough hung/stale
		   streams exhausted the shared worker pool so new requests never got a thread
		   and ffmpeg was never even spawned - "the stream never begins" */
		val promise = Promise.promise<Void>()
		val worker = Thread {
			try {
			val process: java.lang.Process = ProcessBuilder(command)
				.redirectError(File(cacheDir, "$key-ffmpeg.log"))
				.start()
			/* client scrubbing or buffer-swap closes the connection; the manager stops
			   the pipe, and a newer request for the same track supersedes this one */
			muxers.attach(key, process, response)

			val stop = AtomicBoolean(false)
			var feed: Thread? = null
			if (piped) {
				feed = Thread { parallelFeed(key, url, len!!, FileOutputStream(fifo.path), stop) }
				feed.isDaemon = true
				feed.start()
			}

			try {
				val input = process.getInputStream()
				val buffer = ByteArray(64 * 1024)
				while (true) {
					val read = input.read(buffer)
					if (read <= 0) break
					/* no response.closed() poll here: it can read true before any byte was
					   written and strand the client's reader with neither data nor an end of
					   stream - the closeHandler kills ffmpeg on a real close, which ends this
					   loop through read<=0 instead */
					/* backpressure: Vert.x buffers unboundedly, so a slow client would
					   accumulate the whole file in heap. Waiting here lets the kernel pipe
					   push back on ffmpeg, which pauses its YouTube reads */
					while (response.writeQueueFull()) Thread.sleep(50)
					response.write(Buffer.buffer(Arrays.copyOf(buffer, read)))
				}
				val exited = process.waitFor(30, TimeUnit.SECONDS)
				if (!exited) println("track $key: ffmpeg did not exit (killing in finally)")
			} finally {
				stop.set(true)
				process.destroy()
				/* killing ffmpeg closes the FIFO read end, which unblocks a stuck writer */
				feed?.join(5000)
				/* do NOT delete the FIFO here: the path is shared per key, and a newer
				   superseding run may already be opening it. Deleting it out from under
				   that run makes ffmpeg fail with "No such file or directory". Leftover
				   FIFOs are re-used by makeFifo and swept periodically. */
			}
			response.end()
			promise.complete(null)
			} catch (e: Exception) {
				/* ffmpeg failed to start, or teardown threw - surface it to the caller
				   so the 502 reaches the client instead of a hung connection */
				promise.fail(e)
			}
		}
		worker.isDaemon = true
		worker.start()
		return promise.future()
	}

	/* streams fragmented MP4 (empty moov + keyframe-aligned fragments) straight from
	   ffmpeg's stdout to the client; the MSE player restarts this endpoint at the seek
	   position, so no byte index needs to exist before the bytes do */
	public fun streamFragmented(response: HttpServerResponse, videoId: String, videoItag: Int, audioItag: Int, videoUrl: String, audioUrl: String, audioIsMp4: Boolean, startSec: Int, isWebm: Boolean = false): Future<Void> {
		val key = "$videoId-$videoItag-$audioItag"
		val ext = if (isWebm) "webm" else "mp4"
		val target = File(cacheDir, "$key.$ext")
		val partial = File(cacheDir, "$key-stream.part")

		/* a run restarted at a seek position lets ffmpeg range-seek the URL directly;
		   only the full-from-zero run needs the parallel feed to beat the throttle */
		val videoFifo = File(cacheDir, "$key-video.fifo")
		val audioFifo = File(cacheDir, "$key-audio.fifo")
		val videoLen = streamLength(videoUrl)
		val audioLen = streamLength(audioUrl)
		val piped = startSec == 0 && videoLen != null && audioLen != null &&
			makeFifo(videoFifo.absolutePath) && makeFifo(audioFifo.absolutePath)

		val command = if (piped)
			buildCommand(videoFifo.absolutePath, audioFifo.absolutePath, audioIsMp4, 0, "frag_keyframe+empty_moov+default_base_moof", "pipe:1", STREAM_FRAGMENT_SIZE, isWebm)
		else
			buildCommand(videoUrl, audioUrl, audioIsMp4, startSec, "frag_keyframe+empty_moov+default_base_moof", "pipe:1", STREAM_FRAGMENT_SIZE, isWebm)

		response.putHeader("Content-Type", if (isWebm) "video/webm" else "video/mp4")
		response.putHeader("Cache-Control", "no-store")
		/* explicit chunked transfer: the byte count is unknown until ffmpeg finishes */
		response.setChunked(true)
		response.writeHead()

		println("Streaming $key from ${startSec}s (cacheable: ${startSec == 0 && !target.isFile}, parallel: $piped)")

		/* dedicated thread per stream, not a pooled executeBlocking worker - see
		   streamSingle: a stream holds its thread for its whole lifetime and pooled
		   workers were exhausted by stale streams, stalling every new request */
		val promise = Promise.promise<Void>()
		val worker = Thread {
			try {
			target.parentFile.mkdirs()

			/* stderr must stay OUT of the pipe: ffmpeg's retry/keepalive warnings would
			   be injected between atoms and corrupt the fragmented MP4 stream */
			val process: java.lang.Process = ProcessBuilder(command)
				.redirectError(File(cacheDir, "$key-ffmpeg.log"))
				.start()
			/* client scrubbing closes the connection; the manager stops the pipe and
			   supersedes this run when a seek or reload requests the same stream */
			muxers.attach(key, process, response)

			val videoStop = AtomicBoolean(false)
			val audioStop = AtomicBoolean(false)
			/* if either feed hit a fetch failure the stream is truncated, and a
			   truncated file must never be promoted to the cache */
			val feedsOk = AtomicBoolean(true)
			val feeds = ArrayList<Thread>()
			if (piped) {
                val vFeed = Thread { if (!parallelFeed("$key-video", videoUrl, videoLen!!, FileOutputStream(videoFifo.path), videoStop)) feedsOk.set(false) }
                val aFeed = Thread { if (!parallelFeed("$key-audio", audioUrl, audioLen!!, FileOutputStream(audioFifo.path), audioStop)) feedsOk.set(false) }
                vFeed.isDaemon = true
                aFeed.isDaemon = true
                feeds.add(vFeed); feeds.add(aFeed)
                vFeed.start()
                aFeed.start()
            }

			try {
				val input = process.getInputStream()
				val buffer = ByteArray(64 * 1024)
				/* only a run that starts at 0 and finishes uninterrupted can populate the cache */
				val cacheable = startSec == 0 && !target.isFile && streamingCache.putIfAbsent(key, true) == null

				while (true) {
					val read = input.read(buffer)
					if (read <= 0) break
					if (cacheable) {
						Files.write(partial.toPath(), Arrays.copyOf(buffer, read), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
					}
					/* no response.closed() poll: see streamSingle - a spurious true here
					   strands the client's reader; the closeHandler ends the run properly */
					/* backpressure: see streamSingle - without it Vert.x buffers the whole
					   file in heap when the client reads slower than ffmpeg produces */
					while (response.writeQueueFull()) Thread.sleep(50)
					response.write(Buffer.buffer(Arrays.copyOf(buffer, read)))
				}

                /* only treat the run as successful if it actually exited within the wait */
                val exited = process.waitFor(30, TimeUnit.SECONDS)
                if (!exited) println("ffmpeg did not exit for $key (killing in finally)")
                if (cacheable && exited && process.exitValue() == 0 && feedsOk.get()) {
                    if (isWebm) {
                        /* WebM needs no index fixup: browsers scan cluster headers
                           to seek, so the streamed partial is already a valid file */
                        Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        println("Cached muxed copy: ${target.absolutePath}")
                    } else {
                        /* the fragmented pipe has no moov index, so browsers cannot seek it
                           natively; remux the completed local file into a faststart progressive
                           file so later visits get full seeking without touching YouTube */
                        val remux = ProcessBuilder(listOf(
                            "ffmpeg", "-hide_banner", "-loglevel", "error",
                            "-i", partial.absolutePath,
                            "-c", "copy", "-movflags", "+faststart", target.absolutePath)).start()
                        remux.waitFor(2, TimeUnit.MINUTES)
                        if (remux.exitValue() == 0) {
                            fixSttsOrder(target)
                            println("Cached muxed copy: ${target.absolutePath}")
                        }
                    }
                }
            } finally {
                streamingCache.remove(key)
                videoStop.set(true)
                audioStop.set(true)
                process.destroy()
                /* killing ffmpeg closes the FIFO read ends, which unblocks any
                   writer stuck on a full pipe */
                for (t in feeds) t.join(5000)
                if (partial.isFile) partial.delete()
                /* FIFOs are shared per key and re-used across runs: deleting them here
                   races a superseding run that may be opening them (see streamSingle) */
            }
            response.end()
            promise.complete(null)
            } catch (e: Exception) {
                /* ffmpeg failed to start, or teardown threw - surface it so the 502
                   reaches the client instead of a hung connection */
                promise.fail(e)
            }
        }
        worker.isDaemon = true
        worker.start()
        return promise.future()
    }

	private fun mux(videoUrl: String, audioUrl: String, audioIsMp4: Boolean, target: File, response: HttpServerResponse, isWebm: Boolean = false): Future<File> {
		val partial = File(cacheDir, "${target.name}.part")

		val command = buildCommand(videoUrl, audioUrl, audioIsMp4, 0, "+faststart", partial.absolutePath, 0, isWebm)

		return vertx.executeBlocking<File> {
			target.parentFile.mkdirs()

			val process = ProcessBuilder(command).redirectErrorStream(true).start()
			/* a browser that abandons the progressive download (e.g. player.js taking
               over with MSE) must not leave ffmpeg hammering googlevideo unattended */
			response.closeHandler { process.destroyForcibly() }
			try {
				if (!process.waitFor(MUX_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
					process.destroyForcibly()
                    throw RuntimeException("ffmpeg timed out after ${MUX_TIMEOUT_MINUTES} minutes")
                }

                /* drain the log so we can report why a failed mux happened */
                val output = StringBuilder()
                process.inputReader().use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        output.append(line).append('\n')
                        line = reader.readLine()
                    }
                }

                if (process.exitValue() != 0) {
                    throw RuntimeException("ffmpeg exited with code ${process.exitValue()}: $output")
                }

                /* atomic rename so a half-written file is never served */
                if (!isWebm) fixSttsOrder(partial)
                Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                target
            } finally {
                process.destroy()
                if (partial.isFile) {
                    partial.delete()
                }
            }
        }
    }
}
