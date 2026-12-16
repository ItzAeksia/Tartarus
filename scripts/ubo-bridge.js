// Tartarus Shields bridge. Copied into the bundled uBlock Origin at build
// time by scripts/patch-ubo.py so the app can turn blocking off
// for one site and read how many requests were blocked on the current page.
// uBlock Origin is GPLv3; this file is too.
import µb from "./background.js";

const port = browser.runtime.connectNative("tartarus");

function hostOf(url) {
  try {
    return new URL(url).hostname;
  } catch (e) {
    return "";
  }
}

function storeFor(url) {
  const host = hostOf(url);
  let fallback = null;
  for (const [tabId, ps] of µb.pageStores) {
    if (tabId < 0 || !ps) continue;
    if (ps.rawURL === url) return ps;
    if (!fallback && host && ps.tabHostname === host) fallback = ps;
  }
  return fallback;
}

port.onMessage.addListener((msg) => {
  if (!msg || typeof msg.id !== "number") return;
  const reply = { id: msg.id };
  try {
    if (msg.type === "stats") {
      const ps = storeFor(msg.url);
      reply.blocked = ps && ps.counts ? ps.counts.blocked.any : 0;
      reply.trusted = µb.isTrustedSite(msg.url) === true;
    } else if (msg.type === "setShields") {
      // Shields down = uBlock Origin's "trusted site".
      µb.toggleTrustedStatus(msg.url, "site", msg.up === false);
      reply.trusted = µb.isTrustedSite(msg.url) === true;
    }
  } catch (e) {
    reply.error = String(e);
  }
  port.postMessage(reply);
});
