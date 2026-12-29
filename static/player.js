/* Hybrid split-stream playback. /api/manifest describes the video-only and audio-only
 * tracks, Shaka merges them in the browser, and every segment is fetched through
 * /api/stream because a browser cannot range-request googlevideo.com cross-origin.
 * Falls back to a direct progressive URL when Shaka is unavailable or the manifest
 * fails to load. */

let player = null;
let playerVideo = null;
let playerManifest = null;

function playbackState(videoEl) {
  const buffered = [];
  for (let i = 0; i < videoEl.buffered.length; i++) {
    buffered.push({
      start: videoEl.buffered.start(i),
      end: videoEl.buffered.end(i)
    });
  }

  return {
    currentTime: videoEl.currentTime,
    duration: videoEl.duration,
    readyState: videoEl.readyState,
    networkState: videoEl.networkState,
    seeking: videoEl.seeking,
    buffered: buffered
  };
}

function logPlaybackEvent(videoEl, eventName, event) {
  const state = playbackState(videoEl);
  if (event) state.event = event;
  console.log(eventName + ":", state);
}

const FORBIDDEN_PLAYBACK_MESSAGE = "YouTube refused the playback request (403). The server may be temporarily blocked by YouTube. Please try again later.";
const INTERRUPTED_PLAYBACK_MESSAGE = "Playback was interrupted. YouTube may be temporarily blocking the server. Please try again later.";

function showPlaybackError(container, message) {
  const errorEl = container.querySelector("#player-error");
  const messageEl = container.querySelector("#player-error-message");
  if (!errorEl || !messageEl) return;
  messageEl.textContent = message;
  errorEl.hidden = false;
}

function clearPlaybackError(container) {
  const errorEl = container.querySelector("#player-error");
  if (errorEl) errorEl.hidden = true;
}

function isForbiddenShakaError(err) {
  const detail = err && err.detail;
  if (!detail) return false;
  const status = detail.httpResponseCode || (detail.data && detail.data[1]);
  return Number(status) === 403;
}

function destroyShakaPlayer(shakaPlayer) {
  if (player === shakaPlayer) {
    player = null;
    playerVideo = null;
    playerManifest = null;
  }
  const destruction = shakaPlayer.destroy();
  if (destruction && destruction.catch) {
    destruction.catch(function (err) {
      console.error("Failed to destroy Shaka player:", err);
    });
  }
}

function handleForbiddenPlayback(container, videoEl, shakaPlayer) {
  if (player !== shakaPlayer) return;
  videoEl.pause();
  destroyShakaPlayer(shakaPlayer);
  showPlaybackError(container, FORBIDDEN_PLAYBACK_MESSAGE);
}

function handlePlaybackFailure(container, videoEl, shakaPlayer, fallback) {
  if (player !== shakaPlayer) return;
  destroyShakaPlayer(shakaPlayer);
  const cleanVideoEl = rebuildVideoElement(videoEl);
  useNativeFallback(container, cleanVideoEl, fallback);
}

function useNativeFallback(container, videoEl, fallback) {
  videoEl.preload = "metadata";
  const mux = container.dataset.muxUrl;
  let attemptedMux = !fallback || fallback === mux;

  function onError() {
    if (mux && !attemptedMux) {
      attemptedMux = true;
      videoEl.src = mux;
      videoEl.load();
      return;
    }
    videoEl.removeEventListener("error", onError);
    console.error("Video error:", videoEl.error, playbackState(videoEl));
    videoEl.pause();
    showPlaybackError(container, INTERRUPTED_PLAYBACK_MESSAGE);
  }

  videoEl.addEventListener("error", onError);
  const source = fallback || mux;
  if (source) {
    videoEl.src = source;
    videoEl.load();
  } else {
    videoEl.removeEventListener("error", onError);
    showPlaybackError(container, INTERRUPTED_PLAYBACK_MESSAGE);
  }
}

function rebuildVideoElement(videoEl) {
  const cleanVideoEl = videoEl.cloneNode(false);
  cleanVideoEl.removeAttribute("src");
  cleanVideoEl.preload = "metadata";
  videoEl.pause();
  videoEl.replaceWith(cleanVideoEl);
  return cleanVideoEl;
}

function initPlayer() {
  const container = document.getElementById("player-container");
  if (!container) {
    if (player) destroyShakaPlayer(player);
    return;
  }

  let videoEl = document.getElementById("player");
  const manifest = container.dataset.manifest;
  const fallback = container.dataset.fallback;
  if (!videoEl) {
    if (player) destroyShakaPlayer(player);
    return;
  }

  if (player && playerVideo === videoEl && playerManifest === manifest) return;
  if (player) destroyShakaPlayer(player);

  videoEl = rebuildVideoElement(videoEl);
  clearPlaybackError(container);

  const retryEl = container.querySelector("#player-retry");
  if (retryEl) {
    retryEl.onclick = function () {
      clearPlaybackError(container);
      initPlayer();
    };
  }

  const hasMse = Boolean(window.MediaSource || window.ManagedMediaSource);
  if (!window.shaka || !shaka.Player.isBrowserSupported() || !hasMse || !manifest) {
    useNativeFallback(container, videoEl, fallback);
    return;
  }

  ["seeking", "seeked", "waiting", "stalled"].forEach(function (eventName) {
    videoEl.addEventListener(eventName, function () {
      logPlaybackEvent(videoEl, "Video " + eventName);
    });
  });

  videoEl.addEventListener("error", function () {
    console.error("Video error:", videoEl.error, playbackState(videoEl));
  });

  shaka.polyfill.installAll();
  const shakaPlayer = new shaka.Player();
  player = shakaPlayer;
  playerVideo = videoEl;
  playerManifest = manifest;

  shakaPlayer.addEventListener("error", function (err) {
    const detail = (err && err.detail) || {};
    console.error("Shaka error:", {
      code: detail.code,
      category: detail.category,
      severity: detail.severity,
      data: detail.data
    }, err, playbackState(videoEl));
    if (isForbiddenShakaError(err)) {
      handleForbiddenPlayback(container, videoEl, shakaPlayer);
    } else if (detail.severity === 2) {
      handlePlaybackFailure(container, videoEl, shakaPlayer, fallback);
    }
  });

  ["loading", "loaded", "unloading", "streaming", "buffering", "onstatechange"].forEach(function (eventName) {
    shakaPlayer.addEventListener(eventName, function (event) {
      logPlaybackEvent(videoEl, "Shaka " + eventName, event);
    });
  });

  shakaPlayer.addEventListener("adaptation", function (event) {
    logPlaybackEvent(videoEl, "Shaka adaptation", {
      oldTrack: event.oldTrack ? event.oldTrack.id : null,
      newTrack: event.newTrack ? event.newTrack.id : null
    });
  });

  shakaPlayer.addEventListener("downloadfailed", function (event) {
    console.error("Shaka download failed:", {
      error: event.error,
      httpResponseCode: event.httpResponseCode,
      aborted: event.aborted
    }, playbackState(videoEl));
    if (Number(event.httpResponseCode) === 403) {
      handleForbiddenPlayback(container, videoEl, shakaPlayer);
    }
  });

  shakaPlayer.attach(videoEl).then(function () {
    if (player !== shakaPlayer) return null;
    console.log("Shaka loading manifest:", manifest);
    return shakaPlayer.load(manifest);
  }).then(function () {
    if (player !== shakaPlayer) return;
    console.log("Shaka loaded manifest:", manifest);
  }).catch(function (err) {
    if (player !== shakaPlayer) return;
    console.error("Failed to load manifest:", err, playbackState(videoEl));
    if (isForbiddenShakaError(err)) {
      handleForbiddenPlayback(container, videoEl, shakaPlayer);
      return;
    }
    handlePlaybackFailure(container, videoEl, shakaPlayer, fallback);
  });
}

document.addEventListener("DOMContentLoaded", initPlayer);
document.addEventListener("htmx:after:swap", initPlayer);
