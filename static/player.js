// Hybrid split-stream playback: Shaka merges the video-only and audio-only
// tracks described by our /api/manifest DASH manifest. Falls back to a direct
// progressive URL when Shaka is unavailable or the manifest fails to load.

function initPlayer() {
  const container = document.getElementById("player-container");
  if (!container) return;

  const videoEl = document.getElementById("player");
  const manifest = container.dataset.manifest;
  const fallback = container.dataset.fallback;

  if (!videoEl || !manifest) {
    if (videoEl && fallback) videoEl.src = fallback;
    return;
  }

  if (window.shaka && shaka.Player.isBrowserSupported()) {
    shaka.polyfill.installAll();
    const player = new shaka.Player(videoEl);
    player.addEventListener("error", function (err) {
      console.error("Shaka error:", err);
    });
    player.load(manifest).catch(function (err) {
      console.error("Failed to load manifest:", err);
      if (fallback) videoEl.src = fallback;
    });
  } else if (fallback) {
    videoEl.src = fallback;
  }
}

document.addEventListener("DOMContentLoaded", initPlayer);
document.addEventListener("htmx:afterSwap", initPlayer);
