#!/usr/bin/env python3
"""Preserve the SANY IPTV channel inventory and refresh verified stream URLs.

The existing playlist.m3u is the canonical channel inventory. This job merges
upstream, imported, and custom entries without dropping existing channels or
overwriting playlist.custom.m3u. A changed URL from the primary upstream may
replace a healthy URL only after the new URL passes public playback-manifest
probes. Failed URLs may use any verified public alternative.
"""
from __future__ import annotations

import base64
import concurrent.futures
import datetime as dt
import gzip
import json
import re
import urllib.error
import urllib.parse
import urllib.request
from collections import defaultdict
from pathlib import Path

SOURCE_URL = "https://raw.githubusercontent.com/abusaeeidx/Mrgify-BDIX-IPTV/main/playlist.m3u"
PLAYLIST_PATH = Path("playlist.m3u")
CUSTOM_PATH = Path("playlist.custom.m3u")
IMPORTED_PATH = Path("playlist.imported.m3u.gz.b64")
MANIFEST_PATH = Path("playlist.failover.json")
TIMEOUT = 12
MAX_BYTES = 60 * 1024 * 1024
WORKERS = 28
MAX_CANDIDATES_PER_CHANNEL = 30
HEADERS = {
    "User-Agent": "Mozilla/5.0 (compatible; SANY-IPTV-Public-Fallback/4.0)",
    "Accept": "*/*",
    "Cache-Control": "no-cache",
}
CANDIDATE_SOURCES = [
    {
        "name": "iptv-org Bangladesh country playlist",
        "url": "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/bd.m3u",
    },
    {
        "name": "iptv-org India country playlist",
        "url": "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/in.m3u",
    },
    {
        "name": "stazeng public Bangladesh IPTV playlist",
        "url": "https://raw.githubusercontent.com/stazeng/iptv-channels/master/streams/bd.m3u",
    },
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
    name = re.sub(r"^\s*\[[^\]]+\]\s*", "", name)
    name = re.sub(r"^\s*\d+\s*[.)_-]\s*", "", name)
    name = re.sub(r"\b(2160p|1080p|720p|576p|uhd|fhd|hd|sd|4k)\b", " ", name)
    name = re.sub(r"\s*\(\s*\d+\s*\)", " ", name)
    name = re.sub(r"\([^)]*\)", " ", name)
    compact = re.sub(r"[^a-z0-9]+", "", name)
    return compact or raw_name.casefold()

# Explicit aliases cover common broadcaster spellings/abbreviations only.
# Matching aliases never creates a channel; it only lets the recovery job
# consider an alternative URL for the same existing inventory entry.
CHANNEL_ALIAS_GROUPS = (
    ("btvctg", "btvchattogram", "btvchittagong"),
    ("ekusheetv", "ekushe etv", "ekushey tv", "ekushey etv"),
    ("maasranga", "maasranga tv", "maasranga hd"),
    ("news24bd", "news24", "news24 tv", "news 24"),
    ("nhkworld", "nhk world", "nhk world japan"),
    ("foxbusiness", "fox business"),
    ("cp24", "cp 24"),
    ("pix11", "pix 11"),
    ("historytv", "history tv", "history"),
    ("willowtv", "willow tv", "willow"),
    ("atnnews", "atn news"),
    ("banglavision", "bangla vision"),
    ("boishakhitv", "boishakhi tv"),
    ("nagoriktv", "nagorik tv"),
    ("metv", "me tv"),
    ("jalshamovies", "jalsha movies"),
    ("amctv", "amc tv"),
    ("cnbctv", "cnbc tv"),
    ("foxnews", "fox news"),
    ("msnbc", "msnbc news"),
    ("fox5", "fox 5"),
    ("geoe nt", "geo ent", "geo entertainment"),
    ("republictvbharat", "republic tv bharat", "republic bharat"),
    ("starsports2", "star sports 2", "star sports 2 hd"),
)

def channel_match_keys(raw_name: str) -> set[str]:
    key = channel_key(raw_name)
    for group in CHANNEL_ALIAS_GROUPS:
        normalized = {channel_key(alias) for alias in group}
        if key in normalized:
            return normalized
    return {key}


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
        # Split on the last comma outside quoted attributes. Logo URLs may
        # contain commas (for example image resizing query strings).
        quoted = False
        separators = []
        for index, char in enumerate(extinf):
            if char == '"':
                quoted = not quoted
            elif char == ',' and not quoted:
                separators.append(index)
        name = extinf[separators[-1] + 1:].strip() if separators else ""
        if not name:
            match = re.search(r'tvg-name="([^"]+)"', extinf, re.I)
            name = match.group(1).strip() if match else ""
        if not name:
            continue
        group = re.search(r'group-title="([^"]*)"', extinf, re.I)
        entries.append({
            "name": name,
            "key": channel_key(name),
            "group": group.group(1).strip() if group else "Other",
            "url": url,
            "extinf": extinf,
        })
    return entries


def classify_channel_group(name: str, current_group: str = "") -> str:
    """Normalize every channel into the app's canonical content categories."""
    n = re.sub(r"^\\s*\\[(?:BD|IN|UK|US)\\]\\s*", "", name, flags=re.I).casefold()
    compact = re.sub(r"[^a-z0-9]+", "", n)
    if any(k in compact for k in ("sonyyay", "sonyatth", "cartoon", "nickjr", "nickelodeon",
        "discoverykids", "disneyjunior", "disneyxd", "hungama", "pogo", "baby", "kidstv",
        "cartoonnetwork", "animax", "toonami", "chutti", "superhungama")):
        return "Kids"
    if any(k in compact for k in ("tencricket", "tensports", "starsports", "sports18",
        "espn", "foxsports", "willow", "skysports", "bein", "eurosport", "ptvsports",
        "gazitv", "tensports", "sonysports", "sonyten", "dazn", "cricket", "football",
        "sport", "wwe", "ufc")):
        return "Sports"
    if any(k in compact for k in ("bbcnews", "cnn", "aljazeera", "reuters", "ndtv",
        "abpnews", "aajtak", "zeeNews".casefold(), "timesnow", "news18", "republic",
        "wion", "skynews", "foxnews", "cnbc", "bloomberg", "atnnews", "somoy",
        "jamuna", "ekattor", "independent", "channel24", "news")):
        return "News"
    if any(k in compact for k in ("bbcearth", "discovery", "natgeo", "nationalgeographic",
        "animalplanet", "history", "wild", "science", "documentary", "travelxp",
        "knowledge", "smithsonian")):
        return "Documentary"
    if any(k in compact for k in ("sonymax", "sonymax2", "sonypix", "movies",
        "movie", "cinema", "flix", "starjalsha", "jalshamovies", "zeeclassic",
        "hbo", "cinemax", "colorscineplex")):
        return "Movies"
    if any(k in compact for k in ("music", "mtv", "vh1", "9xm", "b4u music",
        "zoomtv", "mastiii", "sound")):
        return "Music"
    if any(k in compact for k in ("religious", "islam", "peace tv", "madani",
        "quran", "iqra", "christ", "church", "gospel", "hindu", "bhakti")):
        return "Religious"
    if any(k in compact for k in ("sonyentertainment", "sonysab", "sonypal",
        "sonyath", "colors", "zee", "starplus", "starjalsha", "starbharat",
        "andtv", "suntv", "vijaytv", "ntv", "rtv", "atnbangla", "channeli",
        "maasranga", "nagorik", "banglavision", "boishakhi", "mytv", "anandatv",
        "entertainment", "serial", "drama", "comedy")):
        return "Entertainment"
    if any(k in compact for k in ("education", "educational", "university", "learning")):
        return "Education"
    # Preserve meaningful upstream classifications, but collapse noisy labels.
    g = (current_group or "").strip()
    if g.casefold() in {"kids", "sports", "news", "movies", "entertainment",
                        "music", "documentary", "education", "religious", "general"}:
        return g.title()
    if g.casefold() in {"live event", "live events", "event"}:
        return "Sports"
    return "General"


def set_group_title(extinf: str, group: str) -> str:
    if re.search(r'group-title="[^"]*"', extinf, re.I):
        return re.sub(r'group-title="[^"]*"', f'group-title="{group}"', extinf, count=1, flags=re.I)
    return re.sub(r"^#EXTINF:([^,]*),", rf'#EXTINF:\\1 group-title="{group}",', extinf, count=1)


def unique_entries(entries: list[dict]) -> list[dict]:
    """Keep the first entry for each normalized channel name or stream URL."""
    result, seen_names, seen_urls = [], set(), set()
    for item in entries:
        key = channel_key(item["name"])
        url_key = urllib.parse.urldefrag(item["url"])[0].rstrip("/")
        if not key or key in seen_names or url_key in seen_urls:
            continue
        seen_names.add(key)
        seen_urls.add(url_key)
        result.append(item)
    return result


def probe_url(url: str, depth: int = 0) -> tuple[bool, str]:
    """Check public HTTP reachability and basic HLS/DASH structure."""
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
                    ok, detail = probe_url(child, depth + 1)
                    if not ok:
                        return False, f"HLS child failed: {detail}"
        if path.endswith(".mpd") and b"<mpd" not in body.lower():
            return False, "invalid DASH manifest"
        return True, f"HTTP {code}; stream endpoint responded"
    except urllib.error.HTTPError as exc:
        # Never bypass 401/403/451 or any other access restriction.
        return False, f"HTTP {exc.code}"
    except (urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
        return False, f"{type(exc).__name__}: {str(exc)[:120]}"
    except Exception as exc:
        return False, f"{type(exc).__name__}: {str(exc)[:120]}"


def load_previous_manifest() -> dict:
    if not MANIFEST_PATH.exists():
        return {}
    try:
        data = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
        return {row.get("key"): row for row in data.get("channels", []) if row.get("key")}
    except Exception as exc:
        print(f"Previous manifest ignored: {exc}")
        return {}


def load_source(url: str, name: str) -> tuple[list[dict], dict]:
    try:
        entries = parse_entries(fetch_text(url))
        return entries, {"name": name, "url": url, "status": "loaded", "entries": len(entries)}
    except Exception as exc:
        return [], {"name": name, "url": url, "status": "unavailable",
                    "detail": f"{type(exc).__name__}: {str(exc)[:160]}"}


def main() -> None:
    # Keep the current inventory, then merge refreshed upstream, imported
    # archive, and persistent custom channels. Existing entries have priority.
    existing = parse_entries(PLAYLIST_PATH.read_text(encoding="utf-8-sig")) if PLAYLIST_PATH.exists() else []
    primary_result = load_source(SOURCE_URL, "Primary upstream")
    primary = primary_result[0]

    imported = []
    imported_report = {"name": "User uploaded playlist archive", "url": str(IMPORTED_PATH),
                       "status": "unavailable", "entries": 0}
    if IMPORTED_PATH.exists():
        try:
            packed = base64.b64decode(IMPORTED_PATH.read_text(encoding="ascii").strip(), validate=True)
            imported_text = gzip.decompress(packed).decode("utf-8-sig", "replace")
            imported = parse_entries(imported_text)
            imported_report = {"name": "User uploaded playlist archive", "url": str(IMPORTED_PATH),
                               "status": "loaded", "entries": len(imported)}
        except Exception as exc:
            raise SystemExit(f"Imported playlist archive could not be decoded: {exc}")

    custom = parse_entries(CUSTOM_PATH.read_text(encoding="utf-8-sig")) if CUSTOM_PATH.exists() else []
    existing_unique = unique_entries(existing)
    after_primary = unique_entries(existing_unique + primary)
    after_imported = unique_entries(after_primary + imported)
    baseline = unique_entries(after_imported + custom)
    primary_added = len(after_primary) - len(existing_unique)
    imported_added = len(after_imported) - len(after_primary)
    custom_added = len(baseline) - len(after_imported)

    if not baseline:
        raise SystemExit("No existing or source channels found; refusing to publish an empty playlist.")

    expected_keys = [item["key"] for item in baseline]
    if len(expected_keys) != len(set(expected_keys)):
        raise SystemExit("Duplicate channel keys detected; refusing to publish.")

    # Normalize categories for the complete merged inventory on every sync.\n    for item in baseline:\n        item["group"] = classify_channel_group(item["name"], item["group"])\n        item["extinf"] = set_group_title(item["extinf"], item["group"])\n\n    previous_manifest = load_previous_manifest()

    # Refresh public candidate feeds every run for automatic fallback recovery.
    source_results = [
        primary_result,
        (imported, imported_report),
        (custom, {"name": "Persistent custom channels", "url": str(CUSTOM_PATH),
                  "status": "loaded" if CUSTOM_PATH.exists() else "missing", "entries": len(custom)}),
    ]
    source_results.extend(load_source(row["url"], row["name"]) for row in CANDIDATE_SOURCES)
    source_entries = []
    source_report = []
    for entries, report in source_results:
        source_entries.extend(entries)
        source_report.append(report)

    candidate_index = defaultdict(list)
    for item in source_entries:
        candidate = {
            "url": item["url"],
            "source": next((r["name"] for e, r in source_results if item in e), "Public playlist"),
        }
        for match_key in channel_match_keys(item["name"]):
            candidate_index[match_key].append(candidate)

    current_results = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as pool:
        current_results = list(pool.map(lambda item: probe_url(item["url"]), baseline))

    # Re-test changed primary-upstream URLs even when the current URL works.
    # For a healthy channel, only the primary upstream can trigger a refresh;
    # if its new URL fails validation, retain the current working URL.
    # For a failed channel, consider all public sources and prior verified fallbacks.
    candidate_jobs = []
    for item, (working, detail) in zip(baseline, current_results):
        candidates = []
        for match_key in channel_match_keys(item["name"]):
            for candidate in candidate_index.get(match_key, []):
                if candidate["url"] == item["url"]:
                    continue
                if working and candidate["source"] != "Primary upstream":
                    continue
                if all(x["url"] != candidate["url"] for x in candidates):
                    candidates.append(candidate)
        if not working:
            old = previous_manifest.get(item["key"], {})
            for url in old.get("urls", []):
                if url != item["url"] and all(x["url"] != url for x in candidates):
                    candidates.append({"url": url, "source": "Previously verified fallback"})
        # Preserve source order (primary upstream first) and test distinct URLs.
        selected = candidates[:MAX_CANDIDATES_PER_CHANNEL]
        candidate_jobs.extend((item["key"], candidate) for candidate in selected)

    def check_candidate(job):
        key, candidate = job
        ok, detail = probe_url(candidate["url"])
        return key, {**candidate, "working": ok, "detail": detail}

    verified = defaultdict(list)
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as pool:
        for key, result in pool.map(check_candidate, candidate_jobs):
            if result["working"]:
                verified[key].append(result)

    # Deterministic order: prefer the first verified candidate. For healthy
    # channels this list contains only a changed primary-upstream URL.
    replacement_by_key = {}
    report_rows = []
    manifest_channels = []
    output_blocks = []
    for item, (working, detail) in zip(baseline, current_results):
        current_url = item["url"]
        replacement = verified[item["key"]][0] if verified[item["key"]] else None
        final_url = replacement["url"] if replacement else current_url
        output_blocks.append(item["extinf"] + "\n" + final_url)

        urls = [final_url]
        if replacement:
            urls.append(current_url)
            replacement_by_key[item["key"]] = replacement
        manifest_channels.append({
            "key": item["key"],
            "name": item["name"],
            "group": item["group"],
            "urls": list(dict.fromkeys(urls)),
        })
        report_rows.append({
            "name": item["name"],
            "key": item["key"],
            "previous_url": current_url,
            "current_status": "Working" if working else "Offline/Error/Restricted",
            "current_detail": detail,
            "replacement_url": final_url if replacement else None,
            "replacement_source": replacement["source"] if replacement else None,
            "replacement_verified": bool(replacement),
            "url_update_reason": (
                "verified primary upstream URL refresh" if replacement and working
                else "verified public fallback for failed URL" if replacement
                else None
            ),
        })

    output = "#EXTM3U\n\n" + "\n\n".join(output_blocks) + "\n"
    temp_path = PLAYLIST_PATH.with_suffix(".m3u.tmp")
    temp_path.write_text(output, encoding="utf-8")
    if temp_path.stat().st_size < 100:
        raise SystemExit("Generated playlist is unexpectedly small; refusing to publish.")
    temp_path.replace(PLAYLIST_PATH)

    # Hard guard: exact same channel count and exact same normalized channel set.
    published = parse_entries(PLAYLIST_PATH.read_text(encoding="utf-8"))
    published_keys = [row["key"] for row in published]
    if len(published_keys) != len(baseline) or set(published_keys) != set(expected_keys):
        raise SystemExit("Channel inventory changed unexpectedly; refusing successful completion.")
    if len(published_keys) != len(set(published_keys)):
        raise SystemExit("Duplicate channels detected after generation.")

    manifest = {
        "version": 1,
        "generated_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "primary_source": SOURCE_URL,
        "custom_source": str(CUSTOM_PATH),
        "channel_inventory_policy": "Merge existing inventory, refreshed primary upstream, imported archive, and custom playlist; deduplicate by normalized channel name and stream URL.",
        "replacement_policy": "A changed URL from the primary upstream may refresh a healthy channel only after HTTP/HLS/DASH validation; if validation fails, keep the current working URL. Failed URLs may use any verified public alternative.",
        "candidate_sources": source_report,
        "channels": manifest_channels,
    }
    MANIFEST_PATH.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    counts = {
        "total_channels_after_merge": len(baseline),
        "new_channels_from_primary_upstream": primary_added,
        "new_channels_from_uploaded_archive": imported_added,
        "new_channels_from_custom_playlist": custom_added,
        "working_original_urls": sum(ok for ok, _ in current_results),
        "failed_original_urls": sum(not ok for ok, _ in current_results),
        "failed_channels_replaced": sum(
            not current_results[i][0] and baseline[i]["key"] in replacement_by_key
            for i in range(len(baseline))
        ),
        "working_channels_url_refreshed": sum(
            current_results[i][0] and baseline[i]["key"] in replacement_by_key
            for i in range(len(baseline))
        ),
        "failed_channels_without_public_alternative": sum(
            not current_results[i][0] and baseline[i]["key"] not in replacement_by_key
            for i in range(len(baseline))
        ),
        "duplicate_channels": len(published_keys) - len(set(published_keys)),
    }
    report = {
        "checked_at_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "counts": counts,
        "candidate_sources": source_report,
        "results": report_rows,
        "custom_file_overwritten": False,
        "policy": "Existing, primary upstream, imported archive, and custom entries are merged without duplicate names or stream URLs. Changed primary-upstream URLs refresh healthy channels only after validation; failed URLs use tested public alternatives. No login, DRM, paywall, geo-block, or HTTP 401/403/451 bypass.",
        "limitations": "A successful probe checks endpoint/manifest reachability, not sustained playback, audio, or regional availability.",
    }
    Path("playlist-health-report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    print("SANY IPTV failed-channel URL recovery complete.")
    for key, value in counts.items():
        print(f"{key}: {value}")
    print(f"Candidate sources loaded: {sum(r['status'] == 'loaded' for r in source_report)}/{len(source_report)}")
    print(f"New channels added from primary upstream: {primary_added}")
    print(f"New channels added from uploaded archive: {imported_added}")
    print(f"New channels added from custom playlist: {custom_added}")
    print("playlist.custom.m3u was read only and not overwritten.")

    summary = __import__("os").environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("## SANY IPTV failed-channel URL recovery\n\n")
            for key, value in counts.items():
                handle.write(f"- {key.replace('_', ' ').title()}: **{value}**\n")
            handle.write(f"- New channels from main upstream: **{primary_added}**\n")
            handle.write(f"- New channels from uploaded archive: **{imported_added}**\n")
            handle.write(f"- New channels from custom playlist: **{custom_added}**\n")
            handle.write("- Duplicate channels: **0 required**\n")
            handle.write("- Custom playlist overwritten: **No**\n")
            handle.write("- Restricted access bypass attempted: **No**\n")
            handle.write("- Playback guarantee: **No; endpoint/manifest probe only**\n")


if __name__ == "__main__":
    main()
