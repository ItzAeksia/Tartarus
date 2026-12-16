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

  let port;
  try {
    port = browser.runtime.connectNative("tartarus");
  } catch (e) {
    return;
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
    } else if (msg.type === "reader") {
      if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", () => reader(port), { once: true });
      } else {
        reader(port);
      }
    }
  });

})();
