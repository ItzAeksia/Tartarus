// Talks to the app over a per-tab native port: dark mode for sites and
// reader mode. Runs in the top frame only.
(() => {
  if (window.top !== window) return;

  const DARK_ID = "tartarus-dark";
  const DARK_CSS = `
    html { filter: invert(0.92) hue-rotate(180deg) !important; background: #111 !important; }
    img, video, picture, canvas, iframe, svg image, [style*="background-image"] {
      filter: invert(1) hue-rotate(180deg) !important;
    }`;

  function setDark(on) {
    let el = document.getElementById(DARK_ID);
    if (on && !el) {
      el = document.createElement("style");
      el.id = DARK_ID;
      el.textContent = DARK_CSS;
      (document.head || document.documentElement).appendChild(el);
    } else if (!on && el) {
      el.remove();
    }
  }

  // Undo the filter on sites that are already dark.
  function checkOwnDark() {
    const el = document.getElementById(DARK_ID);
    if (!el) return;
    el.disabled = true;
    const dark = hasOwnDarkTheme();
    el.disabled = false;
    if (dark) el.remove();
  }

  function hasOwnDarkTheme() {
    for (const node of [document.body, document.documentElement]) {
      if (!node) continue;
      const m = getComputedStyle(node).backgroundColor.match(/[\d.]+/g);
      if (!m || m.length < 3) continue;
      const alpha = m.length > 3 ? Number(m[3]) : 1;
      if (alpha === 0) continue; // transparent: look further up
      const [r, g, b] = m.slice(0, 3).map(Number);
      return (r + g + b) / 3 < 80;
    }
    return false;
  }

  function escapeHtml(s) {
    return String(s || "").replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
  }

  function reader(port) {
    let article = null;
    try {
      article = new Readability(document.cloneNode(true)).parse();
    } catch (e) {}
    if (!article || !article.content) {
      port.postMessage({ type: "reader", ok: false });
      return;
    }
    const css = `
      body { max-width: 42rem; margin: 0 auto; padding: 1.2rem; font: 1.1rem/1.65 Georgia, serif;
             background: #fbf8f1; color: #1d1b18; }
      @media (prefers-color-scheme: dark) { body { background: #16140f; color: #e8e3d8; } a { color: #8ab4f8; } }
      img, video, figure { max-width: 100%; height: auto; }
      h1 { font: 700 1.7rem/1.25 system-ui, sans-serif; margin: 0.4rem 0; }
      .meta { font: 0.9rem system-ui, sans-serif; opacity: 0.7; margin-bottom: 1.4rem; }
      pre { white-space: pre-wrap; }`;
    document.documentElement.innerHTML =
      `<head><meta name="viewport" content="width=device-width, initial-scale=1"><title>${escapeHtml(article.title)}</title>` +
      `<style>${css}</style></head><body><h1>${escapeHtml(article.title)}</h1>` +
      `<div class="meta">${escapeHtml(article.byline || article.siteName || location.hostname)}</div>` +
      `${article.content}</body>`;
    port.postMessage({ type: "reader", ok: true });
  }

  // ---- video downloader: <video>/<audio> tags on the page, plus what the
  // background script saw load (embedded players, streams).
  const SKIP = /(^|\.)(youtube\.com|youtube-nocookie\.com|youtu\.be)$/;

  function pageMedia() {
    const out = new Map();
    const add = (src, el) => {
      if (!src || !/^https?:/i.test(src)) return;
      const audio = el && el.tagName === "AUDIO";
      const m3u8 = /\.m3u8(\?|$)/i.test(src);
      out.set(src, {
        url: src,
        kind: m3u8 ? "hls" : "file",
        mime: m3u8 ? "application/vnd.apple.mpegurl" : (el && el.type) || (audio ? "audio/mpeg" : "video/mp4"),
        size: -1,
      });
    };
    for (const el of document.querySelectorAll("video, audio")) {
      add(el.currentSrc || el.src, el);
      for (const s of el.querySelectorAll("source")) add(s.src, el);
    }
    for (const meta of document.querySelectorAll('meta[property="og:video"], meta[property="og:video:url"], meta[property="og:video:secure_url"]')) {
      add(meta.content, null);
    }
    return out;
  }

  function mediaTitle() {
    const og = document.querySelector('meta[property="og:title"]');
    return (og && og.content) || document.title || location.hostname;
  }

  async function sendMedia(port) {
    const found = pageMedia();
    try {
      const seen = await browser.runtime.sendMessage({ type: "media" });
      for (const item of seen || []) {
        const old = found.get(item.url);
        if (!old || old.size < item.size) found.set(item.url, item);
      }
    } catch (e) {}
    port.postMessage({ type: "media", items: [...found.values()], title: mediaTitle() });
  }

  let port;
  try {
    port = browser.runtime.connectNative("tartarus");
  } catch (e) {
    return;
  }

  if (!SKIP.test(location.hostname)) {
    browser.runtime.onMessage.addListener((msg) => {
      if (msg && msg.type === "mediaFound") port.postMessage({ type: "mediaFound", count: msg.count });
    });
    const countTags = () => {
      const n = pageMedia().size;
      if (n > 0) port.postMessage({ type: "mediaFound", count: n });
    };
    window.addEventListener("load", countTags, { once: true });
    document.addEventListener("play", countTags, true);
  }
  port.onMessage.addListener((msg) => {
    if (!msg) return;
    if (msg.type === "dark") {
      setDark(msg.on);
      if (msg.on) {
        if (document.readyState === "loading") {
          document.addEventListener("DOMContentLoaded", checkOwnDark, { once: true });
        } else {
          checkOwnDark();
        }
      }
    } else if (msg.type === "media") {
      sendMedia(port);
    } else if (msg.type === "reader") {
      if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", () => reader(port), { once: true });
      } else {
        reader(port);
      }
    }
  });

})();
