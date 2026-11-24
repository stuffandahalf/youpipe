/* youpipe MSE player: streams fragmented media from ffmpeg and restarts the pipe at
   the seek position when the user scrubs beyond what has already been buffered.
   VP9 streams arrive as two single-track WebM pipes (video + audio) fed into separate
   SourceBuffers - the same shape as YouTube's DASH feeds - because Chromium's WebM
   cluster parser rejects ffmpeg's muxed VP9+opus output. If the server has a complete
   muxed file, it is handed to the native <video> element instead. */
(function () {
  const video = document.getElementById("player");
  if (!video || typeof MediaSource === "undefined" || !video.dataset.streamUrl) return;

  const streamUrl = video.dataset.streamUrl;
  const duration = parseFloat(video.dataset.duration) || 0;
  const codecs = video.dataset.codecs || "avc1.42E01E,mp4a.40.2";
  /* VP9 streams are piped as WebM: Firefox-side browsers accept VP9 only in the
     WebM container, while Chromium accepts both */
  const isWebm = /vp[89]/.test(codecs);
  /* the dataset codecs string is "<video-codec>,opus" for WebM streams */
  const videoCodec = isWebm ? codecs.split(",")[0].trim() : codecs;

  let mediaSource = null;
  let sourceBuffer = null; /* MP4: the one muxed buffer; WebM: the video track */
  let audioBuffer = null; /* WebM: the audio track */
  let controller = null; // aborts the current ffmpeg pipes on scrub

  /* hx-boost swaps players without unloading the page, so a previous player's
     fetch would keep its ffmpeg downloading forever. Abort it when this script
     re-runs (new video) or when htmx removes the player element (navigation to
     a channel/search page). */
  if (window.__youpipeAbort) window.__youpipeAbort();
  window.__youpipeAbort = () => { if (controller) controller.abort(); };

  if (!window.__youpipeHooks) {
    window.__youpipeHooks = true;
    document.body.addEventListener("htmx:beforeSwap", (e) => {
      const player = document.getElementById("player");
      if (player && (e.target === player || e.target.contains(player))) {
        window.__youpipeAbort();
      }
    });
    /* full-page navigation (e.g. the quality form's GET) unloads the document:
       abort immediately instead of waiting for Chromium to GC the MediaSource */
    window.addEventListener("pagehide", () => window.__youpipeAbort());
  }

  let fellBack = false;

  function nativeFallback(reason) {
    if (fellBack) return;
    fellBack = true;
    if (controller) controller.abort();
    hideStatus();
    sourceBuffer = null; // stop the MSE seek handler from firing on the native element
    audioBuffer = null;
    /* swapping src away from the MediaSource blob resets playback state, so
       restore it if the user had already started playing */
    const wasPlaying = !video.paused;
    /* ?start=0 routes to the fragmented muxed pipe fed by the parallel downloader,
       which is the only fetch path YouTube's edge does not intermittently 403;
       browsers play the muxed VP9+opus WebM natively straight off the chunked
       pipe even where MSE rejects it. The position restarts from 0 because the
       pipe offers no seek index - playback beats position here. Once a full run
       completes and is cached, the same URL serves the real file with Range
       support for full seeking */
    video.src = streamUrl + "&start=0";
    video.currentTime = 0;
    /* a live pipe reports no duration, so the scrub bar would show an unbounded
       track with nothing to reach for; tell the element the real length so the
       timeline reflects the full video even before the run is cached */
    if (duration > 0) {
      try { video.duration = duration; } catch (e) { /* live sources may refuse */ }
    }
    if (wasPlaying) video.play();
    console.log("youpipe: native fallback (" + reason + ")");
  }

  /* the ftyp+moov init atoms only need to be appended once; restarted runs skip them */
  let initSent = false;

  /* overlay telling the user the pipe is being re-fetched after a scrub */
  let statusEl = null;

  function fmtTime(sec) {
    const m = Math.floor(sec / 60);
    const s = Math.floor(sec % 60);
    return m + ":" + String(s).padStart(2, "0");
  }

  function showStatus(text) {
    if (!statusEl) {
      const container = document.getElementById("player-container");
      if (!container) return;
      statusEl = document.createElement("div");
      statusEl.id = "player-status";
      statusEl.style.cssText = "position:absolute;left:12px;bottom:12px;padding:6px 10px;" +
        "background:rgba(0,0,0,.8);color:#fff;font-size:14px;border-radius:6px;z-index:10;display:none";
      container.style.position = "relative";
      container.appendChild(statusEl);
    }
    statusEl.textContent = text;
    statusEl.style.display = "block";
  }

  function hideStatus() {
    if (statusEl) statusEl.style.display = "none";
  }

  /* per-buffer append queue: a SourceBuffer only accepts one append at a time.
     hold()/release() suspend appending around timestampOffset changes, whose
     InvalidStateError otherwise races against the updateend-triggered next append.
     bytes() reports queued-but-not-yet-appended data: the parallel feed outruns
     playback, and sb.buffered only lags behind until appends are parsed, so the
     drain needs the queue depth to gate backpressure correctly */
  function makeAppender(sb, name) {
    const q = [];
    let queuedBytes = 0;
    let held = false;
    function flush() {
      if (held || !sb || sb.updating || q.length === 0) return;
      const segment = q.shift();
      queuedBytes -= segment.length;
      const append = sb.append || sb.appendBuffer;
      try {
        const pending = append.call(sb, segment);
        if (pending && pending.catch) {
          pending.catch((e) => console.error("[" + name + "] MSE append async failed: " + e.message +
            " bend=" + (sb.buffered.length ? sb.buffered.end(sb.buffered.length - 1).toFixed(1) : "none")));
        }
      } catch (e) {
        /* Chromium's SourceBuffer quota counts every appended byte and never
           frees played-out data on its own: a long video eventually fills it,
           every append throws, the queue silently drops segments, and playback
           freezes when the playhead catches up to the buffer end. Free the
           played range and retry the segment instead of discarding it */
        if (e.name === "QuotaExceededError") {
          q.unshift(segment);
          queuedBytes += segment.length;
          held = true;
          const cutoff = video.currentTime - 5;
          if (sb.buffered.length && sb.buffered.start(0) < cutoff) {
            try {
              sb.remove(0, cutoff);
              sb.addEventListener("updateend", () => { held = false; flush(); }, { once: true });
              return;
            } catch (_e) { /* remove raced an update; retry shortly */ }
          }
          setTimeout(() => { held = false; flush(); }, 1000);
          return;
        }
        const bend = sb.buffered.length ? sb.buffered.end(sb.buffered.length - 1).toFixed(1) : "none";
        console.error("[" + name + "] MSE append failed (" + segment.length + " bytes): " + e.message +
          " bend=" + bend + " t=" + video.currentTime.toFixed(1));
      }
      sb.addEventListener("updateend", flush, { once: true });
    }
    return {
      push(segment) { queuedBytes += segment.length; q.push(segment); flush(); },
      bytes() { return queuedBytes; },
      flush,
      reset() { q.length = 0; queuedBytes = 0; },
      hold() { held = true; },
      release() { held = false; flush(); },
    };
  }

  /* queue for the MP4 path's single muxed buffer */
  const queue = [];
  let queueHeld = false;
  function enqueue(segment) {
    queue.push(segment);
    flushQueue();
  }

  function flushQueue() {
    if (queueHeld || !sourceBuffer || sourceBuffer.updating || queue.length === 0) return;
    const segment = queue.shift();
    const append = sourceBuffer.append || sourceBuffer.appendBuffer;
    try {
      append.call(sourceBuffer, segment);
    } catch (e) {
      if (e.name === "QuotaExceededError") {
        queue.unshift(segment);
        queueHeld = true;
        const cutoff = video.currentTime - 5;
        if (sourceBuffer.buffered.length && sourceBuffer.buffered.start(0) < cutoff) {
          try {
            sourceBuffer.remove(0, cutoff);
            sourceBuffer.addEventListener("updateend", () => { queueHeld = false; flushQueue(); }, { once: true });
            return;
          } catch (_e) { /* remove raced an update; retry shortly */ }
        }
        setTimeout(() => { queueHeld = false; flushQueue(); }, 1000);
        return;
      }
      console.error("MSE append failed (" + segment.length + " bytes): " + e.message);
    }
    sourceBuffer.addEventListener("updateend", flushQueue, { once: true });
  }

  /* resolves once a SourceBuffer has finished its in-flight append; timestampOffset
     and appendBuffer both require an idle buffer */
  function idle(sb) {
    if (!sb || !sb.updating) return Promise.resolve();
    return new Promise((resolve) => sb.addEventListener("updateend", resolve, { once: true }));
  }

  function readUint32(buf, at) {
    return (buf[at] << 24) | (buf[at + 1] << 16) | (buf[at + 2] << 8) | buf[at + 3];
  }

  function readUint64(buf, at) {
    return readUint32(buf, at) * 4294967296 + readUint32(buf, at + 4);
  }

  function concat(a, b) {
    if (!a) return b;
    const out = new Uint8Array(a.length + b.length);
    out.set(a);
    out.set(b, a.length);
    return out;
  }

  /* EBML wire-length of an ID or size from its first byte */
  function ebmlLen(b) {
    for (let i = 0; i < 8; i++) {
      if (b & (0x80 >> i)) return i + 1;
    }
    return 8;
  }

  /* WebM appends must end at cluster boundaries: Chromium's SourceBuffer stays in
     its "parsing media segment" state until a whole cluster arrives, which blocks
     timestampOffset changes on seek restarts, and segment-aligned appends are what
     real DASH players produce. Walk the EBML stream flatly - skipping every element
     wholesale except Clusters, whose completion marks an emit point. The restarted
     runs' fresh headers are skipped too: the buffer already has its init segment,
     and continuing it with bare clusters is exactly how DASH players append. */
  function makeAligner(appender) {
    let buf = null; /* unemitted bytes */
    let pos = 0; /* parse cursor within buf */
    /* states: top-level elements, inside Segment's children, or skipping one
       element's content (a Cluster skip ends in an emit) */
    let state = "top";
    let skip = 0;
    const SEGMENT = 0x18538067;
    const CLUSTER = 0x1f43b675;

    function readHeader(at) {
      /* returns {id, len, size} or null when more bytes are needed */
      if (at + 2 > buf.length) return null;
      const n = ebmlLen(buf[at]);
      if (at + n > buf.length) return null;
      let id = 0;
      for (let i = 0; i < n; i++) id = id * 256 + buf[at + i];
      if (at + n + 1 > buf.length) return null;
      const sn = ebmlLen(buf[at + n]);
      if (at + n + sn > buf.length) return null;
      let size = buf[at + n] & ((1 << (8 - sn)) - 1);
      for (let i = 1; i < sn; i++) size = size * 256 + buf[at + n + i];
      /* an all-ones payload marks an element of unknown size (e.g. Segment) */
      const unknown = size === Math.pow(2, 8 * sn - 7) - 1;
      return { id, len: n + sn, size: unknown ? Infinity : size };
    }

    function emitThrough(end) {
      appender.push(buf.slice(0, end));
      buf = buf.slice(end);
      pos -= end;
    }

    function process() {
      let guard = 0;
      while (guard++ < 1000000) {
        if (state === "skipTop" || state === "skipSeg" || state === "skipCluster") {
          const take = Math.min(buf.length - pos, skip);
          pos += take;
          skip -= take;
          if (skip > 0) return; /* more of this element to come */
          if (state === "skipCluster") {
            /* a completed Cluster is a complete media segment: cut here */
            emitThrough(pos);
            state = "inSegment";
          } else {
            state = (state === "skipTop") ? "top" : "inSegment";
          }
          continue;
        }
        const head = readHeader(pos);
        if (!head) return; /* wait for more bytes */
        pos += head.len;
        if (state === "top") {
          if (head.id === SEGMENT) {
            /* the pipe writes an unknown-size Segment: parse children to EOF */
            state = "inSegment";
          } else if (head.size === Infinity) {
            return; /* unexpected at top level */
          } else {
            skip = head.size;
            state = "skipTop";
          }
          continue;
        }
        /* inside Segment: only Clusters matter, everything else rides along */
        if (head.size === Infinity) return; /* cannot align unknown-size elements */
        skip = head.size;
        state = (head.id === CLUSTER) ? "skipCluster" : "skipSeg";
      }
    }

    return {
      push(chunk) {
        buf = concat(buf, chunk);
        process();
      },
      /* the stream tail after the last full cluster (e.g. Cues) is appended as-is */
      flush() {
        if (buf && pos < buf.length) {
          appender.push(buf.slice(pos));
        }
        buf = null;
      },
    };
  }

  let videoAppender = null;
  let audioAppender = null;
  let videoAligner = null;
  let audioAligner = null;

  /* place a restarted run on the timeline. timestampOffset cannot change while an
     append is parsing, and the appender's updateend-triggered next append races
     the assignment (InvalidStateError), so hold the appender, wait out any
     in-flight append, then set the offset before releasing */
  async function setOffset(sb, appender, startSec) {
    appender.hold();
    try {
      for (let attempt = 0; attempt < 10; attempt++) {
        try {
          await idle(sb);
          sb.timestampOffset = startSec;
          return true;
        } catch (e) {
          /* another append slipped in between the event and the assignment:
             give it a moment and try again */
          await new Promise((resolve) => setTimeout(resolve, 200));
        }
      }
      return false;
    } finally {
      appender.release();
    }
  }

  async function startStreamTracks(startSec) {
    if (controller) controller.abort();
    videoAligner = makeAligner(videoAppender);
    audioAligner = makeAligner(audioAppender);
    const myController = new AbortController();
    controller = myController;

    /* a newer scrub may have replaced this run while we waited */
    if (controller !== myController) return;
    if (!(await setOffset(sourceBuffer, videoAppender, startSec)) ||
        !(await setOffset(audioBuffer, audioAppender, startSec))) {
      nativeFallback("could not position the restarted stream");
      return;
    }

    let rv;
    try {
      rv = await fetch(streamUrl + "&track=v&start=" + startSec, { signal: myController.signal });
    } catch (e) {
      if (controller !== myController) return; // superseded by a scrub
      nativeFallback("video pipe failed (" + (e && e.name) + ")");
      return;
    }
    if (controller !== myController) return;
    if (!rv.ok) {
      nativeFallback("video pipe failed (" + rv.status + ")");
      return;
    }

    if (startSec > 0) showStatus("Buffering from " + fmtTime(startSec) + "\u2026");

    /* feed the aligner in bounded pieces: a fast pipe can coalesce a whole
       response into one huge read, which would bypass the per-piece drain and
       let the aligner emit dozens of clusters in one uncontrolled burst */
    const PIECE = 262144;
    let videoProgressed = false;
    let audioProgressed = false;
    /* a feed that stalls on YouTube writes no bytes at all; the reader then pends
       with neither data nor an end of stream, which would freeze the element at
       HAVE_NOTHING forever - fall back instead */
    setTimeout(() => {
      if (controller === myController && !videoProgressed) {
        nativeFallback("video pipe stalled before first data");
      }
    }, 8000);
    /* the first byte is only the WebM header: a restart may deliver that instantly
       then spend minutes on the pre-roll (video seeks the URL on a single throttled
       connection) or stall entirely, leaving the element frozen at ready=1 with no
       playable data and every first-byte watchdog already cleared. For a seek, require
       the video buffer to actually cover the target, not just to have produced bytes */
    if (startSec > 0) {
      setTimeout(() => {
        if (controller !== myController) return;
        const b = sourceBuffer && sourceBuffer.buffered;
        if (!b || !b.length || b.end(b.length - 1) < startSec) {
          nativeFallback("restarted stream cannot reach " + fmtTime(startSec));
        }
      }, 12000);
    }
    const vLoop = (async () => {
      const reader = rv.body.getReader();
      let reads = 0;
      while (true) {
        let chunk;
        try {
          chunk = await reader.read();
        } catch (e) {
          return; // aborted by a scrub or the fallback
        }
        if (chunk.done) break;
        if (reads++ === 0) videoProgressed = true;
        for (let off = 0; off < chunk.value.length; off += PIECE) {
          await drain(sourceBuffer, myController, videoAppender);
          /* drain returns as soon as a newer run supersedes this one; a stale
             chunk pushed past that point would contaminate the new run's freshly
             created aligner with mid-stream data, corrupting its cluster parse */
          if (controller !== myController) return;
          videoAligner.push(chunk.value.subarray(off, Math.min(off + PIECE, chunk.value.length)));
        }
      }
      videoAligner.flush();
    })();

    /* request audio only after the video pump is already consuming: two
       concurrent streaming fetches stall each other (one body never delivers
       any data, reproduced without MSE), while sequential ones both flow */
    let ra;
    try {
      ra = await fetch(streamUrl + "&track=a&start=" + startSec, { signal: myController.signal });
    } catch (e) {
      if (controller !== myController) return; // superseded by a scrub
      nativeFallback("audio pipe failed (" + (e && e.name) + ")");
      return;
    }
    if (controller !== myController) return;
    if (!ra.ok) {
      nativeFallback("audio pipe failed (" + ra.status + ")");
      return;
    }
    setTimeout(() => {
      if (controller === myController && !audioProgressed) {
        nativeFallback("audio pipe stalled before first data");
      }
    }, 8000);
    const aLoop = (async () => {
      const reader = ra.body.getReader();
      let first = true;
      while (true) {
        let chunk;
        try {
          chunk = await reader.read();
        } catch (e) {
          return; // aborted by a scrub or the fallback
        }
        if (chunk.done) break;
        if (first) { first = false; audioProgressed = true; }
        for (let off = 0; off < chunk.value.length; off += PIECE) {
          await drain(audioBuffer, myController, audioAppender);
          /* same supersede guard as the video loop: a stale chunk must not reach
             the new run's fresh audio aligner */
          if (controller !== myController) return;
          audioAligner.push(chunk.value.subarray(off, Math.min(off + PIECE, chunk.value.length)));
        }
      }
      audioAligner.flush();
    })();
    await Promise.allSettled([vLoop, aLoop]);
    /* a feed that stalled on YouTube produces an empty stream: fall back to the
       native muxed pipe instead of sitting ready-less forever */
    if (controller === myController && sourceBuffer && sourceBuffer.buffered.length === 0) {
      nativeFallback("track pipes delivered no data");
    }
  }

  /* the parallel feed outruns realtime playback by far, and Chromium cannot evict
     unplayed data, so without backpressure the SourceBuffer quota fills up and
     appendBuffer starts failing. sb.buffered lags the pushed data by the appender's
     queue and the in-flight append, so gate on the queue depth too */
  async function drain(sb, myController, appender) {
    while (controller === myController && sb) {
      const ahead = sb.buffered.length ?
        sb.buffered.end(sb.buffered.length - 1) - video.currentTime : 0;
      const pending = appender ? appender.bytes() : 0;
      /* a frozen playhead (the other track still missing, or a paused element)
         must not deadlock the feed: relax the cap while the element cannot
         consume, tightening again once playback actually advances */
      const cap = (video.paused || video.readyState < 2) ? 45 : 12;
      if (ahead < cap && pending < 1048576) return;
      /* the append chain is updateend-triggered; a lost event would strand the
         queue forever, so re-kick flush on every wait */
      if (appender) appender.flush();
      await new Promise((resolve) => setTimeout(resolve, 50));
    }
  }

  async function startStream(startSec) {
    if (isWebm) return startStreamTracks(startSec);

    if (controller) controller.abort();
    queue.length = 0;
    const myController = new AbortController();
    controller = myController;

    /* ffmpeg rebases every restarted run's fragment timestamps to 0, so the
       SourceBuffer must place them on the timeline at the seek position. But
       timestampOffset cannot be changed while an append is still parsing, and
       the queue's updateend-triggered next append races the assignment, so
       hold the queue around it */
    if (sourceBuffer && sourceBuffer.updating) {
      await new Promise((resolve) =>
        sourceBuffer.addEventListener("updateend", resolve, { once: true }));
    }
    /* a newer scrub may have replaced this run while we waited */
    if (controller !== myController) return;
    if (sourceBuffer) {
      queueHeld = true;
      try {
        sourceBuffer.timestampOffset = startSec;
      } finally {
        queueHeld = false;
      }
    }

    let response;
    try {
      response = await fetch(streamUrl + "&start=" + startSec, { signal: myController.signal });
    } catch (e) {
      hideStatus();
      return;
    }

    /* the server served a complete muxed file instead of a pipe */
    if (response.headers.get("Content-Length")) {
      controller = null;
      nativeFallback("server served a complete file");
      return;
    }

    if (startSec > 0) showStatus("Buffering from " + fmtTime(startSec) + "\u2026");

    const reader = response.body.getReader();
    let pending = new Uint8Array();
    /* group = atoms of the current media fragment collected so far:
       ftyp+moov ride with the first fragment, then moof+mdat pairs */
    let group = null;

    while (true) {
      let chunk;
      try {
        chunk = await reader.read();
      } catch (e) {
        return; // aborted by a scrub
      }
      if (chunk.done) break;

      const merged = new Uint8Array(pending.length + chunk.value.length);
      merged.set(pending);
      merged.set(chunk.value, pending.length);
      pending = merged;

      /* consume whole atoms from the front of the buffer */
      let pos = 0;
      while (pos + 8 <= pending.length) {
        let size = readUint32(pending, pos);
        let headerSize = 8;
        const type = String.fromCharCode(pending[pos + 4], pending[pos + 5], pending[pos + 6], pending[pos + 7]);
        if (size === 1) {
          if (pos + 16 > pending.length) break;
          size = Number(readUint64(pending, pos + 8));
          headerSize = 16;
        }
        if (size < headerSize) break;
        const end = pos + size;
        if (end > pending.length) break; // atom not fully buffered yet

        const atom = pending.slice(pos, end);
        if (type === "ftyp" || type === "moov") {
          /* the empty moov header rides with the very first append */
          if (!initSent) group = concat(group, atom);
        } else if (type === "moof") {
          if (group) {
            enqueue(group);
            initSent = true;
          }
          group = atom;
        } else if (type === "mdat") {
          group = concat(group, atom);
        } else if (group) {
          enqueue(group);
          group = null;
        }
        pos = end;
      }
      pending = pending.slice(pos);
    }

    if (group) enqueue(group);
  }

  /* takes a TimeRanges object (a SourceBuffer's or the element's own buffered) */
  function covers(buffered, target) {
    for (let i = 0; i < buffered.length; i++) {
      if (target >= buffered.start(i) && target <= buffered.end(i)) return true;
    }
    return false;
  }

  /* the last position a restart was requested at: the position watcher below must
     not double-fire while a restart's data is still in flight */
  let lastRestart = 0;

  video.addEventListener("seeking", () => {
    if (!sourceBuffer) return;
    const target = video.currentTime;

    /* seek inside already-appended data: the browser handles it itself. WebM needs
       both track buffers to cover the target or audio would drop out */
    if (isWebm ? (covers(sourceBuffer.buffered, target) && covers(audioBuffer.buffered, target)) : covers(sourceBuffer.buffered, target)) return;

    /* beyond the pipe: kill the current ffmpeg run and restart it at the seek time */
    lastRestart = Date.now();
    startStream(Math.max(0, Math.floor(target)));
  });

  /* a seek issued while the element sits at HAVE_NOTHING (scrubbing before any
     data arrives) fires no seeking event at all: the position is applied as the
     default playback position and the restart never happens. Watch for uncovered
     position movements and restart the pipes there too */
  let watchedPosition = 0;
  setInterval(() => {
    if (!sourceBuffer) return;
    const pos = video.currentTime;
    if (pos === watchedPosition) return;
    watchedPosition = pos;
    if (pos < 0.5) return;
    if (Date.now() - lastRestart < 4000) return;
    if (isWebm ? (covers(sourceBuffer.buffered, pos) && covers(audioBuffer.buffered, pos)) : covers(sourceBuffer.buffered, pos)) return;
    lastRestart = Date.now();
    startStream(Math.max(0, Math.floor(pos)));
  }, 500);

  /* native (non-MSE) playback: the live muxed pipe carries no seek index, so a
     scrub beyond buffered data would stall the element. Restart the pipe at the
     new position instead; ffmpeg rebases its timestamps to 0, which matches the
     element position the src swap resets to */
  video.addEventListener("seeking", () => {
    if (sourceBuffer) return; // MSE handles its own seeks
    const target = video.currentTime;
    if (covers(video.buffered, target)) return;
    video.src = streamUrl + "&start=" + Math.max(0, Math.floor(target));
    video.currentTime = 0;
    video.play();
  });

  mediaSource = new MediaSource();
  video.src = URL.createObjectURL(mediaSource);
  /* the overlay stays up while a restarted pipe is warming up, and drops as soon
     as the element can actually play again */
  video.addEventListener("canplay", hideStatus);

  /* some Firefox-based browsers demux WebM appends fine (buffered ranges grow) but
     stall the playback clock at the first frame. If that happens, hand the pipe to
     the native progressive path, which these browsers handle correctly */
  function startWatchdog() {
    if (watchdog || !sourceBuffer) return;
    watchdog = setTimeout(() => {
      watchdog = null;
      if (!sourceBuffer || video.currentTime >= 0.5) return;
      if (!video.paused && sourceBuffer.buffered.length > 0 &&
          sourceBuffer.buffered.end(0) > 10) {
        nativeFallback("clock stalled while buffered data grew");
      }
    }, 6000);
  }
  let watchdog = null;
  video.addEventListener("play", startWatchdog);

  /* Chromium can fire sourceopen more than once for the same MediaSource; a second
          addSourceBuffer would hit the buffer quota and wrongly trigger the fallback */
  let mseInitialized = false;
  mediaSource.addEventListener("sourceopen", () => {
    if (mseInitialized) return;
    mseInitialized = true;
    try {
      if (isWebm) {
        /* separate buffers per track, like YouTube's DASH feeds: Chromium's WebM
           cluster parser compares block timecodes across all tracks, so muxed
           VP9+opus output can never parse, while single-track streams do */
        sourceBuffer = mediaSource.addSourceBuffer('video/webm; codecs="' + videoCodec + '"');
        audioBuffer = mediaSource.addSourceBuffer('video/webm; codecs="opus"');
        videoAppender = makeAppender(sourceBuffer, "video");
        audioAppender = makeAppender(audioBuffer, "audio");
      } else {
        sourceBuffer = mediaSource.addSourceBuffer("video/mp4" + '; codecs="' + codecs + '"');
      }
    } catch (e) {
      /* codec not supported through MSE on this browser: fall back to the muxed file */
      nativeFallback("addSourceBuffer threw: " + e.message);
      return;
    }
    if (duration > 0) mediaSource.duration = duration;
    /* Chromium's SourceBuffer quota counts every appended byte and never frees
       played-out data, so a long video eventually fills the buffer and every
       append fails. Prune behind the playhead like YouTube's player does: the
       quota stays bounded no matter how long the video runs */
    setInterval(() => {
      if (fellBack) return;
      const cutoff = video.currentTime - 8;
      [sourceBuffer, audioBuffer].forEach((sb) => {
        if (!sb || sb.updating || !sb.buffered.length) return;
        if (sb.buffered.start(0) < cutoff) {
          try {
            sb.remove(0, cutoff);
          } catch (e) { /* invalid range or racing update: skip this tick */ }
        }
      });
    }, 3000);
    startStream(0);
  });

  mediaSource.addEventListener("sourceclose", () => {
    if (controller) controller.abort();
  });
})();
