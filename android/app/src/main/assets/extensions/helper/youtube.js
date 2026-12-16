// Background play: YouTube pauses when it thinks the page is hidden.
// Tell it the page is always visible, so audio keeps playing with the
// screen off or the app in the background.
(() => {
  try {
    const page = window.wrappedJSObject;
    const proto = page.Document.prototype;
    Object.defineProperty(proto, "hidden", {
      get: exportFunction(() => false, window),
      configurable: true,
    });
    Object.defineProperty(proto, "visibilityState", {
      get: exportFunction(() => "visible", window),
      configurable: true,
    });
  } catch (e) {
    // Leave the page alone if the override fails.
  }
  const stop = (e) => e.stopImmediatePropagation();
  window.addEventListener("visibilitychange", stop, true);
  document.addEventListener("visibilitychange", stop, true);
  window.addEventListener("webkitvisibilitychange", stop, true);
})();
