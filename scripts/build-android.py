#!/usr/bin/env python3
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import zipfile

from firefox_manifest import firefox_manifest

ROOT = Path(__file__).resolve().parents[1]
EXTENSION = ROOT / "extension"
SHIM = "android-shim.js"
EDITS = (
    ("overlay-mode.js", "OVERLAY_MODE = false;", "OVERLAY_MODE = true;", 1),
    ("background-sharing.js", '"GameSentenceMiner overlay"', '"kumapie"', 1),
    ("offscreen.js", 'typeof globalThis.Worker !== "function"', "globalThis.HachidoriEngine !== undefined", 1),
    ("offscreen.js", 'import("./vendor/hoshidicts.mjs")', 'import("./android-engine.js")', 1),
    ("offscreen.js", 'storageBackend: "idbfs",', 'storageBackend: "memory",', 1),
    ("content.js", "location.protocol === EXTENSION_PROTOCOL", 'location.href.startsWith(chrome.runtime.getURL(""))', 5),
)
SKIP = ("vendor/hoshidicts-threaded.wasm", "vendor/hoshidicts-threaded-idbfs.wasm")


def previous_build(directory):
    try:
        manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return False
    return all(entry.get("js", [None])[:1] == [SHIM] for entry in manifest.get("content_scripts", [])) and bool(manifest.get("content_scripts"))


def edit(output, name, old, new, count):
    path = output / name
    text = path.read_text(encoding="utf-8")
    if text.count(old) != count:
        raise SystemExit(f"{name}: expected {count} x {old!r}, found {text.count(old)}")
    path.write_text(text.replace(old, new), encoding="utf-8")


def add_shim(page):
    text = page.read_text(encoding="utf-8")
    tag = f'<script src="{SHIM}"></script>'
    if "<head>" in text:
        text = text.replace("<head>", f"<head>\n    {tag}", 1)
    elif "<script" in text:
        text = text.replace("<script", f"{tag}\n    <script", 1)
    else:
        raise SystemExit(f"{page.name} has neither <head> nor <script>")
    page.write_text(text, encoding="utf-8")


def write_zip(output, directory, version):
    directory.mkdir(parents=True, exist_ok=True)
    archive = directory / f"hachidori-android-{version}.zip"
    files = [path for path in sorted(output.rglob("*")) if path.is_file()]
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
        for path in sorted(files, key=lambda p: p != output / "manifest.json"):
            z.write(path, path.relative_to(output).as_posix())
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    (directory / f"{archive.name}.sha256").write_text(f"{digest}  {archive.name}\n", encoding="utf-8")
    return archive, digest


def main():
    parser = argparse.ArgumentParser(
        description="Write the extension for Android WebViews: Firefox manifest, overlay mode on, "
                    "android-shim.js first in every page and content script.")
    parser.add_argument("--output-dir", type=Path, required=True,
                        help="New or empty directory, or an earlier output of this script, to write the build to")
    parser.add_argument("--zip", type=Path, metavar="DIR",
                        help="Also write hachidori-android-<version>.zip and its .sha256 into DIR")
    args = parser.parse_args()
    output = args.output_dir.resolve()
    if output.is_relative_to(EXTENSION) or EXTENSION.is_relative_to(output):
        parser.error("Choose an output directory outside extension/.")
    if args.zip and (args.zip.resolve() == output or output in args.zip.resolve().parents):
        parser.error("Choose a --zip directory outside the output directory.")
    if output.exists() and any(output.iterdir()) and not previous_build(output):
        parser.error(f"{output} is not empty and is not an earlier Android build.")
    manifest = firefox_manifest(json.loads((EXTENSION / "manifest.json").read_text(encoding="utf-8")))
    for entry in manifest["content_scripts"]:
        entry["js"].insert(0, SHIM)
    shutil.rmtree(output, ignore_errors=True)
    shutil.copytree(EXTENSION, output, ignore=lambda d, names: [n for n in names if (Path(d) / n).relative_to(EXTENSION).as_posix() in SKIP])
    shutil.copytree(ROOT / "android", output / "android")
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    for name, old, new, count in EDITS:
        edit(output, name, old, new, count)
    for page in output.glob("*.html"):
        add_shim(page)
    if args.zip:
        archive, digest = write_zip(output, args.zip.resolve(), manifest["version"])
        print(archive, digest)
    print(output)


if __name__ == "__main__":
    main()
