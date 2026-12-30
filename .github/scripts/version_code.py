#!/usr/bin/env python3
"""Allocate monotonically increasing Android version codes for each release track."""
import json
import os
import re
import sys
import urllib.request

MAX_ANDROID_CODE = 2_100_000_000
# A code is chosen when a build starts. A test build that starts while a stable build is still
# running takes a later run number and would outrank that stable release, so phones on the test
# build could not install it. Stable builds therefore jump ahead of the next free code.
STABLE_HEADROOM = 50
LEGACY_BASE = 100_000
# Legacy GitHub-only updaters choose the highest experimental version
# regardless of architecture. Keep all new ADB builds above Shizuku so the
# highest offer remains an ADB APK until a track-aware release is installed.
ADB_BASE = 200_000_000
VERSION_CODE = re.compile(r"(?im)^\s*Version code:\s*(\d+)\s*$")
EXPERIMENTAL_TAG = re.compile(r"^experimental-pr-\d+-run-(\d+)$", re.I)

def published_codes(releases, track=None):
    for release in releases:
        if release.get("draft"):
            continue
        tag = release.get("tag_name") or ""
        scope = re.match(r"^(?:experimental-)?(adb|shizuku)-", tag, re.I)
        if track and scope and scope[1].lower() != track:
            continue
        body = release.get("body") or ""
        for match in VERSION_CODE.finditer(body):
            yield int(match.group(1))
        match = EXPERIMENTAL_TAG.fullmatch(tag)
        if match:
            yield LEGACY_BASE + int(match.group(1))

def allocate(releases, run_number, track=None, stable=False):
    if track not in {None, "adb", "shizuku"}:
        raise ValueError("invalid release track")
    base = ADB_BASE if track == "adb" else LEGACY_BASE
    limit = ADB_BASE - 1 if track == "shizuku" else MAX_ANDROID_CODE
    if not 0 < run_number <= limit - base:
        raise ValueError("invalid GitHub run number")
    code = max(base + run_number, max(published_codes(releases, track), default=0) + 1)
    if stable:
        code += STABLE_HEADROOM
    if code > limit:
        raise ValueError(f"Android versionCode limit reached for {track or 'legacy'}")
    return code

def get_releases(repository):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("invalid repository")
    headers = {"Accept": "application/vnd.github+json", "User-Agent": "N2K02-Android-CI"}
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if token:
        headers["Authorization"] = "Bearer " + token
    result = []
    for page in range(1, 21):
        url = "https://api.github.com/repos/" + repository + "/releases?per_page=100&page=" + str(page)
        request = urllib.request.Request(url, headers=headers)
        with urllib.request.urlopen(request, timeout=20) as response:
            items = json.load(response)
        if not isinstance(items, list):
            raise ValueError("unexpected GitHub Releases response")
        result.extend(items)
        if len(items) < 100:
            return result
    raise ValueError("more than 2000 releases: refusing incomplete version-code scan")

def self_test():
    assert allocate([], 5) == 100005
    assert allocate([{"tag_name": "experimental-pr-4-run-125", "body": ""}], 90) == 100126
    assert allocate([{"tag_name": "v2.3", "body": "Version code: 500700"}], 130) == 500701
    assert allocate([{"tag_name": "v1.0", "body": "Version code: 2000000", "draft": True}], 9) == 100009
    assert allocate([{"tag_name": "v2.1", "body": "Version code: 100200\nVersion code: 100250"}], 80) == 100251

    mixed = [
        {"tag_name": "adb-v2.5", "body": "Version code: 200000006"},
        {"tag_name": "experimental-shizuku-pr-3-run-7", "body": "Version code: 100007"},
        {"tag_name": "v2.3", "body": "Version code: 100012"},
    ]
    assert allocate(mixed, 5, "adb") == 200000007
    assert allocate(mixed, 5, "shizuku") == 100013
    assert allocate([], 1, "adb") > allocate(mixed, 10_000_000, "shizuku")
    try:
        allocate(mixed, ADB_BASE, "shizuku")
    except ValueError:
        pass
    else:
        raise AssertionError("Shizuku must not enter the ADB range")
    # A test build starting during a stable build sees the same releases and a later run number.
    before = [{"tag_name": "experimental-pr-58-run-437", "body": "Version code: 100437"}]
    stable, test = allocate(before, 438, stable=True), allocate(before, 439)
    assert (stable, test) == (100488, 100439)
    after = before + [{"tag_name": "v8.2", "body": f"Version code: {stable}"},
                      {"tag_name": "experimental-pr-59-run-439", "body": f"Version code: {test}"}]
    assert allocate(after, 440) == stable + 1
    assert allocate(after, 441, stable=True) > allocate(after, 442)
    # The same holds where run numbers have moved well past the published codes.
    assert allocate(before, 900, stable=True) > allocate(before, 901)
    try:
        allocate([{"tag_name": "v1.0", "body": f"Version code: {MAX_ANDROID_CODE - 10}"}], 5, stable=True)
    except ValueError:
        pass
    else:
        raise AssertionError("the headroom must not pass Android's limit")

if __name__ == "__main__":
    try:
        if len(sys.argv) == 2 and sys.argv[1] == "--self-test":
            self_test()
        elif len(sys.argv) == 3:
            self_test()
            print(allocate(get_releases(sys.argv[1]), int(sys.argv[2]), os.environ.get("RELEASE_TRACK"),
                           stable=os.environ.get("GITHUB_EVENT_NAME") != "pull_request"))
        else:
            raise ValueError("usage: version_code.py OWNER/REPO RUN_NUMBER | --self-test")
    except Exception as exc:
        print("::error title=Android version code allocation::" + str(exc), file=sys.stderr)
        sys.exit(1)
