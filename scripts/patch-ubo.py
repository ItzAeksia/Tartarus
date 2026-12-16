#!/usr/bin/env python3
"""Adds the Tartarus Shields bridge to an unpacked uBlock Origin.

Usage: patch-ubo.py <unpacked-ublock-dir>

The bridge (scripts/ubo-bridge.js) lets the browser switch blocking off for
one site and read the blocked count for the current page. uBlock Origin is
GPLv3, and so is this patch.
"""
import json
import pathlib
import shutil
import sys

root = pathlib.Path(sys.argv[1])
here = pathlib.Path(__file__).resolve().parent

manifest_path = root / "manifest.json"
manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
perms = manifest.setdefault("permissions", [])
for perm in ("nativeMessaging", "geckoViewAddons"):
    if perm not in perms:
        perms.append(perm)
manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")

# The Mozilla signature no longer matches; built-in extensions don't need one.
shutil.rmtree(root / "META-INF", ignore_errors=True)

shutil.copy(here / "ubo-bridge.js", root / "js" / "tartarus-bridge.js")

bg = root / "background.html"
html = bg.read_text(encoding="utf-8")
anchor = '<script src="js/start.js" type="module"></script>'
if anchor not in html:
    sys.exit("patch-ubo: background.html layout changed; update scripts/patch-ubo.py")
if "tartarus-bridge.js" not in html:
    html = html.replace(anchor, anchor + '\n<script src="js/tartarus-bridge.js" type="module"></script>')
    bg.write_text(html, encoding="utf-8")

# Sanity checks: the internals the bridge relies on.
background_js = (root / "js" / "background.js").read_text(encoding="utf-8")
ublock_js = (root / "js" / "ublock.js").read_text(encoding="utf-8")
storage_js = (root / "js" / "storage.js").read_text(encoding="utf-8")
start_js = (root / "js" / "start.js").read_text(encoding="utf-8")
for needle, text in [
    ("pageStores", background_js),
    ("toggleTrustedStatus", ublock_js),
    ("isTrustedSite", ublock_js),
    ("applyFilterListSelection", storage_js),
    ("loadFilterLists", storage_js),
    ("isReadyPromise", start_js),
]:
    if needle not in text:
        sys.exit(f"patch-ubo: uBlock Origin no longer has {needle}; update scripts/ubo-bridge.js")
print("uBlock Origin patched with the Tartarus Shields bridge")
