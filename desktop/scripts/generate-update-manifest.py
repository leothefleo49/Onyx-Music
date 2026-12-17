"""Generate updater entries from a completed GitHub release's assets.

The CI workflow uploads Tauri bundles (named after productName "Onyx Music"),
portable ZIPs (named "OnyxMusic_<version>_<arch>-portable.zip") and optional
Linux packages. Older releases used a "LastWave_..." prefix. This script finds
assets by platform/package keywords instead of one exact spelling so a rename
never silently breaks auto-updates.
"""
import json
import re
import sys

release = json.load(sys.stdin)
# Accept both the REST API shape (tag_name / browser_download_url) and the
# `gh release view --json` shape (tagName / url).
tag = release.get('tag_name') or release.get('tagName') or ''
version = tag.lstrip('vV')
assets = []
for asset in release.get('assets', []):
    if int(asset.get('size') or 0) <= 0 or asset.get('state', 'uploaded') != 'uploaded':
        continue
    url = asset.get('browser_download_url') or asset.get('url') or ''
    assets.append({'name': asset['name'], 'size': asset['size'], 'browser_download_url': url})
platforms = {}


def find(*patterns, exclude=()):
    for asset in assets:
        name = asset['name']
        lower = name.lower()
        if any(re.search(p, lower) for p in exclude):
            continue
        if all(re.search(p, lower) for p in patterns):
            return asset
    return None


def add(platform, package, asset):
    if asset is None:
        return
    if not asset['browser_download_url'].startswith('https://'):
        return
    platforms.setdefault(platform, {})[package] = {
        'name': asset['name'],
        'downloadUrl': asset['browser_download_url'],
        'size': asset['size'],
    }


# Windows x64 / arm64
for arch, token in [('x86_64', r'x64|amd64'), ('aarch64', r'arm64|aarch64')]:
    platform = f'windows-{arch}'
    add(platform, 'setup', find(rf'({token})', r'setup\.exe$', exclude=(r'arm64' if arch == 'x86_64' else r'x64|amd64',)))
    add(platform, 'portable', find(rf'({token})', r'portable\.zip$', exclude=(r'arm64' if arch == 'x86_64' else r'x64|amd64',)))

# Linux x86_64 / aarch64
for arch, token in [('x86_64', r'amd64|x86_64|x64'), ('aarch64', r'arm64|aarch64')]:
    platform = f'linux-{arch}'
    other = (r'arm64|aarch64',) if arch == 'x86_64' else (r'x64|amd64|x86_64',)
    add(platform, 'deb', find(rf'({token})', r'\.deb$', exclude=other))
    add(platform, 'rpm', find(rf'({token})', r'\.rpm$', exclude=other))
    add(platform, 'appimage', find(rf'({token})', r'\.appimage$', exclude=other))

# macOS universal or per-arch disk images
add('macos-x86_64', 'archive', find(r'universal|x64|amd64|x86_64', r'\.dmg$', exclude=(r'aarch64|arm64',)))
add('macos-aarch64', 'archive', find(r'universal|aarch64|arm64', r'\.dmg$', exclude=(r'x64|amd64|x86_64',)))

# Drop platforms without any package
platforms = {k: v for k, v in platforms.items() if v}
if not platforms:
    raise SystemExit('No updater-compatible release assets were found')

json.dump({'version': version, 'platforms': platforms}, sys.stdout, indent=2)
sys.stdout.write('\n')
