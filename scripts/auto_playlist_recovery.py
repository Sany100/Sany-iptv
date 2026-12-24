#!/usr/bin/env python3
"""Sync SANY IPTV from the single approved upstream M3U source.

No local/custom/previous playlist or any other provider is merged. Every valid
channel entry from the upstream playlist is preserved and sorted A-Z by name.
"""
from __future__ import annotations

import datetime as dt
import json
import re
import urllib.request
from collections import defaultdict
from pathlib import Path

SOURCE_NAME = "mrgify"
SOURCE_URL = "https://raw.githubusercontent.com/abusaeeidx/Mrgify-BDIX-IPTV/main/playlist.m3u"
TIMEOUT = 45
MAX_BYTES = 40 * 1024 * 1024
HEADERS = {
    "User-Agent": "Mozilla/5.0 (compatible; SANY-IPTV-Playlist-Sync/1.0)",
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
        # Normalize the selected stream URL in the emitted block. Some upstream
        # entries indent URL lines; the workflow validator and M3U consumers
        # expect the URL to begin at column zero.
        normalized_lines = list(block_lines)
        for line_index, line in enumerate(normalized_lines[1:], start=1):
            if line.strip() == url:
                normalized_lines[line_index] = url
                break
        entries.append({
            "name": name,
            "group": group.group(1).strip() if group else "Other",
            "url": url,
            "block": "\n".join(normalized_lines),
        })
    if not entries:
        raise ValueError("upstream playlist contains no valid channel entries")
    return sorted(entries, key=lambda item: (item["name"].casefold(), item["url"].casefold()))


def channel_key(name: str) -> str:
    key = re.sub(r"[^a-z0-9]+", "", name.casefold())
    return key or name.casefold()


def main() -> None:
    source_text = download_source()
    entries = parse_entries(source_text)

    # Publish only the upstream channels; do not retain any old/local channels.
    output = "#EXTM3U\n\n" + "\n\n".join(item["block"] for item in entries) + "\n"
    playlist_path = Path("playlist.m3u")
    temp_path = playlist_path.with_suffix(".m3u.tmp")
    temp_path.write_text(output, encoding="utf-8")
    if temp_path.stat().st_size < 100:
        raise SystemExit("Generated playlist is unexpectedly small; refusing to publish.")
    temp_path.replace(playlist_path)

    # Preserve the app's failover-manifest format. URLs are limited to entries
    # present in this one upstream source; no old or external candidates are added.
    grouped = defaultdict(list)
    metadata = {}
    for item in entries:
        key = channel_key(item["name"])
        metadata.setdefault(key, item)
        if item["url"] not in grouped[key]:
            grouped[key].append(item["url"])

    manifest = {
        "version": 1,
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "source": SOURCE_URL,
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
        "unique_playlist_entries": len(entries),
        "unique_channel_names": len(grouped),
        "sort_order": "A-Z",
        "other_sources_merged": False,
        "old_playlist_retained": False,
        "stream_health_checked": False,
        "note": "All valid entries from the single upstream M3U are preserved. Stream playback is not verified by this sync.",
    }
    Path("playlist-health-report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(f"Published {len(entries)} upstream channel entries ({len(grouped)} unique names), sorted A-Z.")
    print("Only the configured Mrgify-BDIX-IPTV source is used; no previous playlist is merged.")

    summary = __import__("os").environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("## SANY IPTV single-source playlist sync\n\n")
            handle.write(f"- Upstream channel entries: **{len(entries)}**\n")
            handle.write(f"- Unique channel names: **{len(grouped)}**\n")
            handle.write("- Sort order: **A–Z**\n")
            handle.write("- Other sources / previous playlist merged: **No**\n")
            handle.write("- Stream playback verified: **No** (not part of this sync)\n")


if __name__ == "__main__":
    main()
