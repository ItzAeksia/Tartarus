# Tartarus

The ad blocker that lets nothing through. Free, open source, and owned by nobody who sells ads.

Tartarus blocks ads, trackers and malware across every app on your phone, and ships a built-in browser that blocks everything on websites too. There is no "acceptable ads" programme, no paid exception, and there never will be.

> **Status: Phase 0 alpha (Android).** It works, but expect rough edges. Report anything that gets through or breaks.

## What's new

**Next release (in progress)**
- Address bar at the bottom by default (switch it back to the top in browser settings). It slides away while you scroll down and comes back when you scroll up.
- Swipe the address bar left or right to switch tabs; long-press it to copy the link; long-press the tab button for a new tab.
- Video downloader: a download button appears in the address bar when a page has video. Saves plain video files and streams (HLS) in the quality you pick, as MP4. Works on most sites; not YouTube, and not DRM-protected services like Netflix.
- Undo after closing a tab, and "Reopen closed tab" in the menu.
- Save page as PDF, add a page to your home screen, copy link.
- Text size for all sites, and pinch-zoom on sites that try to block it.
- Hides cookie notices, "open in app" banners and newsletter pop-ups (can be switched off).

**0.1.0-alpha.2**
- Tartarus Browser rebuilt from scratch: tabs and private tabs, bookmarks, history, downloads, a Shields panel with per-site blocked counts, YouTube background play and picture-in-picture, reader mode, dark mode for any site, desktop mode, find in page and a choice of search engines.
- Fixed: uBlock Origin never loaded in the browser (its translations folder was left out of the APK), so websites weren't being filtered.
- Fixed: browser tabs crashed on start.
- The browser is now tested automatically on an Android emulator before every release.

**0.1.0-alpha.1**
- First alpha: system-wide DNS blocking, CNAME uncloaking, per-app firewall, WireGuard pass-through for any VPN provider, link cleaning, signed filter updates.

## What it does today (Phase 0)

- **Blocks ads, trackers and malware in every app** through a local VPN that filters DNS on your phone. Nothing is sent to any server of ours, because there isn't one.
- **Uncloaks disguised trackers.** If `metrics.site.com` secretly points at an ad company, it's still blocked.
- **Tartarus Browser**, its own app icon: Firefox's engine with uBlock Origin built in, so websites get full filtering without root. Per-site Shields with blocked counts, tabs and private tabs, bookmarks, history, downloads, a video downloader, reader mode, dark mode for any site, desktop mode, find in page, a choice of private search engines, an address bar at the bottom (or top) that hides while you scroll, hidden cookie notices, and background play and picture-in-picture for YouTube and other video.
- **Clean links.** Share any link to "Clean link" to strip tracking junk (`utm_`, `fbclid`, `si=`...) and skip redirect wrappers. The browser does this automatically.
- **Two strengths.** Balanced (default) blocks every ad without breaking apps. Strict adds bigger lists, social widgets and annoyances.
- **Activity log** showing what was blocked and which app asked. Tap any entry to allow it for that one app, everywhere, or block it.
- **Per-app firewall** (Android 10+). Cut any app off Wi-Fi, mobile data or both, or switch protection off for an app that refuses to work.
- **Works with your VPN.** Android allows one VPN at a time, so import a WireGuard config from your provider (Proton, Mullvad, IVPN, Windscribe, AirVPN, your own server...). Tartarus blocks ads, then sends everything on through your VPN, lookups included.
- **Breakage protection.** Banking, payments, sign-in, app stores, maps and other essential domains are tested before every filter release; a rule that would break one is held back.
- **Filters update every 6 hours** (choose 1, 3, 6, 12, 24 or 48 hours), signed so a hijacked mirror can't push rules. Updates check a tiny checksum first, so an unchanged bundle costs almost no data.

## Install

Download the APK for your phone from [Releases](https://github.com/ItzAeksia/Tartarus/releases) (`arm64-v8a` for almost every phone made since 2017), or add the repo to [Obtainium](https://github.com/ImranR98/Obtainium) for automatic updates. IzzyOnDroid, then F-Droid, are planned.

## Things to know

- Android allows one VPN at a time. If you turn on another VPN app, Tartarus pauses and tells you. To run both, import your VPN's WireGuard config in Settings > Use with your VPN, and keep the provider's own app off.
- Set **Private DNS** (Settings > Network) to Off or Automatic. A Private DNS hostname makes Android skip Tartarus.
- Samsung and some other phones kill background apps. Tartarus shows a fix on its home screen; allow it to run unrestricted.
- DNS blocking can't remove ads that an app serves from its own domain (Instagram, YouTube in the official app). The built-in browser handles those on websites; app-level coverage comes in later phases.

## Roadmap

| Phase | Adds |
|---|---|
| 0 (now) | Android app: DNS filtering, CNAME uncloaking, per-app firewall, WireGuard pass-through, link cleaning, presets, stats, built-in browser |
| 1 | Our own browser extension (Firefox desktop and Android), stealth against anti-adblock, element picker, logger |
| 2 | Ad-free video client, YouTube fallbacks, SponsorBlock, podcast player |
| 3 | On-device ML classifier for ads no list knows yet |
| 4 | Windows and Linux app, whole-home network mode |
| 5 | Chrome extension, root mode, Android TV |

## How it's built

```
core/tartarus-core   Rust filtering engine (shared by every platform)
core/tartarus-cli    Filter list compiler and bundle signer
core/tartarus-tunnel Packet engine: DNS filtering, firewall, WireGuard
core/tartarus-jni    Android bindings
android/             Android app and browser (Kotlin, Jetpack Compose, GeckoView)
filters/             Which lists we use, never-allow and must-resolve rules
scripts/             List fetching, signing, and the uBlock Origin patch for the browser
```

Build the Android app locally:

```sh
scripts/fetch-lists.sh lists
cargo run --release -p tartarus-cli -- compile filters lists out
cp out/tartarus-unsigned.bundle android/app/src/main/assets/tartarus.bundle
cargo ndk -t arm64-v8a -o android/app/src/main/jniLibs build --release -p tartarus-jni
# uBlock Origin for the browser (needs the GitHub CLI)
gh release download -R gorhill/uBlock --pattern '*.firefox.signed.xpi' -D ubo
mkdir -p android/app/src/main/assets/extensions/ublock
unzip -q ubo/*.xpi -d android/app/src/main/assets/extensions/ublock
python3 scripts/patch-ubo.py android/app/src/main/assets/extensions/ublock
cd android && ./gradlew assembleDebug
```

## Rules this project will never break

1. No allowlist for sale. No paid exceptions. See [GOVERNANCE.md](GOVERNANCE.md).
2. Everything is blocked by default. Only you decide what gets through.
3. No telemetry. Stats stay on your phone.
4. No accounts and no servers needed. Filters are static, signed files on GitHub Pages.

## Licence

GPLv3. Made by [ItzAeksia](https://github.com/ItzAeksia). Third-party components and filter lists are listed in [THIRD_PARTY.md](THIRD_PARTY.md).
