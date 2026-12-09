#!/usr/bin/env python3
"""Write the extension for Android WebViews: Firefox manifest, overlay mode on, android-shim.js first in every page and content script."""

import argparse
import json
from pathlib import Path
import shutil

from firefox_manifest import firefox_manifest

ROOT = Path(__file__).resolve().parents[1]
EXTENSION = ROOT / "extension"
SHIM = "android-shim.js"
SHARING_NAME = ("background-sharing.js", '"GameSentenceMiner overlay"', '"kumapie"')
OVERLAY = ("overlay-mode.js", "OVERLAY_MODE = false;", "OVERLAY_MODE = true;")
CONTENT = ("content.js", "location.protocol === EXTENSION_PROTOCOL", 'location.href.startsWith(chrome.runtime.getURL(""))')
SKIP = ("vendor/hoshidicts-threaded.wasm", "vendor/hoshidicts-threaded-idbfs.wasm")


def edit(output, edits):
    for name, old, new in edits:
        path = output / name
        text = path.read_text(encoding="utf-8")
        if old not in text:
            raise SystemExit(f"{name} no longer contains {old}")
        path.write_text(text.replace(old, new), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, required=True, help="Directory to replace with the build")
    output = parser.parse_args().output_dir.resolve()
    if output.is_relative_to(EXTENSION) or EXTENSION.is_relative_to(output):
        parser.error("Choose an output directory outside extension/.")
    manifest = firefox_manifest(json.loads((EXTENSION / "manifest.json").read_text(encoding="utf-8")))
    manifest["content_scripts"][0]["js"].insert(0, SHIM)
    shutil.rmtree(output, ignore_errors=True)
    shutil.copytree(EXTENSION, output, ignore=lambda d, names: [n for n in names if (Path(d) / n).relative_to(EXTENSION).as_posix() in SKIP])
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    edit(output, [OVERLAY, SHARING_NAME, CONTENT])
    for page in output.glob("*.html"):
        text = page.read_text(encoding="utf-8")
        page.write_text(text.replace("<head>", f'<head>\n    <script src="{SHIM}"></script>', 1), encoding="utf-8")
    print(output)


if __name__ == "__main__":
    main()
