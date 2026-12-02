/* youpipe-player: pure-JS playback of YouTube's single-track WebM streams.

   No server-side muxing or transcoding: each track (VP9 video, opus audio) is
   streamed raw through a Range-capable proxy and appended straight into its
   own SourceBuffer - the same dual-buffer shape YouTube's own player uses.
   Chromium parses the WebM container incrementally, so sequential playback
   needs no fragment aligning at all.

   Scrubbing to a position outside the buffered range restarts the pipeline:
   each track is re-fetched with a Range request near the target byte offset,
   aligned forward to the next cluster boundary (YouTube clusters are GOP-sized
   and begin with a keyframe, so the decoder gets its reference frames), and
   appended after the WebM header into fresh SourceBuffers. Cluster timecodes
   are absolute, so no rebasing is needed.

   Browsers without MSE fall back to the best progressive stream served
   natively; non-JS clients get the plain <video> rendered by the template. */
(function () {
  /* EBML element-size field: the leading byte's highest set bit gives the
     number of bytes in the size value */
  function ebmlLen(b, at) {
    for (let i = 0; i < 8; i++) if (b[at] & (0x80 >> i)) return i + 1;
    return 8;
  }

  /* cluster starts in buf: [{offset, tcMs}] where offset is relative to buf.
     A candidate must have a well-formed size marker and an absolute timecode
     child, which rejects coincidental byte patterns inside frame payloads */
  function findClusters(buf) {
    const out = [];
    let at = 0;
    while (at + 12 < buf.length) {
      const idx = indexOfCluster(buf, at);
      if (idx < 0) break;
      const sn = ebmlLen(buf, idx + 4);
      if (sn > 4) { at = idx + 4; continue; } /* clusters never use >4-byte sizes */
      let size = buf[idx + 4] & ((1 << (8 - sn)) - 1);
      for (let i = 1; i < sn; i++) size = size * 256 + buf[idx + 4 + i];
      const body = idx + 4 + sn;
      if (body + 3 >= buf.length) break;
      const cn = ebmlLen(buf, body);
      let cid = 0;
      for (let i = 0; i < cn; i++) cid = cid * 256 + buf[body + i];
      if (cid !== 0xe7) { at = idx + 4; continue; } /* must start with timecode */
      const sm = ebmlLen(buf, body + cn);          /* size-marker length of the TC element */
      let tsz = buf[body + cn] & ((1 << (8 - sm)) - 1);
      for (let i = 1; i < sm; i++) tsz = tsz * 256 + buf[body + cn + i];
      if (tsz > 4 || body + cn + sm + tsz > buf.length) { at = idx + 4; continue; }
      let tc = 0;
      for (let i = 0; i < tsz; i++) tc = tc * 256 + buf[body + cn + sm + i];
      out.push({ offset: idx, tc: tc });
      at = body + size; /* clusters are contiguous: jump to the next one */
    }
    return out;
  }

  function indexOfCluster(buf, from) {
    for (let i = from; i + 3 < buf.length; i++) {
      if (buf[i] === 0x1f && buf[i + 1] === 0x43 && buf[i + 2] === 0xb6 && buf[i + 3] === 0x75) return i;
    }
    return -1;
  }

  class YoupipePlayer extends HTMLElement {
    /* htmx swaps remove the element from the page: without this teardown the
       coverage interval, janitor, and fallback timeout keep running against a
       detached video forever */
    disconnectedCallback() {
      if (this._teardown) this._teardown();
    }

    connectedCallback() {
      if (this._ready) return;
      this._ready = true;

      const videoUrl = this.getAttribute("video-url");
      const audioUrl = this.getAttribute("audio-url");
      const duration = parseFloat(this.getAttribute("duration")) || 0;
      const fallbackUrl = this.getAttribute("fallback-url") || "";
      const poster = this.getAttribute("poster") || "";

      const root = this.attachShadow({ mode: "open" });
      root.innerHTML = `
        <style>
          :host { display: block; }
          video { width: 100%; background: #000; }
          .status { font-size: 0.85rem; color: #666; padding: 4px 2px; }
        </style>
        <video id="pv" controls playsinline></video>
        <div class="status"></div>`;
      const video = root.getElementById("pv");
      const status = root.querySelector(".status");
      if (poster) video.poster = poster;

      let fellBack = false;
      let controller = null;
      let janitorTimer = null;
      let coverInterval = null;
      let fallbackTimeout = null;
      let mediaSource = null;
      let objectUrl = null;
      let vBuf = null, aBuf = null;

      /* stop every timer and in-flight fetch this element started */
      function teardown() {
        if (janitorTimer) { clearInterval(janitorTimer); janitorTimer = null; }
        if (coverInterval) { clearInterval(coverInterval); coverInterval = null; }
        if (fallbackTimeout) { clearTimeout(fallbackTimeout); fallbackTimeout = null; }
        if (controller) controller.abort();
        if (objectUrl) { URL.revokeObjectURL(objectUrl); objectUrl = null; }
      }
      this._teardown = teardown;

      function nativeFallback(reason) {
        if (fellBack) return;
        fellBack = true;
        if (controller) controller.abort();
        if (janitorTimer) { clearInterval(janitorTimer); janitorTimer = null; }
        status.textContent = "";
        if (objectUrl) { URL.revokeObjectURL(objectUrl); objectUrl = null; }
        video.src = fallbackUrl || "";
        console.log("youpipe-player: native fallback (" + reason + ")");
      }

      if (!videoUrl || typeof MediaSource === "undefined") {
        nativeFallback(fallbackUrl ? "no MSE support" : "no stream url");
        return;
      }

      /* each track keeps its own append queue so a quota failure or an
         aborted run never drops bytes for the other track */
      function makeAppender(sb) {
        const q = [];
        let queuedBytes = 0;
        let held = false;
        function flush() {
          if (held || !sb || sb.updating || q.length === 0) return;
          const segment = q.shift();
          queuedBytes -= segment.length;
          try {
            sb.appendBuffer(segment);
          } catch (e) {
            if (e.name === "QuotaExceededError") {
              q.unshift(segment);
              queuedBytes += segment.length;
              held = true;
              const cutoff = Math.max(0, video.currentTime - 5);
              if (sb.buffered.length && sb.buffered.start(0) < cutoff) {
                try {
                  sb.remove(0, cutoff);
                  sb.addEventListener("updateend", () => { held = false; flush(); }, { once: true });
                  return;
                } catch (_e) { /* remove raced an update */ }
              }
              setTimeout(() => { held = false; flush(); }, 1000);
              return;
            }
            console.error("MSE append failed (" + segment.length + " bytes): " + e.message);
          }
          sb.addEventListener("updateend", flush, { once: true });
        }
        return {
          push(segment) { queuedBytes += segment.length; q.push(segment); flush(); },
          bytes() { return queuedBytes; },
          flush,
        };
      }

      const tracks = [];
      let progressed = false;
      if (audioUrl) {
        tracks.push({ url: videoUrl, label: "video", clen: 0, header: null });
        tracks.push({ url: audioUrl, label: "audio", clen: 0, header: null });
      } else {
        tracks.push({ url: videoUrl, label: "video", clen: 0, header: null });
      }

      async function fetchRange(track, from, to, myController) {
        const headers = { Range: "bytes=" + from + (to != null ? "-" + to : "-") };
        const resp = await fetch(track.url, { headers, signal: myController.signal });
        if (!resp.ok) throw new Error("track " + track.label + " failed (" + resp.status + ")");
        const clen = parseInt(resp.headers.get("X-Stream-Length") || "0", 10);
        if (clen > 0) track.clen = clen;
        return resp;
      }

      /* the WebM header runs from byte 0 to the first cluster start; it is tiny
         and cached, so every restart can prepend it without another request */
      async function ensureHeader(track, myController) {
        if (track.header) return track.header;
        const resp = await fetchRange(track, 0, 65535, myController);
        const head = new Uint8Array(await resp.arrayBuffer());
        const clusters = findClusters(head);
        track.header = clusters.length ? head.subarray(0, clusters[0].offset) : head;
        return track.header;
      }

      /* locate the cluster boundary at or just before the target. Googlevideo
         answers small Range probes quickly but stalls on large ones, so the
         window is a few megabytes and slides backwards until it brackets the
         target timecode */
      async function findStartByte(track, targetSec, myController) {
        if (!duration || duration <= 0) return 0;
        const targetMs = targetSec * 1000;
        const est = Math.floor((targetSec / duration) * track.clen);
        const span = 4 * 1024 * 1024;
        /* A window at or below the estimate either contains a cluster starting
           at or before targetMs (a valid append point) or lies entirely before
           the target, in which case its last such cluster is still a valid — if
           slightly early — start. Sliding backwards covers the case where the
           variable-bitrate estimate put us past the target cluster */
        for (let attempt = 0; attempt < 12; attempt++) {
          const from = Math.max(0, est - attempt * span);
          const probe = new AbortController();
          const timer = setTimeout(() => probe.abort(), 6000);
          myController.signal.addEventListener("abort", () => probe.abort());
          try {
            const resp = await fetch(track.url, {
              headers: { Range: "bytes=" + from + "-" + (from + span - 1) },
              signal: probe.signal,
            });
            if (!resp.ok) continue;
            const window = new Uint8Array(await resp.arrayBuffer());
            const clusters = findClusters(window);
            let chosen = null;
            for (const c of clusters) {
              if (c.tc <= targetMs) chosen = c;
              else break;
            }
            if (chosen) return from + chosen.offset;
          } catch (e) {
            if (myController.signal.aborted) return 0; /* superseded restart */
          } finally {
            clearTimeout(timer);
          }
        }
        /* The estimate was off by more than the probe range. Returning it raw can
           land mid-cluster, and appending from inside a cluster throws an MSE
           parse error; byte 0 is always a parseable header start */
        return 0;
      }

      async function streamTrack(track, myController, startSec, buffer, appender) {
        let fromByte = 0;
        if (startSec > 0) fromByte = await findStartByte(track, startSec, myController);
        if (controller !== myController || fellBack) return;

        /* when restarting mid-file the playhead is still at 0 while the fresh
           buffers fill near startSec; gating on the real currentTime would
           forever think the buffer is absurdly far ahead and never append */
        function playheadRef() {
          if (startSec > 0 && video.currentTime < startSec) return startSec;
          return video.currentTime;
        }

        /* when restarting mid-file, the WebM header must be re-prepended so
           the fresh SourceBuffer can parse the appended clusters */
        if (fromByte > 0) {
          try {
            const header = await ensureHeader(track, myController);
            appender.push(header);
          } catch (e) { return; /* aborted */ }
        }

        /* googlevideo occasionally throttles a fresh Range request: retry a
           couple of times before giving up on the restart */
        let resp = null;
        for (let attempt = 0; attempt < 3 && !resp; attempt++) {
          try {
            resp = await fetchRange(track, fromByte, null, myController);
          } catch (e) {
            if (controller !== myController || fellBack) return;
            if (attempt === 2) {
              nativeFallback("track " + track.label + " unreachable: " + e.message);
              return;
            }
            await new Promise((resolve) => setTimeout(resolve, 1000 * (attempt + 1)));
          }
        }

        const reader = resp.body.getReader();
        while (true) {
          let chunk;
          try {
            chunk = await reader.read();
          } catch (e) {
            return; /* aborted */
          }
          if (chunk.done) break;
          progressed = true;
          for (let off = 0; off < chunk.value.length; off += 262144) {
            /* gate the feed so buffered stays a few seconds ahead of the
               playhead: Chromium cannot evict unplayed data, and an ever
               growing buffer hits the SourceBuffer quota */
            while (controller === myController && !fellBack) {
              const ahead = buffer.buffered.length ? buffer.buffered.end(buffer.buffered.length - 1) - playheadRef() : 0;
              const cap = (video.paused || video.readyState < 2) ? 45 : 12;
              if (ahead < cap && appender.bytes() < 1048576) break;
              appender.flush();
              await new Promise((resolve) => setTimeout(resolve, 50));
            }
            /* a superseded run must never append into the successor's buffer */
            if (controller !== myController || fellBack) return;
            appender.push(chunk.value.subarray(off, Math.min(off + 262144, chunk.value.length)));
          }
        }
      }

      /* the stretch every track has buffered: tracks fill at slightly different
         offsets, so only the overlap is actually playable */
      function playableOverlap() {
        let lo = -Infinity, hi = Infinity;
        let anyTrack = false;
        for (const sb of [vBuf, aBuf]) {
          if (!sb) continue; /* single-track streams have no audio buffer */
          if (!sb.buffered.length) return null;
          anyTrack = true;
          const i = sb.buffered.length - 1;
          lo = Math.max(lo, sb.buffered.start(i));
          hi = Math.min(hi, sb.buffered.end(i));
        }
        /* no buffers yet (or all tracks pruned): nothing is playable */
        return anyTrack && lo <= hi ? [lo, hi] : null;
      }

      /* true when every track has a buffered range containing target */
      function covered(target) {
        const o = playableOverlap();
        return !!o && target >= o[0] && target <= o[1];
      }

      let restarting = false;
      let lastRestartAt = 0;
      let lastRestartTarget = -1;
      /* where the viewer wants to be: attaching a new source parks the element
         at 0, so coverage checks cannot trust video.currentTime mid-restart */
      let desiredSec = 0;

      async function startPlayback(startSec) {
        if (fellBack) return;
        if (controller) controller.abort();
        const myController = new AbortController();
        controller = myController;
        restarting = true;
        lastRestartAt = Date.now();
        lastRestartTarget = Math.floor(startSec);
        desiredSec = Math.floor(startSec);
        const wasPlaying = !video.paused;

        /* a fresh MediaSource per restart: WebM appends must begin with the
           container header, which only a new SourceBuffer accepts */
        if (janitorTimer) { clearInterval(janitorTimer); janitorTimer = null; }
        mediaSource = new MediaSource();
        if (objectUrl) URL.revokeObjectURL(objectUrl);
        objectUrl = URL.createObjectURL(mediaSource);
        video.src = objectUrl;

        await new Promise((resolve, reject) => {
          mediaSource.addEventListener("sourceopen", resolve, { once: true });
          mediaSource.addEventListener("sourceclose", () => reject(new Error("closed before open")), { once: true });
        }).catch(() => { restarting = false; return; });
        if (controller !== myController || fellBack) { restarting = false; return; }

        try {
          vBuf = mediaSource.addSourceBuffer('video/webm; codecs="vp9"');
          aBuf = tracks.length > 1 ? mediaSource.addSourceBuffer('video/webm; codecs="opus"') : null;
        } catch (e) {
          nativeFallback("addSourceBuffer threw: " + e.message);
          return;
        }
        if (duration > 0) mediaSource.duration = duration;

        /* keep quota usage bounded by pruning behind the playhead */
        janitorTimer = setInterval(() => {
          if (fellBack || controller !== myController) return;
          const cutoff = video.currentTime - 8;
          [vBuf, aBuf].forEach((sb) => {
            if (!sb || sb.updating || !sb.buffered.length) return;
            if (sb.buffered.start(0) < cutoff) {
              try { sb.remove(0, cutoff); } catch (e) { /* racing update */ }
            }
          });
        }, 3000);

        const runs = tracks.map((t, i) =>
          streamTrack(t, myController, startSec, i === 0 ? vBuf : aBuf, makeAppender(i === 0 ? vBuf : aBuf)));

        if (startSec > 0) {
          const deadline = Date.now() + 20000;
          while (Date.now() < deadline && controller === myController && !fellBack) {
            const o = playableOverlap();
            if (o && o[1] >= startSec) {
              /* nearest keyframe when the cluster boundary lands past the target */
              try { video.currentTime = Math.max(startSec, o[0]); } catch (e) {}
              break;
            }
            await new Promise((resolve) => setTimeout(resolve, 250));
          }
        }
        restarting = false;
        if (controller === myController && !fellBack && wasPlaying) {
          try { video.play(); } catch (e) {}
        }

        await Promise.allSettled(runs);
        if (controller === myController && !fellBack && !progressed) {
          nativeFallback("track streams ended without data");
        }
      }

      /* any seek landing outside every buffered range needs a restart at the
         target; Chromium's seeking event covers both directions, and the
         interval is a safety net for seeks that fire no event */
      /* the source swap parks the element at 0 while buffers fill around the
         target; put the playhead back as soon as data covers it */
      function alignPlayhead() {
        const o = playableOverlap();
        if (!o) return;
        const want = Math.min(Math.max(desiredSec, o[0]), o[1]);
        try { video.currentTime = want; } catch (e) { /* not seekable yet */ }
      }

      function ensureCovered(target) {
        if (fellBack || restarting) return;
        if (covered(target)) return;
        /* throttle retries for the same neighbourhood so a stalled restart
           cannot storm: give the running stream time to fill the gap */
        const t = Math.floor(target);
        if (Date.now() - lastRestartAt < 10000 && Math.abs(lastRestartTarget - t) <= 20) return;
        status.textContent = "Buffering from " + t + "s\u2026";
        startPlayback(t).then(() => { status.textContent = ""; });
      }

      video.addEventListener("seeking", () => {
        if (fellBack || restarting) return;
        const o = playableOverlap();
        /* a reset to 0 while data sits further in is the reload quirk, not a seek */
        if (video.currentTime === 0 && o && o[0] > 1) return;
        desiredSec = Math.floor(video.currentTime);
        ensureCovered(desiredSec);
      });

      coverInterval = setInterval(() => {
        if (fellBack || restarting) return;
        if (covered(video.currentTime)) { status.textContent = ""; return; } /* playhead is on data: let it run */
        if (!covered(desiredSec)) { ensureCovered(desiredSec); return; }
        alignPlayhead();                          /* parked at 0 while data covers the target */
      }, 1000);

      /* if nothing ever arrives (YouTube throttling, expired signature), fall back */
      fallbackTimeout = setTimeout(() => {
        if (!fellBack && !progressed) nativeFallback("no track delivered data");
      }, 12000);

      startPlayback(0);
    }
  }

  customElements.define("youpipe-player", YoupipePlayer);
})();
