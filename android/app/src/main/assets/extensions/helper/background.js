// Video downloader: notes video and audio the page loads (including inside
// embedded players) so the app can offer to download it. Nothing leaves the
// phone; the list for a tab is cleared when it goes to a new page.
// YouTube is left alone.
"use strict";

const media = new Map(); // tabId -> Map(url -> item)

const SKIP_HOSTS = /(^|\.)(youtube\.com|youtube-nocookie\.com|googlevideo\.com|youtu\.be|ytimg\.com)$/;
const FILE_EXT = /\.(mp4|m4v|webm|mov|mkv|ogv|mp3|m4a|aac|ogg|oga|opus|flac|wav)$/i;
const SEGMENT_EXT = /\.(ts|m4s|m4f|cmfv|cmfa|aac\?|key)$/i;
const MIN_FILE_BYTES = 200 * 1024; // smaller is a UI sound, a preview or an ad

function header(headers, name) {
  const h = (headers || []).find((x) => x.name.toLowerCase() === name);
  return h ? h.value : "";
}

function hostOf(url) {
  try {
    return new URL(url).hostname;
  } catch (e) {
    return "";
  }
}

function pathOf(url) {
  try {
    return new URL(url).pathname;
  } catch (e) {
    return url;
  }
}

function totalSize(details) {
  const range = header(details.responseHeaders, "content-range");
  const m = range.match(/\/(\d+)\s*$/);
  if (m) return Number(m[1]);
  const len = Number(header(details.responseHeaders, "content-length"));
  return Number.isFinite(len) && len > 0 && details.statusCode !== 206 ? len : -1;
}

function classify(details) {
  const type = header(details.responseHeaders, "content-type").toLowerCase().split(";")[0].trim();
  const path = pathOf(details.url);
  if (type.includes("mpegurl") || /\.m3u8$/i.test(path)) return { kind: "hls", mime: "application/vnd.apple.mpegurl" };
  if (SEGMENT_EXT.test(path) || type === "video/mp2t" || type === "video/iso.segment") return null;
  if (type.startsWith("video/") || type.startsWith("audio/")) return { kind: "file", mime: type };
  if (FILE_EXT.test(path)) {
    const ext = path.split(".").pop().toLowerCase();
    const audio = ["mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav"].includes(ext);
    return { kind: "file", mime: (audio ? "audio/" : "video/") + (ext === "m4v" ? "mp4" : ext) };
  }
  return null;
}

function add(tabId, item) {
  let list = media.get(tabId);
  if (!list) {
    list = new Map();
    media.set(tabId, list);
  }
  const old = list.get(item.url);
  if (old && old.size >= item.size) return;
  list.set(item.url, item);
  browser.tabs.sendMessage(tabId, { type: "mediaFound", count: list.size }).catch(() => {});
}

browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    if (details.tabId >= 0) media.delete(details.tabId);
  },
  { urls: ["<all_urls>"], types: ["main_frame"] },
);

browser.webRequest.onHeadersReceived.addListener(
  (details) => {
    if (details.tabId < 0 || details.statusCode >= 400) return;
    if (SKIP_HOSTS.test(hostOf(details.url))) return;
    const page = details.documentUrl || details.originUrl || "";
    if (SKIP_HOSTS.test(hostOf(page))) return;
    const c = classify(details);
    if (!c) return;
    const size = totalSize(details);
    if (c.kind === "file" && size >= 0 && size < MIN_FILE_BYTES) return;
    add(details.tabId, { url: details.url, kind: c.kind, mime: c.mime, size });
  },
  { urls: ["<all_urls>"], types: ["media", "xmlhttprequest", "object", "other"] },
  ["responseHeaders"],
);

browser.tabs.onRemoved.addListener((tabId) => media.delete(tabId));

browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || msg.type !== "media" || !sender.tab) return undefined;
  const list = media.get(sender.tab.id);
  return Promise.resolve(list ? [...list.values()] : []);
});
