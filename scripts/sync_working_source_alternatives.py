#!/usr/bin/env python3
"""Append working, non-duplicate alternatives from the approved source playlist.

Existing playlist entries are never removed. Only exact, explicitly approved
channel-name matches are considered. Managed alternatives are refreshed only
when the replacement stream passes the same HTTP reachability check.
"""
from __future__ import annotations

import concurrent.futures
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

ROOT = Path(__file__).resolve().parent.parent
PLAYLIST = ROOT / "playlist.m3u"
SOURCE_CONFIG = [
    ("https://raw.githubusercontent.com/shidul100/Iptv/refs/heads/main/playlist.m3u",
     {"a sports", "dangal", "jalsha movies", "eurosport 1 (1080p)", "eurosport 2"}),
    ("https://raw.githubusercontent.com/abusaeeidx/Mrgify-BDIX-IPTV/refs/heads/main/playlist.m3u",
     {"cnn", "sangeet bangla", "goal tv", "cowboy movie channel"}),
]
MARKER = "# SANY-SOURCE-ALT: "
TIMEOUT = 12
USER_AGENT = "SANY-IPTV-Source-Alternative-Checker/1.0"


def read_url(url: str) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, "Accept": "*/*"})
    with urllib.request.urlopen(req, timeout=TIMEOUT) as response:
        return response.read()


def parse_entries(text: str):
    entries = []
    extinf = None
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("#EXTINF"):
            extinf = line
        elif extinf and line.lower().startswith(("http://", "https://")):
            name = extinf.rsplit(",", 1)[-1].strip() if "," in extinf else "Unknown"
            entries.append({"name": name, "extinf": extinf, "url": line})
            extinf = None
    return entries


def reachable(item):
    url = item["url"]
    parsed = urlparse(url)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        return False
    req = urllib.request.Request(
        url,
        headers={"User-Agent": USER_AGENT, "Accept": "*/*", "Range": "bytes=0-4095"},
    )
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as response:
            code = response.getcode()
            sample = response.read(4096)
            ctype = response.headers.get("Content-Type", "").lower()
            final_path = urlparse(response.geturl()).path.lower()
        if code not in (200, 206) or not sample or "text/html" in ctype:
            return False
        sample = sample.lstrip(b"\xef\xbb\xbf \t\r\n").lower()
        if final_path.endswith((".m3u8", ".m3u")) and b"#extm3u" not in sample:
            return False
        return True
    except (urllib.error.URLError, TimeoutError, OSError, ValueError):
        return False


def alternative_extinf(extinf: str, source_name: str) -> str:
    prefix, sep, _ = extinf.rpartition(",")
    if not sep:
        return extinf + " (Alternative)"
    return prefix + "," + source_name + " (Alternative)"


def main():
    original = PLAYLIST.read_text(encoding="utf-8-sig")
    candidates = []
    source_errors = []
    for source_url, approved_names in SOURCE_CONFIG:
        try:
            source_text = read_url(source_url).decode("utf-8-sig", errors="replace")
            source_entries = parse_entries(source_text)
            candidates.extend(
                item for item in source_entries
                if item["name"].strip().casefold() in approved_names
            )
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            source_errors.append(f"{source_url}: {exc}")
    if not candidates:
        details = "; ".join(source_errors) or "no exact approved channel names found"
        raise SystemExit(f"No approved source channels found; playlist left unchanged ({details}).")

    # Keep only the first reachable URL for each approved channel name.
    by_name = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        checks = list(pool.map(reachable, candidates))
    for item, ok in zip(candidates, checks):
        key = item["name"].strip().casefold()
        if ok and key not in by_name:
            by_name[key] = item

    lines = original.splitlines()
    managed = {}
    for i, line in enumerate(lines):
        if line.startswith(MARKER):
            key = line[len(MARKER):].strip().casefold()
            if i + 2 < len(lines) and lines[i + 1].startswith("#EXTINF"):
                managed[key] = i

    changed = False
    existing_urls = {
        line.strip().split("#", 1)[0]
        for line in lines
        if line.strip().lower().startswith(("http://", "https://"))
    }
    for key, item in by_name.items():
        marker = MARKER + item["name"].strip()
        extinf = alternative_extinf(item["extinf"], item["name"].strip())
        if key in managed:
            idx = managed[key]
            old_url = lines[idx + 2].strip() if idx + 2 < len(lines) else ""
            if old_url != item["url"]:
                lines[idx + 1] = extinf
                if idx + 2 < len(lines):
                    lines[idx + 2] = item["url"]
                else:
                    lines.append(item["url"])
                changed = True
            continue
        if item["url"].split("#", 1)[0] in existing_urls:
            continue
        lines.extend(["", marker, extinf, item["url"]])
        existing_urls.add(item["url"].split("#", 1)[0])
        changed = True

    if changed:
        PLAYLIST.write_text("\n".join(lines).rstrip() + "\n", encoding="utf-8")
        print("Added/refreshed only source alternatives that passed the HTTP check.")
    else:
        print("No new working, non-duplicate alternatives; playlist unchanged.")
    print("Working approved source channels:", ", ".join(
        item["name"] for item in by_name.values()
    ) or "none")
    if source_errors:
        print("Source fetch warnings:", "; ".join(source_errors))


if __name__ == "__main__":
    main()
