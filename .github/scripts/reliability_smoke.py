#!/usr/bin/env python3
"""Exercise real Quit and layout on the same signed API35 emulator APK.
No force-stop, data clear, injected app preferences or fake application service.
"""
import json
import pathlib
import re
import struct
import sys
import time
import urllib.error
import urllib.request

import ui_tour as ui
from neutral_screenshot import assert_neutral_dark, assert_system_selected, platform_roles, two_system_palettes

OUT = pathlib.Path("ui-tour")
BASE = "http://127.0.0.1:18765"
NAV = ("Home", "Audits", "Logs", "Settings", "Quit")


def bounds(node):
    return tuple(map(int, re.findall(r"\d+", node.get("bounds", ""))))


def screen():
    return tuple(map(int, re.findall(r"(\d+)x(\d+)", ui.adb("shell", "wm", "size"))[-1]))


def matching(tree, label, low, high):
    return [n for n in tree if label in (n.get("text"), n.get("content-desc"))
            and len(bounds(n)) == 4 and low <= bounds(n)[1] < bounds(n)[3] <= high]


def layout(tree, title, width, height):
    # Exactly one page title at the top, app brand on its right, and all
    # five bottom labels inside the screen with their actual touch order.
    top = matching(tree, title, 0, height // 4)
    assert len(top) == 1, f"missing/duplicate header {title}: {len(top)}"
    left = bounds(top[0])
    brand = matching(tree, "MCP Logger", 0, height // 4)
    assert any(bounds(n)[0] >= left[2] and bounds(n)[2] <= width
               and bounds(n)[1] < left[3] and bounds(n)[3] > left[1]
               for n in brand), f"brand clipped, overlapping, or not aligned: {title}"
    labels = []
    for label in NAV:
        found = matching(tree, label, height * 3 // 4, height)
        assert len(found) == 1, f"bottom label {label}: {len(found)}"
        rect = bounds(found[0])
        assert 0 <= rect[0] < rect[2] <= width, f"clipped nav {label}"
        labels.append(rect)
    assert all(a[2] <= b[0] for a, b in zip(labels, labels[1:])), "navigation overlaps/out of order"


def shot(name, width, height):
    png = ui.adb("exec-out", "screencap", "-p", binary=True)
    assert png[:8] == b"\x89PNG\r\n\x1a\n"
    assert struct.unpack(">II", png[16:24]) == (width, height)
    (OUT / f"{name}.png").write_bytes(png)


def tap(label):
    node = ui.wait_for(label, 8)
    assert node is not None, f"Missing control {label}"
    ui.tap(node)


def navigation_node(tree, label, package, width, height):
    # Android's system navigation also exposes a control named "Home".
    # Only accept the unique exact label in Logger's own bottom navigation.
    found = [n for n in matching(tree, label, height * 3 // 4, height)
             if n.get("package") == package and n.get("enabled") == "true"
             and 0 <= bounds(n)[0] < bounds(n)[2] <= width]
    return found[0] if len(found) == 1 else None


def tap_nav(label, package):
    assert label in NAV, f"Unknown navigation label: {label}"
    w, h = screen()
    end = time.monotonic() + 15
    while True:
        target = navigation_node(ui.nodes(), label, package, w, h)
        if target is not None:
            ui.tap(target)
            return
        assert time.monotonic() < end, f"Missing/ambiguous Logger navigation control: {label}"
        time.sleep(0.4)


def capture_layout(title, name, package):
    w, h = screen()
    # Compose/UIAutomator can settle one frame after navigation.
    deadline = time.monotonic() + 8
    while True:
        try:
            layout([n for n in ui.nodes() if n.get("package") == package], title, w, h)
            break
        except AssertionError:
            if time.monotonic() >= deadline:
                shot("layout-failure", w, h)
                raise
            time.sleep(0.4)
    shot(name, w, h)


def updater_check_action(tree, package):
    """The Updates page has both a descriptive card and an actual Check
    button with identical text. Resolve only a unique owned actionable node,
    never a decorative label, foreign window, Download or Install."""
    parents = {child: parent for parent in tree for child in parent}
    matches = set()
    for n in tree:
        if n.get("package") != package or "Check for updates" not in (
                n.get("text"), n.get("content-desc")):
            continue
        candidate=n
        while candidate is not None and candidate.get("package")==package:
            if candidate.get("clickable")=="true":
                if candidate.get("enabled")=="true":
                    rect=bounds(candidate)
                    if rect[0]<rect[2] and rect[1]<rect[3]:
                        matches.add(candidate)
                break
            candidate=parents.get(candidate)
    return next(iter(matches)) if len(matches)==1 else None


def verify_updater_native(package):
    """Require real signed consumer execution, retry only a real Check action.
    No test marker can stand in for the native scanner; never download/install."""
    marker = OUT / "updater-native-active.txt"
    pattern = r"Rust metadata (?:array|object) scan active"
    def observed():
        return marker.exists() or bool(re.search(pattern, ui.adb("logcat", "-d", "-s", "N2K02Updater")))
    if not observed():
        # A failed automatic metadata request may show both a card heading
        # and a button. Only the single enabled action is safe.
        failure=None
        for attempt in range(2):
            target=updater_check_action(ui.nodes(),package)
            if target is None:
                failure=AssertionError("No unique owned enabled Check for updates action")
                break
            ui.tap(target)
            try:
                await_state(observed, 45, "Signed shared updater native metadata scanner did not execute")
                failure=None
                break
            except AssertionError as exc:
                failure=exc
        if failure is not None:
            raise failure
    marker.write_text("Signed updater metadata scanner active\n")
    print("PASS: actual signed consumer executed Rust updater metadata scan")


def service_count(raw, package):
    return sum(1 for line in raw.splitlines()
               if re.search(r"^\s*\* ServiceRecord\{", line) and package + "/" in line
               and re.search(r"/(?:[\w.]*\.)?LogMonitorService(?:\s|})", line))


def service_records(package):
    return service_count(ui.adb("shell", "dumpsys", "activity", "services", package), package)


def app_resumed(package):
    raw = ui.adb("shell", "dumpsys", "activity", "activities")
    return any(package + "/" in line for line in raw.splitlines()
               if re.search(r"\b(?:mResumedActivity|topResumedActivity)\b", line))


def active_jobs(raw, package):
    # Inspect the JobScheduler's active slots, not historic/registered jobs.
    # Return None on an unfamiliar format rather than claiming no jobs.
    start = re.search(r"(?mi)^( *)Active jobs:\s*\n", raw)
    if not start:
        return None
    section = raw[start.end():]
    heading = re.search(r"(?m)^ {%d}\S[^\n]*:\s*$" % len(start.group(1)), section)
    if heading:
        section = section[:heading.start()]
    return any(package + "/" in line or package + " " in line or package + ":" in line
               for line in section.splitlines())


def probe():
    # A non-200 HTTP response still means the server is reachable. Never
    # confuse an authentication/health error with a closed listener.
    try:
        with urllib.request.urlopen(BASE + "/health", timeout=1) as response:
            return "ok" if json.load(response) == {"service": "mcp-adb-logger", "status": "ok"} else "other"
    except urllib.error.HTTPError:
        return "other"
    except (urllib.error.URLError, OSError):
        return "closed"


def await_state(predicate, seconds, message):
    end = time.monotonic() + seconds
    while not predicate():
        assert time.monotonic() < end, message
        time.sleep(0.5)


def pss(package):
    raw = ui.adb("shell", "dumpsys", "meminfo", package)
    match = re.search(r"TOTAL PSS:\s*(\d+)", raw)
    return int(match.group(1)) if match else None


def main(package):
    OUT.mkdir(exist_ok=True)
    old_scale = ui.adb("shell", "settings", "get", "system", "font_scale").strip()
    baseline = {
        "api": ui.adb("shell", "getprop", "ro.build.version.sdk").strip(),
        "abi": ui.adb("shell", "getprop", "ro.product.cpu.abi").strip(),
        "size_px": screen(),
        "density": ui.adb("shell", "wm", "density").strip(),
        "launches": [],
    }
    for path in sorted(OUT.glob("launch-*.txt")):
        baseline["launches"].append({k: int(v) for k, v in
            re.findall(r"(TotalTime|WaitTime):\s*(\d+)", path.read_text())})
    ui.adb("shell", "am", "start", "-W", "-n", package + "/.MainActivity")
    await_state(lambda: app_resumed(package), 20, "Logger did not resume before layout checks")
    tap_nav("Home", package)
    capture_layout("Home", "reliability-home", package)
    tap_nav("Audits", package)
    capture_layout("MCP audits", "reliability-audits", package)
    tap_nav("Logs", package)
    capture_layout("Android Logcat", "reliability-logs", package)
    tap_nav("Settings", package)
    capture_layout("Settings", "reliability-settings", package)
    tap("Local issues")
    capture_layout("Local issues", "reliability-local-issues", package)
    ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap("Connection")
    capture_layout("Connection", "reliability-connection", package)
    ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap("MCP connection")
    capture_layout("MCP connection", "reliability-mcp", package)
    ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap("About & updates")
    capture_layout("About & updates", "reliability-updates", package)
    verify_updater_native(package)
    # Signed app screenshots: explicit system dark with large text,
    # and normal system light. Restore both settings even on failure.
    old_night = re.search(r"Night mode:\s*(auto|yes|no)", ui.adb("shell", "cmd", "uimode", "night"))
    assert old_night, "unrecognized emulator night-mode setting"
    try:
        ui.adb("shell", "cmd", "uimode", "night", "yes")
        ui.adb("shell", "settings", "put", "system", "font_scale", "1.3")
        time.sleep(3)
        tap_nav("Home", package)
        capture_layout("Home", "reliability-home-dark-large", package)
        tap_nav("Settings", package)
        capture_layout("Settings", "reliability-settings-font130", package)
        tap_nav("Logs", package)
        capture_layout("Android Logcat", "reliability-logs-dark-large", package)
        tap_nav("Audits", package)
        capture_layout("MCP audits", "reliability-audits-dark-large", package)

        if old_scale == "null":
            ui.adb("shell", "settings", "delete", "system", "font_scale")
        else:
            ui.adb("shell", "settings", "put", "system", "font_scale", old_scale)
        time.sleep(2)
        tap_nav("Settings", package)
        capture_layout("Settings", "reliability-settings-night-yes", package)
        tap("Local issues")
        capture_layout("Local issues", "reliability-local-issues-dark", package)
        ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        tap("Connection")
        capture_layout("Connection", "reliability-connection-dark", package)
        ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        tap("MCP connection")
        capture_layout("MCP connection", "reliability-mcp-dark", package)
        ui.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        tap("About & updates")
        capture_layout("About & updates", "reliability-updates-dark", package)
        roles = platform_roles(package)
        for name in ("reliability-home-dark-large", "reliability-settings-font130",
                     "reliability-settings-night-yes", "reliability-local-issues-dark",
                     "reliability-connection-dark", "reliability-mcp-dark"):
            assert_neutral_dark(OUT / (name + ".png"), platform=roles,
                require_selected=name in ("reliability-home-dark-large","reliability-settings-font130"))
        for name in ("reliability-logs-dark-large", "reliability-audits-dark-large",
                     "reliability-updates-dark"):
            assert_neutral_dark(OUT / (name + ".png"), require_group=False, platform=roles)

        ui.adb("shell", "cmd", "uimode", "night", "no")
        time.sleep(3)
        tap_nav("Home", package)
        capture_layout("Home", "reliability-home-light", package)
        tap_nav("Settings", package)
        capture_layout("Settings", "reliability-settings-night-no", package)
        roles = platform_roles(package)
        assert_system_selected(OUT / "reliability-home-light.png",roles)
        assert_system_selected(OUT / "reliability-settings-night-no.png",roles)
        def palette_capture(index):
            ui.adb("shell","am","start","-W","-n",package+"/.MainActivity")
            await_state(lambda: app_resumed(package),15,"Logger did not resume after palette change")
            tap_nav("Home",package)
            name=f"reliability-system-palette-{index}"
            capture_layout("Home",name,package)
            return OUT/(name+".png")
        two_system_palettes(package,palette_capture)
    finally:
        if old_scale == "null":
            ui.adb("shell", "settings", "delete", "system", "font_scale")
        else:
            ui.adb("shell", "settings", "put", "system", "font_scale", old_scale)
        ui.adb("shell", "cmd", "uimode", "night", old_night.group(1))
        time.sleep(2)
    tap_nav("Home", package)
    ui.adb("forward", "tcp:18765", "tcp:8765")
    try:
        await_state(lambda: service_records(package) == 1 and probe() == "ok", 30,
                    "precondition: actual foreground MCP was not available")
        baseline["running_pss_kb"] = pss(package)
        tap_nav("Quit", package)
        start = time.monotonic()
        await_state(lambda: service_records(package) == 0 and probe() == "closed" and not app_resumed(package),
                    20, "Quit did not stop service, local listener and foreground activity")
        baseline["quit_observed_ms"] = round((time.monotonic() - start) * 1000)
        for _ in range(12):
            assert service_records(package) == 0 and probe() == "closed" and not app_resumed(package), "service restarted after Quit"
            time.sleep(1)
        jobs = active_jobs(ui.adb("shell", "dumpsys", "jobscheduler"), package)
        assert jobs is not None, "unrecognized active job dump; no job result claimed"
        assert not jobs, "JobScheduler still runs an app job after Quit"
        baseline["active_jobs_after_quit"] = jobs
        baseline["cached_process_pss_kb"] = pss(package)
        # Android may keep an inert process cached; this is not a failure.
        # A real explicit reopen should be the only way the service restarts.
        ui.adb("shell", "am", "start", "-W", "-n", package + "/.MainActivity")
        await_state(lambda: service_records(package) == 1 and probe() == "ok", 30,
                    "MCP did not recover after explicit reopen")
        tap_nav("Quit", package)
        await_state(lambda: service_records(package) == 0 and probe() == "closed", 20,
                    "second Quit failed")
        baseline["scope"] = "API35 emulator, signed release, no physical battery or privileged real-device claim"
        (OUT / "reliability-baseline.json").write_text(json.dumps(baseline, indent=2) + "\n")
        print("PASS: signed APK layout, Quit/no restart, JobScheduler and explicit reopen")
    finally:
        ui.adb("forward", "--remove", "tcp:18765", check=False)


if __name__ == "__main__":
    main(sys.argv[1])
