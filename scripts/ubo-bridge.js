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

// Cookie notices, "open in app" banners and newsletter/notification pop-ups.
// Off by default in uBlock Origin; Tartarus turns them on unless the user
// switches "Hide annoyances" off.
const ANNOYANCE_LISTS = [
  "fanboy-cookiemonster",
  "ublock-cookies-easylist",
  "adguard-mobile-app-banners",
  "easylist-newsletters",
  "easylist-notifications",
];

async function setAnnoyances(on) {
  await µb.isReadyPromise;
  const selected = new Set(µb.selectedFilterLists);
  const has = ANNOYANCE_LISTS.every((k) => selected.has(k));
  const none = ANNOYANCE_LISTS.every((k) => !selected.has(k));
  if ((on && has) || (!on && none)) return;
  const wanted = on
    ? [...selected, ...ANNOYANCE_LISTS.filter((k) => k in µb.availableFilterLists)]
    : [...selected].filter((k) => !ANNOYANCE_LISTS.includes(k));
  await µb.applyFilterListSelection({ toSelect: wanted });
  await µb.loadFilterLists();
}

port.onMessage.addListener((msg) => {
  if (!msg || typeof msg.id !== "number") return;
  if (msg.type === "annoyances") {
    setAnnoyances(msg.on === true).catch(() => {});
    return;
  }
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
