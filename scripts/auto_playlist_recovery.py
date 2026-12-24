#!/usr/bin/env python3
"""Merge SANY playlists and discover verified public fallback streams.

The custom playlist is persistent and read-only here. Fallback discovery is
limited to publicly accessible M3U sources. It never bypasses logins, DRM,
subscriptions, geo restrictions, or HTTP access controls.
"""
from __future__ import annotations

import concurrent.futures
import datetime as dt
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import defaultdict
from pathlib import Path

SOURCE_URL = "https://raw.githubusercontent.com/abusaeeidx/Mrgify-BDIX-IPTV/main/playlist.m3u"
CUSTOM_PATH = Path("playlist.custom.m3u")
TIMEOUT = 12
MAX_BYTES = 60 * 1024 * 1024
WORKERS = 28
MAX_BACKUPS = 3
HEADERS = {
    "User-Agent": "Mozilla/5.0 (compatible; SANY-IPTV-Public-Fallback/3.0)",
    "Accept": "*/*",
    "Cache-Control": "no-cache",
}
# Public playlist collections. Candidates are not trusted until individually tested.
CANDIDATE_SOURCES = [
    {
        "name": "BDIX-IPTV Master",
        "url": "https://raw.githubusercontent.com/saeidrahmanbd/BDIX-IPTV/main/IPTV-Playlist.m3u",
    },
    {
        "name": "BDIX-IPTV International",
        "url": "https://raw.githubusercontent.com/saeidrahmanbd/BDIX-IPTV/main/International-Playlist.m3u",
    },
    {
        "name": "iptv-org public free channels",
        "url": "https://iptv-org.github.io/iptv/index.m3u",
    },
    {
        "name": "Free-TV official free-to-air collection",
        "url": "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8",
    },
]


def fetch_text(url: str) -> str:
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=TIMEOUT) as response:
        data = response.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise ValueError(f"source exceeds {MAX_BYTES // (1024 * 1024)} MB safety limit: {url}")
    text = data.decode("utf-8-sig", "replace")
    if "#EXTM3U" not in text or "#EXTINF" not in text:
        raise ValueError(f"source did not return a valid M3U: {url}")
    return text


def channel_key(raw_name: str) -> str:
    name = raw_name.casefold()
    name = re.sub(r"^\s*\d+\s*[.)_-]\s*", "", name)
    name = re.sub(r"\b(2160p|1080p|720p|576p|uhd|fhd|hd|sd|4k)\b", " ", name)
    name = re.sub(r"\s*\(\s*\d+\s*\)", " ", name)
    name = re.sub(r"\([^)]*\)", " ", name)
    compact = re.sub(r"[^a-z0-9]+", "", name)
    return compact or raw_name.casefold()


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
    return entries


def unique_entries(entries: list[dict]) -> list[dict]:
    result, seen = [], set()
    for item in entries:
        key = channel_key(item["name"])
        if key and key not in seen:
            seen.add(key)
            result.append(item)
    return result


def probe_url(url: str, depth: int = 0) -> tuple[bool, str]:
    """Check public HTTP reachability and HLS/DASH playlist structure."""
    clean_url = urllib.parse.urldefrag(url)[0]
    parsed = urllib.parse.urlparse(clean_url)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        return False, "invalid URL"
    req = urllib.request.Request(clean_url, headers={**HEADERS, "Range": "bytes=0-8191"})
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as response:
            code = response.getcode()
            sample = response.read(8192)
            content_type = response.headers.get("Content-Type", "").lower()
            final_url = response.geturl()
        if code not in (200, 206) or not sample:
            return False, f"HTTP {code} / empty response"
        body = sample.lstrip(b"\xef\xbb\xbf \t\r\n")
        path = urllib.parse.urlparse(final_url).path.lower()
        if "text/html" in content_type or body.lower().startswith((b"<!doctype html", b"<html")):
            return False, "HTML page, not a stream"
        is_hls = path.endswith((".m3u8", ".m3u")) or "mpegurl" in content_type
        if is_hls:
            if b"#EXTM3U" not in body[:1024].upper():
                return False, "invalid HLS playlist"
            if depth < 1:
                first_uri = next((line.strip() for line in body.decode("utf-8", "ignore").splitlines()
                                  if line.strip() and not line.lstrip().startswith("#")), "")
                if first_uri:
                    child = urllib.parse.urljoin(final_url, first_uri)
                    # Verify one child playlist or media segment; do not recurse indefinitely.
                    ok, detail = probe_url(child, depth + 1)
                    if not ok:
                        return False, f"HLS child failed: {detail}"
        if path.endswith(".mpd") and b"<mpd" not in body.lower():
            return False, "invalid DASH manifest"
        return True, f"HTTP {code}; stream endpoint responded"
    except urllib.error.HTTPError as exc:
        # In particular, 401/403/451 are never bypassed.
        return False, f"HTTP {exc.code}"
    except (urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
        return False, f"{type(exc).__name__}: {str(exc)[:120]}"
    except Exception as exc:
        return False, f"{type(exc).__name__}: {str(exc)[:120]}"


def build_candidate_index() -> tuple[dict, list]:
    index = defaultdict(list)
    source_results = []
    for source in CANDIDATE_SOURCES:
        try:
            entries = parse_entries(fetch_text(source["url"]))
            for item in entries:
                key = channel_key(item["name"])
                if key:
                    candidate = {**item, "source": source["name"]}
                    if all(old["url"] != item["url"] for old in index[key]):
                        index[key].append(candidate)
            source_results.append({
                "name": source["name"], "url": source["url"],
                "status": "loaded", "entries": len(entries),
            })
        except Exception as exc:
            source_results.append({
                "name": source["name"], "url": source["url"],
                "status": "unavailable", "detail": f"{type(exc).__name__}: {str(exc)[:160]}",
            })
            print(f"Candidate source unavailable: {source['name']}: {exc}")
    return index, source_results


def check_one(item: dict) -> dict:
    ok, detail = probe_url(item["url"])
    return {"name": item["name"], "key": channel_key(item["name"]),
            "url": item["url"], "working": ok, "detail": detail}


def main() -> None:
    upstream_entries = parse_entries(fetch_text(SOURCE_URL))
    if not upstream_entries:
        raise SystemExit("Upstream playlist contains no valid channels.")
    custom_entries = parse_entries(CUSTOM_PATH.read_text(encoding="utf-8-sig")) if CUSTOM_PATH.exists() else []
    merged = unique_entries(upstream_entries + custom_entries)
    merged.sort(key=lambda item: (item["name"].casefold(), item["url"].casefold()))

    candidate_index, source_report = build_candidate_index()

    # Test current endpoints first. Failed and healthy endpoints both get a
    # limited number of verified backups, so the app can fail over later.
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as pool:
        current_results = list(pool.map(check_one, merged))

    backup_jobs = []
    for item, current in zip(merged, current_results):
        candidates = candidate_index.get(current["key"], [])
        candidates = [candidate for candidate in candidates if candidate["url"] != item["url"]]
        # Avoid testing many mirrors from the same host; keep source diversity.
        chosen, seen_hosts = [], set()
        for candidate in candidates:
            host = urllib.parse.urlparse(candidate["url"]).netloc.casefold()
            if host and host not in seen_hosts:
                seen_hosts.add(host)
                chosen.append(candidate)
            if len(chosen) >= MAX_BACKUPS:
                break
        for candidate in chosen:
            backup_jobs.append((current["key"], candidate))

    def check_backup(job):
        key, candidate = job
        ok, detail = probe_url(candidate["url"])
        return key, {**candidate, "working": ok, "detail": detail}

    verified_backups = defaultdict(list)
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as pool:
        for key, result in pool.map(check_backup, backup_jobs):
            if result["working"]:
                verified_backups[key].append(result)

    current_by_key = {row["key"]: row for row in current_results}
    metadata = {channel_key(item["name"]): item for item in merged}
    manifest_channels = []
    report_rows = []
    for key in sorted(metadata, key=lambda value: metadata[value]["name"].casefold()):
        item = metadata[key]
        current = current_by_key[key]
        backups = verified_backups.get(key, [])
        urls = []
        if not current["working"]:
            urls.extend(row["url"] for row in backups)
        urls.append(item["url"])
        if current["working"]:
            urls.extend(row["url"] for row in backups)
        urls = list(dict.fromkeys(urls))[:1 + MAX_BACKUPS]
        manifest_channels.append({
            "key": key,
            "name": item["name"],
            "group": item["group"],
            "urls": urls,
        })
        report_rows.append({
            "name": item["name"],
            "current_url": item["url"],
            "current_status": "Working" if current["working"] else "Offline/Error/Restricted",
            "current_detail": current["detail"],
            "verified_backup_count": len(backups),
            "verified_backups": [
                {"url": row["url"], "source": row["source"], "detail": row["detail"]}
                for row in backups
            ],
            "fallback_found": bool(backups),
        })

    # Keep the public playlist's one-URL-per-EXTINF format unchanged.
    output = "#EXTM3U\n\n" + "\n\n".join(item["block"] for item in merged) + "\n"
    playlist_path = Path("playlist.m3u")
    temp_path = playlist_path.with_suffix(".m3u.tmp")
    temp_path.write_text(output, encoding="utf-8")
    if temp_path.stat().st_size < 100:
        raise SystemExit("Generated playlist is unexpectedly small; refusing to publish.")
    temp_path.replace(playlist_path)

    manifest = {
        "version": 1,
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "primary_source": SOURCE_URL,
        "custom_source": str(CUSTOM_PATH),
        "candidate_sources": source_report,
        "channels": manifest_channels,
    }
    Path("playlist.failover.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    counts = {
        "total": len(merged),
        "current_working": sum(row["working"] for row in current_results),
        "current_failed": sum(not row["working"] for row in current_results),
        "channels_with_verified_backups": sum(bool(verified_backups.get(row["key"])) for row in current_results),
        "verified_backup_urls": sum(len(rows) for rows in verified_backups.values()),
        "unresolved_failed_channels": sum(
            not row["working"] and not verified_backups.get(row["key"]) for row in current_results
        ),
    }
    report = {
        "checked_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "counts": counts,
        "upstream_entries": len(upstream_entries),
        "custom_entries": len(custom_entries),
        "merged_unique_channels": len(merged),
        "custom_file_overwritten": False,
        "candidate_sources": source_report,
        "results": report_rows,
        "policy": "Only publicly reachable candidate streams that pass HTTP and basic HLS/DASH checks are added. No login, DRM, paywall, geo-block, or HTTP 401/403/451 bypass.",
        "limitations": "A successful probe is a reachability/manifest check, not a guarantee of sustained playback, audio, or regional availability.",
    }
    Path("playlist-health-report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    print("SANY IPTV fallback discovery complete.")
    for key, value in counts.items():
        print(f"{key}: {value}")
    print(f"Candidate sources loaded: {sum(row['status'] == 'loaded' for row in source_report)}/{len(source_report)}")
    print("playlist.custom.m3u was read only and not overwritten.")

    summary = __import__("os").environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("## SANY IPTV verified public fallback scan\n\n")
            for key, value in counts.items():
                handle.write(f"- {key.replace('_', ' ').title()}: **{value}**\n")
            handle.write("- Custom playlist overwritten: **No**\n")
            handle.write("- Restricted access bypass attempted: **No**\n")
            handle.write("- Playback guarantee: **No; endpoint/manifest probe only**\n")


if __name__ == "__main__":
    main()
