/* Hybrid split-stream playback. /api/manifest describes the video-only and audio-only
 * tracks, Shaka merges them in the browser, and every segment is fetched through
 * /api/stream because a browser cannot range-request googlevideo.com cross-origin.
 * Falls back to a direct progressive URL when Shaka is unavailable or the manifest
 * fails to load. */

let player = null;

function initPlayer() {
  const container = document.getElementById("player-container");
  if (!container) return;

  const videoEl = document.getElementById("player");
  const manifest = container.dataset.manifest;
  const fallback = container.dataset.fallback;
  if (!videoEl) return;

  if (!window.shaka || !shaka.Player.isBrowserSupported() || !manifest) {
    if (fallback) videoEl.src = fallback;
    return;
  }

  /* a quality change or tab swap re-renders the player, so retire the old instance */
  if (player) player.destroy();

  shaka.polyfill.installAll();
  player = new shaka.Player(videoEl);

  player.addEventListener("error", function (err) {
    console.error("Shaka error:", err);
  });

  player.load(manifest).catch(function (err) {
    console.error("Failed to load manifest:", err);
    player.destroy();
    player = null;
    if (fallback) videoEl.src = fallback;
  });
}

document.addEventListener("DOMContentLoaded", initPlayer);
document.addEventListener("htmx:after:swap", initPlayer);
