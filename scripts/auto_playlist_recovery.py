#!/usr/bin/env python3
"""Daily SANY IPTV playlist recovery.

Only HTTP(S) playlist candidates are considered. A candidate is promoted only
when its HLS manifest and first media segment (or a direct stream response)
are reachable from the GitHub runner. Failed candidates never cause an existing
channel to be deleted: the last published URL is retained as a fallback.
"""
from __future__ import annotations

import concurrent.futures
import datetime as dt
import json
import os
import re
import threading
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

SOURCES = [
    ("mrgify", "https://raw.githubusercontent.com/abusaeeidx/Mrgify-BDIX-IPTV/main/playlist.m3u"),
    ("saeid", "https://raw.githubusercontent.com/saeidrahmanbd/BDIX-IPTV/main/IPTV-Playlist.m3u"),
    ("shamim", "https://raw.githubusercontent.com/ShamimGraphics/IPTV/master/BDIX-IPTV.m3u8"),
    ("iptvorg_bd", "https://iptv-org.github.io/iptv/countries/bd.m3u"),
    ("iptvorg_in", "https://iptv-org.github.io/iptv/countries/in.m3u"),
    ("iptvorg_us", "https://iptv-org.github.io/iptv/countries/us.m3u"),
    ("iptvorg_gb", "https://iptv-org.github.io/iptv/countries/gb.m3u"),
]
TIMEOUT = 9
MAX_WORKERS = 24
MAX_BYTES = 96 * 1024
HEADERS = {
    "User-Agent": "Mozilla/5.0 (compatible; SANY-IPTV-HealthCheck/1.0)",
    "Accept": "*/*",
}
cache = {}
cache_lock = threading.Lock()


def fetch(url: str, byte_range: str | None = None) -> tuple[int, bytes, str]:
    headers = dict(HEADERS)
    if byte_range:
        headers["Range"] = byte_range
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=TIMEOUT) as response:
        data = response.read(MAX_BYTES)
        return response.status, data, response.headers.get("Content-Type", "")


def get_url(text: str) -> str:
    value = text.strip()
    # Fragments are client-side annotations, not part of the HTTP request.
    return urllib.parse.urldefrag(value).url


def probe(url: str) -> tuple[bool, str]:
    url = get_url(url)
    if not re.match(r"^https?://", url, re.I):
        return False, "unsupported protocol"
    try:
        status, body, content_type = fetch(url, "bytes=0-98303")
        if status not in (200, 206) or not body:
            return False, f"HTTP {status}"
        if ".m3u8" in urllib.parse.urlsplit(url).path.lower() or b"#EXTM3U" in body[:4096]:
            text = body.decode("utf-8", "replace")
            if "#EXTM3U" not in text:
                return False, "invalid HLS manifest"
            child = next((line.strip() for line in text.splitlines()
                          if line.strip() and not line.lstrip().startswith("#")), "")
            if not child:
                # A live playlist can briefly contain no segments.
                return True, "manifest reachable (no segment listed)"
            child_url = urllib.parse.urljoin(url, child)
            if ".m3u8" in urllib.parse.urlsplit(child_url).path.lower():
                code2, body2, _ = fetch(child_url, "bytes=0-98303")
                if code2 not in (200, 206) or b"#EXTM3U" not in body2[:4096]:
                    return False, "nested HLS playlist unavailable"
                text2 = body2.decode("utf-8", "replace")
                segment = next((line.strip() for line in text2.splitlines()
                                if line.strip() and not line.lstrip().startswith("#")), "")
                if not segment:
                    return True, "media playlist reachable (no segment listed)"
                child_url = urllib.parse.urljoin(child_url, segment)
            code3, body3, _ = fetch(child_url, "bytes=0-2047")
            if code3 not in (200, 206) or not body3:
                return False, f"segment HTTP {code3}"
            return True, "HLS manifest and first segment reachable"
        return True, "stream endpoint returned data"
    except urllib.error.HTTPError as exc:
        return False, f"HTTP {exc.code}"
    except urllib.error.URLError as exc:
        reason = getattr(exc, "reason", exc)
        return False, f"connection error: {reason}"
    except TimeoutError:
        return False, "timeout"
    except Exception as exc:
        return False, f"{type(exc).__name__}: {exc}"


def parse_m3u(path: Path, source: str) -> list[dict]:
    if not path.is_file():
        return []
    lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    starts = [i for i, line in enumerate(lines) if line.startswith("#EXTINF")]
    result = []
    for pos, start in enumerate(starts):
        end = starts[pos + 1] if pos + 1 < len(starts) else len(lines)
        block = [line.rstrip() for line in lines[start:end] if line.strip()]
        extinf = block[0]
        url = next((line.strip() for line in block[1:]
                    if line.strip() and not line.lstrip().startswith("#")), "")
        if not re.match(r"^https?://", url, re.I):
            continue
        match = re.search(r",\s*(.*?)\s*$", extinf)
        name = match.group(1).strip() if match else ""
        if not name:
            match = re.search(r'tvg-name="([^"]+)"', extinf, re.I)
            name = match.group(1).strip() if match else ""
        if not name:
            continue
        group = re.search(r'group-title="([^"]*)"', extinf, re.I)
        result.append({
            "block": "\n".join(block), "name": name,
            "group": group.group(1).strip() if group else "Other",
            "url": url, "source": source,
        })
    return result


def key_for(entry: dict) -> str:
    name = unicodedata.normalize("NFKD", entry["name"]).encode("ascii", "ignore").decode().lower()
    name = re.sub(r"^\s*\d+\s*[.)_-]\s*", "", name)
    name = re.sub(r"\b(2160p|1080p|720p|576p|uhd|fhd|hd|sd|4k)\b", " ", name)
    # Strip repeated numeric suffixes commonly introduced by playlist merges.
    name = re.sub(r"\s*\(\s*\d+\s*\)", " ", name)
    name = re.sub(r"\([^)]*\)", " ", name)
    name = re.sub(r"[^a-z0-9]+", "", name)
    # Preserve non-Latin channel names (for example Bangla) as stable identities.
    return name or unicodedata.normalize("NFKC", entry["name"]).casefold()


def download_sources() -> tuple[list[tuple[str, Path]], dict]:
    available = []
    counts = {}
    for name, url in SOURCES:
        path = Path(f".sany-source-{name}.m3u")
        try:
            req = urllib.request.Request(url, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=30) as response:
                data = response.read(40 * 1024 * 1024 + 1)
            if len(data) > 40 * 1024 * 1024:
                raise ValueError("source exceeds 40 MB safety limit")
            text = data.decode("utf-8-sig", "replace")
            if "#EXTM3U" not in text or "#EXTINF" not in text:
                raise ValueError("not a valid M3U playlist")
            path.write_text(text, encoding="utf-8")
            available.append((name, path))
            counts[name] = "downloaded"
            print(f"Source {name}: downloaded ({len(data)} bytes)")
        except Exception as exc:
            counts[name] = f"unavailable: {exc}"
            print(f"Source {name}: unavailable ({exc})")
    return available, counts


def main() -> None:
    custom_path = Path("playlist.custom.m3u")
    current_path = Path("playlist.m3u")
    if not custom_path.is_file() or not current_path.is_file():
        raise SystemExit("Required custom/current playlist missing; refusing to publish.")

    available, source_status = download_sources()
    if not available:
        raise SystemExit("All external sources failed; last good playlist is untouched.")

    entries = []
    source_counts = {}
    for source, path in available:
        found = parse_m3u(path, source)
        source_counts[source] = len(found)
        entries.extend(found)
    custom = parse_m3u(custom_path, "custom")
    previous = parse_m3u(current_path, "previous")
    source_counts["custom"] = len(custom)
    entries.extend(custom)
    entries.extend(previous)  # Last resort: retain the previous published URL.

    if not entries:
        raise SystemExit("No parseable entries; last good playlist is untouched.")

    # Keep every distinct URL as a candidate, grouped under one normalized name.
    grouped: dict[str, list[dict]] = {}
    names: dict[str, str] = {}
    for entry in entries:
        key = key_for(entry)
        if not key:
            continue
        names.setdefault(key, entry["name"])
        grouped.setdefault(key, [])
        url = get_url(entry["url"])
        if not any(get_url(item["url"]) == url for item in grouped[key]):
            grouped[key].append(entry)

    candidates = [(key, item) for key, items in grouped.items() for item in items]
    urls = list(dict.fromkeys(item["url"] for _, item in candidates))
    print(f"Unique channel identities: {len(grouped)}; distinct URLs to test: {len(urls)}")

    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as pool:
        futures = {pool.submit(probe, url): url for url in urls}
        for future in concurrent.futures.as_completed(futures):
            url = futures[future]
            try:
                cache[url] = future.result()
            except Exception as exc:
                cache[url] = (False, f"probe error: {exc}")

    output_entries = []
    working = 0
    retained = 0
    replaced = 0
    no_verified_alt = 0
    failed_urls = 0
    chosen_by_key = {}
    for key, items in grouped.items():
        passed = [item for item in items if cache.get(item["url"], (False, ""))[0]]
        if passed:
            # Prefer the first verified URL in source order.
            chosen = passed[0]
            working += 1
            if chosen["source"] == "previous":
                retained += 1
            elif any(x["source"] == "previous" for x in items):
                replaced += 1
        else:
            # Never delete a channel solely because GitHub's network cannot reach it.
            chosen = next((x for x in items if x["source"] == "previous"), items[0])
            no_verified_alt += 1
        chosen_by_key[key] = chosen
        output_entries.append(chosen)

    if working == 0:
        raise SystemExit("No candidate passed the remote probe; refusing to replace last good playlist.")

    # Stable channel ordering: candidates appear in source order; unique names only.
    header = "#EXTM3U"
    first_source = next((p for n, p in available if n == "mrgify"), available[0][1])
    first_lines = first_source.read_text(encoding="utf-8", errors="replace").splitlines()
    if first_lines and first_lines[0].startswith("#EXTM3U"):
        header = first_lines[0]

    output = header + "\n\n" + "\n\n".join(item["block"] for item in output_entries) + "\n"
    temp_path = current_path.with_suffix(".m3u.tmp")
    temp_path.write_text(output, encoding="utf-8")
    if temp_path.stat().st_size < 100:
        raise SystemExit("Generated playlist is unexpectedly small; refusing to publish.")
    temp_path.replace(current_path)

    # Publish a companion manifest containing every candidate URL per channel.
    # The Android TV player uses this map to try backup URLs without showing
    # duplicate channel tiles. Put the selected primary URL first, then reachable
    # candidates, then remaining candidates as last-resort runtime fallbacks.
    manifest_channels = []
    for key, items in grouped.items():
        primary = chosen_by_key[key]
        ordered_items = [primary] + [
            item for item in sorted(
                items,
                key=lambda item: (
                    not cache.get(item["url"], (False, ""))[0],
                    item["source"] == "previous",
                ),
            )
            if get_url(item["url"]) != get_url(primary["url"])
        ]
        candidate_urls = []
        for item in ordered_items:
            candidate_url = get_url(item["url"])
            if candidate_url.startswith(("http://", "https://")) and candidate_url not in candidate_urls:
                candidate_urls.append(candidate_url)
        if candidate_urls:
            manifest_channels.append({
                "key": key,
                "name": primary["name"],
                "group": primary["group"],
                "urls": candidate_urls[:8],
            })

    failover_manifest = {
        "version": 1,
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "channels": manifest_channels,
    }
    manifest_path = Path("playlist.failover.json")
    manifest_tmp = manifest_path.with_suffix(".json.tmp")
    manifest_tmp.write_text(json.dumps(failover_manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    if not manifest_channels:
        raise SystemExit("Failover manifest is empty; refusing to publish.")
    manifest_tmp.replace(manifest_path)

    for url, (ok, detail) in cache.items():
        if not ok:
            failed_urls += 1
    report = {
        "checked_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "unique_channels": len(output_entries),
        "channels_with_verified_candidate": working,
        "channels_retained_without_verified_candidate": no_verified_alt,
        "channels_switched_from_previous_url": replaced,
        "distinct_urls_tested": len(cache),
        "failed_urls": failed_urls,
        "source_status": source_status,
        "source_entry_counts": source_counts,
        "note": "A GitHub runner probe is not a guarantee of playback in Bangladesh; ISP/region restrictions can differ.",
    }
    Path("playlist-health-report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print("\nSANY IPTV daily recovery summary")
    print(f"Unique channels published: {len(output_entries)}")
    print(f"Channels with a reachable candidate: {working}")
    print(f"Channels retained without a verified alternative: {no_verified_alt}")
    print(f"Channels switched from their previous URL: {replaced}")
    print(f"Distinct URLs tested: {len(cache)}; failed probes: {failed_urls}")
    print("Important: GitHub runner reachability is only a network probe, not proof of playback on every ISP.")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("## SANY IPTV daily channel recovery\n\n")
            handle.write(f"- Unique channels published: **{len(output_entries)}**\n")
            handle.write(f"- Channels with a reachable candidate: **{working}**\n")
            handle.write(f"- Retained without verified alternative: **{no_verified_alt}**\n")
            handle.write(f"- Switched from previous URL: **{replaced}**\n")
            handle.write(f"- Distinct URLs tested: **{len(cache)}**; failed probes: **{failed_urls}**\n\n")
            handle.write("> GitHub runner reachability is not proof of playback on every ISP/region.\n")


if __name__ == "__main__":
    main()
