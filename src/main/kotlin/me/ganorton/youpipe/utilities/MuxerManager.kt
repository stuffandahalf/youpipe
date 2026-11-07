package me.ganorton.youpipe.utilities

import io.vertx.core.Vertx
import io.vertx.core.http.HttpServerResponse
import java.lang.Process
import java.util.concurrent.ConcurrentHashMap

/* Owns every ffmpeg process backing a live stream. A pipe run is only useful
   while its client is attached, so each process is tracked against its response
   and torn down structurally instead of best-effort:
   - a new request for the same stream key supersedes (kills) the previous run,
     which is what previously kept stale ffmpeg sessions alive across seeks,
     reloads and fallbacks until several competed for the same video
   - the response's close handler stops the run when the client disconnects
   - a reaper pass reaps exited handles and re-signals anything the close
     handler flagged but could not bring down */
class MuxerManager(private val vertx: Vertx) {

	class Handle(val key: String, val process: Process) {
		/* set once the client side is gone and teardown has been requested */
		@Volatile var orphaned = false
	}

	private val live = ConcurrentHashMap<String, Handle>()

	init {
		vertx.setPeriodic(5000) {
			for ((key, handle) in live) {
				if (!handle.process.isAlive) {
					/* exited on its own (completed run or SIGKILL landed): forget it */
					live.remove(key, handle)
				} else if (handle.orphaned) {
					/* SIGKILL cannot be blocked on Linux, so a still-alive orphaned
					   process means destroyForcibly never landed - retry the signal */
					handle.process.destroyForcibly()
				}
			}
		}
	}

	/* registers a freshly started process for key. Any previous live run of the
	   same stream is killed: two ffmpeg runs on one video are always a mistake */
	fun attach(key: String, process: Process, response: HttpServerResponse) {
		for (handle in live.values) {
			if (handle.key == key && !handle.orphaned) kill(handle, "superseded by a newer request")
		}
		val handle = Handle(key, process)
		live[key] = handle
		response.closeHandler {
			handle.orphaned = true
			if (process.isAlive) {
				println("stream $key: client closed, stopping ffmpeg")
				process.destroyForcibly()
			}
			live.remove(key, handle)
		}
	}

	private fun kill(handle: Handle, reason: String) {
		handle.orphaned = true
		if (handle.process.isAlive) {
			println("stream ${handle.key}: $reason, stopping ffmpeg")
			handle.process.destroyForcibly()
		}
	}

	/* the keys of all currently live ffmpeg runs: used to decide which leftover
	   FIFO files are safe to sweep away */
	fun liveKeys(): Set<String> = live.keys
}
