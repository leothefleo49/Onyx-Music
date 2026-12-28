"""Package the Onyx web player and Hub as a macOS app launcher.

Usage: python scripts/package-macos-webapp.py VERSION HUB_ASSET_DIR OUTPUT_ZIP
The Hub assets are the CGO_ENABLED=0 darwin amd64 and arm64 builds.
"""
import pathlib
import plistlib
import sys
import zipfile

version, assets, output = sys.argv[1:]
assets = pathlib.Path(assets)
root = "Onyx Music.app/Contents/"
launcher = r'''#!/bin/bash
set -eu
resources="$(cd "$(dirname "$0")/../Resources" && pwd)"
case "$(uname -m)" in
  arm64) arch=arm64 ;;
  x86_64) arch=amd64 ;;
  *) /usr/bin/osascript -e 'display alert "Onyx Music" message "Unsupported Mac architecture."' ; exit 1 ;;
esac
url=http://127.0.0.1:3769
if ! /usr/bin/curl -fsS --max-time 2 "$url/api/health" | /usr/bin/grep -q '"name":"Onyx Hub"'; then
  logdir="$HOME/Library/Logs/Onyx Music"
  mkdir -p "$logdir"
  /usr/bin/nohup "$resources/onyx-hub-$arch" >> "$logdir/hub.log" 2>&1 < /dev/null &
  ready=0
  for attempt in {1..30}; do
    if /usr/bin/curl -fsS --max-time 1 "$url/api/health" | /usr/bin/grep -q '"name":"Onyx Hub"'; then
      ready=1
      break
    fi
    sleep 1
  done
  if [ "$ready" -ne 1 ]; then
    /usr/bin/osascript -e 'display alert "Onyx Music" message "The Hub could not start. Check Library/Logs/Onyx Music/hub.log."'
    exit 1
  fi
fi
/usr/bin/open "$url/app/"
'''
info = {
    "CFBundleName": "Onyx Music",
    "CFBundleDisplayName": "Onyx Music",
    "CFBundleIdentifier": "com.leothefleo49.onyxmusic.webapp",
    "CFBundleVersion": version,
    "CFBundleShortVersionString": version,
    "CFBundleExecutable": "Onyx Music",
    "CFBundlePackageType": "APPL",
    "LSMinimumSystemVersion": "11.0",
    "LSUIElement": True,
}
def add(z, name, data, mode=0o644):
    entry = zipfile.ZipInfo(root + name)
    entry.create_system = 3
    entry.external_attr = (0o100000 | mode) << 16
    entry.compress_type = zipfile.ZIP_DEFLATED
    z.writestr(entry, data)

with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED) as z:
    add(z, "Info.plist", plistlib.dumps(info))
    add(z, "MacOS/Onyx Music", launcher.encode(), 0o755)
    for arch in ("amd64", "arm64"):
        binary = assets / f"Onyx-Hub-0.2.9-darwin-{arch}"
        add(z, f"Resources/onyx-hub-{arch}", binary.read_bytes(), 0o755)
