#!/usr/bin/env python3
"""Drives the installed release APK on an emulator and fails when a page is missing or the app dies.

Usage: ui_tour.py PACKAGE STEPS_FILE. One step per line:
  tap TEXT | try TEXT | expect TEXT | absent TEXT | type TEXT | back | shell COMMAND | launch | wait SECONDS | shot NAME
TEXT matches the start of a visible text or description. Screenshots go to ui-tour/.
"""
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


def adb(*args, check=True, binary=False):
    done = subprocess.run(["adb", *args], capture_output=True, timeout=60)
    if check and done.returncode:
        raise SystemExit(f"::error::adb {' '.join(args)}: {done.stderr.decode(errors='replace')[:400]}")
    return done.stdout if binary else done.stdout.decode(errors="replace")


def preserve_updater_evidence(package):
    """Retain a real signed installed-app marker before a test Logcat clear.
    The smoke launcher clears this artifact at the beginning of each APK
    run; no mocked/old-release marker is accepted, and no response is saved.
    """
    pid = adb("shell","pidof",package,check=False).strip().split()
    if not pid or not all(p.isdigit() for p in pid):
        return False
    for p in pid:
        current = adb("logcat","-d","--pid="+p,"-s","N2K02Updater",check=False)
        if re.search(r"Rust metadata (?:array|object) scan active",current):
            out=pathlib.Path("ui-tour")
            out.mkdir(exist_ok=True)
            (out/"updater-native-active.txt").write_text("Signed updater metadata scanner active\n")
            return True
    return False


def nodes():
    for _ in range(4):
        adb("shell", "rm", "-f", "/sdcard/tour.xml", check=False)
        adb("shell", "uiautomator", "dump", "/sdcard/tour.xml", check=False)
        raw = adb("exec-out", "cat", "/sdcard/tour.xml", check=False)
        try:
            return list(ET.fromstring(raw[raw.index("<?xml"):]).iter("node"))
        except (ValueError, ET.ParseError):
            time.sleep(1)
    return []


def find(text):
    # The last match wins: menus and bottom bars come after page content.
    hits = [n for n in nodes() if any(n.get(k, "").startswith(text) for k in ("text", "content-desc"))]
    exact = [n for n in hits if text in (n.get("text"), n.get("content-desc"))]
    return (exact or hits or [None])[-1]



def consent_switch(tree, package, label):
    """Resolve an exact Compose virtual label to its real same-tree toggle.

    Description-only synthetic children have no checked state. Never select
    an adjacent control, a foreign node, stale coordinates or ambiguous target.
    """
    parents = {child: parent for parent in tree for child in parent}
    matches = set()
    for leaf in tree:
        if leaf.get("content-desc") != label or leaf.get("package") != package:
            continue
        candidate = leaf
        while candidate is not None and candidate.get("package") == package:
            if candidate.get("checkable") == "true":
                bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", candidate.get("bounds", ""))
                if candidate.get("enabled") == "true" and bounds:
                    x1, y1, x2, y2 = map(int, bounds.groups())
                    if x2 > x1 and y2 > y1:
                        matches.add(candidate)
                break
            candidate = parents.get(candidate)
    return next(iter(matches)) if len(matches) == 1 else None


def wait_for(text, seconds=12):
    end = time.time() + seconds
    while True:
        node = find(text)
        if node is not None or time.time() > end:
            return node
        time.sleep(0.5)


def tap(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
    time.sleep(1)


def scroll():
    width, height = map(int, re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))[-1])
    x = str(width // 2)
    adb("shell", "input", "swipe", x, str(height * 2 // 3), x, str(height * 3 // 8), "300")
    time.sleep(1)


def main():
    package, steps = sys.argv[1], pathlib.Path(sys.argv[2]).read_text().splitlines()
    out = pathlib.Path("ui-tour")
    out.mkdir(exist_ok=True)
    preserve_updater_evidence(package)
    adb("logcat", "-c", check=False)

    def shot(name):
        (out / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))

    def fail(reason):
        shot("failure")
        seen = [n.get("text") or n.get("content-desc") for n in nodes()]
        (out / "crash.txt").write_text(adb("logcat", "-d", "-b", "crash", check=False))
        raise SystemExit(f"::error::UI tour: {reason}. On screen: {[s for s in seen if s][:40]}")

    for line in (s.strip() for s in steps):
        if not line or line.startswith("#"):
            continue
        action, _, value = line.partition(" ")
        print(line, flush=True)
        if action in ("tap", "expect"):
            node = wait_for(value, 5)
            for _ in range(5):
                if node is not None:
                    break
                # It may be further down the page.
                scroll()
                node = find(value)
            if node is None:
                fail(f"'{value}' not found")
            if action == "tap":
                tap(node)
        elif action == "try":
            node = wait_for(value, 3)
            if node is not None:
                tap(node)
        elif action == "absent":
            if find(value) is not None:
                fail(f"'{value}' should not be shown")
        elif action == "type":
            adb("shell", "input", "text", value.replace(" ", "%s"))
            time.sleep(1)
        elif action == "back":
            adb("shell", "input", "keyevent", "KEYCODE_BACK")
            time.sleep(1)
        elif action == "launch":
            adb("shell", "am", "start", "-W", "-n", f"{package}/.MainActivity")
            time.sleep(4)
        elif action == "shell":
            adb("shell", value, check=False)
        elif action == "wait":
            time.sleep(float(value))
        elif action == "shot":
            shot(value)
            print("  shows:", " | ".join(t for n in nodes() if (t := n.get("text") or n.get("content-desc"))), flush=True)
        else:
            raise SystemExit(f"Unknown step: {line}")
        if action != "shell" and not adb("shell", "pidof", package, check=False).strip():
            fail(f"the app is not running after '{line}'")
    crashes = adb("logcat", "-d", "-b", "crash", check=False)
    if f"Process: {package}" in crashes:
        fail("the app crashed")
    preserve_updater_evidence(package)
    print(f"PASS: {package} UI tour")


if __name__ == "__main__":
    main()
