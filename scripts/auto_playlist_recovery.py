#!/usr/bin/env python3
"""Sync SANY IPTV from Mrgify plus a persistent, separately maintained custom M3U.

playlist.custom.m3u is never generated or overwritten by this script. Additions
made there survive every scheduled upstream refresh.
"""
from __future__ import annotations

import datetime as dt
import json
import re
import urllib.request
from collections import defaultdict
from pathlib import Path

SOURCE_URL = "https://raw.githubusercontent.com/abusaeeidx/Mrgify-BDIX-IPTV/main/playlist.m3u"
TIMEOUT = 45
MAX_BYTES = 40 * 1024 * 1024
HEADERS = {
    "User-Agent": "Mozilla/5.0 (compatible; SANY-IPTV-Playlist-Sync/2.0)",
    "Accept": "*/*",
}


def download_source() -> str:
    req = urllib.request.Request(SOURCE_URL, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=TIMEOUT) as response:
        data = response.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise ValueError("upstream playlist exceeds 40 MB safety limit")
    text = data.decode("utf-8-sig", "replace")
    if "#EXTM3U" not in text or "#EXTINF" not in text:
        raise ValueError("upstream did not return a valid M3U playlist")
    return text


def channel_key(name: str) -> str:
    key = re.sub(r"[^a-z0-9]+", "", name.casefold())
    return key or name.casefold()


def parse_entries(text: str) -> list[dict]:
    lines = text.splitlines()
    starts = [i for i, line in enumerate(lines) if line.lstrip().startswith("#EXTINF")]
    entries = []
    for pos, start in enumerate(starts):
        end = starts[pos + 1] if pos + 1 < len(starts) else len(lines)
        block_lines = [line.rstrip() for line in lines[start:end] if line.strip()]
        if not block_lines:
            continue
        extinf = block_lines[0]
        url = next((line.strip() for line in block_lines[1:]
                    if line.strip() and not line.lstrip().startswith("#")), "")
        if not url.startswith(("http://", "https://")) or any(ch.isspace() for ch in url):
            continue
        match = re.search(r",\s*(.*?)\s*$", extinf)
        name = match.group(1).strip() if match else ""
        if not name:
            match = re.search(r'tvg-name="([^"]+)"', extinf, re.I)
            name = match.group(1).strip() if match else ""
        if not name:
            continue
        group = re.search(r'group-title="([^"]*)"', extinf, re.I)
        entries.append({
            "name": name,
            "group": group.group(1).strip() if group else "Other",
            "url": url,
            "block": "\n".join((extinf, url)),
        })
    if not entries:
        raise ValueError("playlist contains no valid channel entries")
    return entries


def unique_entries(entries: list[dict]) -> list[dict]:
    # First source wins for a normalized channel name. Upstream is passed first,
    # so an upstream stream takes precedence when the same channel exists in both.
    result = []
    seen = set()
    for item in entries:
        key = channel_key(item["name"])
        if key in seen:
            continue
        seen.add(key)
        result.append(item)
    return result


def main() -> None:
    upstream_entries = parse_entries(download_source())
    custom_path = Path("playlist.custom.m3u")
    custom_entries = parse_entries(custom_path.read_text(encoding="utf-8-sig")) if custom_path.exists() else []

    merged = unique_entries(upstream_entries + custom_entries)
    merged.sort(key=lambda item: (item["name"].casefold(), item["url"].casefold()))

    output = "#EXTM3U\n\n" + "\n\n".join(item["block"] for item in merged) + "\n"
    playlist_path = Path("playlist.m3u")
    temp_path = playlist_path.with_suffix(".m3u.tmp")
    temp_path.write_text(output, encoding="utf-8")
    if temp_path.stat().st_size < 100:
        raise SystemExit("Generated playlist is unexpectedly small; refusing to publish.")
    temp_path.replace(playlist_path)

    grouped = defaultdict(list)
    metadata = {}
    for item in merged:
        key = channel_key(item["name"])
        metadata[key] = item
        grouped[key].append(item["url"])

    manifest = {
        "version": 2,
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "source": SOURCE_URL,
        "custom_source": "playlist.custom.m3u",
        "upstream_entries": len(upstream_entries),
        "custom_entries": len(custom_entries),
        "merged_entries": len(merged),
        "channels": [
            {
                "key": key,
                "name": metadata[key]["name"],
                "group": metadata[key]["group"],
                "urls": grouped[key][:8],
            }
            for key in sorted(grouped, key=lambda value: metadata[value]["name"].casefold())
        ],
    }
    manifest_path = Path("playlist.failover.json")
    manifest_tmp = manifest_path.with_suffix(".json.tmp")
    manifest_tmp.write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    manifest_tmp.replace(manifest_path)

    report = {
        "checked_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "source": SOURCE_URL,
        "custom_source": "playlist.custom.m3u",
        "upstream_entries": len(upstream_entries),
        "custom_entries": len(custom_entries),
        "merged_unique_channels": len(merged),
        "sort_order": "A-Z",
        "duplicate_policy": "normalized channel name; upstream entry takes output precedence",
        "custom_file_overwritten": False,
        "stream_health_checked": False,
        "note": "Custom entries persist in playlist.custom.m3u. Playback health is not verified by this sync.",
    }
    Path("playlist-health-report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(f"Upstream entries: {len(upstream_entries)}")
    print(f"Custom entries: {len(custom_entries)}")
    print(f"Published merged unique channels: {len(merged)} (A-Z)")
    print("playlist.custom.m3u was read only and was not modified.")

    summary = __import__("os").environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("## SANY IPTV playlist sync\n\n")
            handle.write(f"- Upstream entries: **{len(upstream_entries)}**\n")
            handle.write(f"- Custom entries: **{len(custom_entries)}**\n")
            handle.write(f"- Merged unique channels: **{len(merged)}**\n")
            handle.write("- Custom file overwritten: **No**\n")
            handle.write("- Playback verified: **No**\n")


if __name__ == "__main__":
    main()
