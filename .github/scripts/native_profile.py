#!/usr/bin/env python3
"""Synthetic emulator process metrics; unavailable counters remain null."""
import re
import time
import json
from pathlib import Path
import sys
import ui_tour as ui

PACKAGE = "dev.n2k02.mcplogger"


def cpu_ticks(raw):
    # comm is enclosed in parentheses and can contain spaces or ')'. Fields
    # following it start with state (3); utime/stime are fields 14 and 15.
    closing = raw.rfind(")")
    if closing < 0:
        return None
    fields = raw[closing + 1:].split()
    try:
        value = int(fields[11]) + int(fields[12])
        return value if value >= 0 else None
    except (ValueError, IndexError):
        return None


def sample(package=PACKAGE):
    pids = ui.adb("shell", "pidof", package, check=False).strip().split()
    if len(pids) != 1 or not pids[0].isdigit():
        return {"pid": None, "cpu_ticks": None, "pss_kb": None}
    pid = pids[0]
    stat = ui.adb("shell", "cat", f"/proc/{pid}/stat", check=False)
    mem = ui.adb("shell", "dumpsys", "meminfo", package, check=False)
    pss = re.search(r"TOTAL PSS:\s*(\d+)", mem)
    # Never compare samples belonging to different processes.
    if ui.adb("shell", "pidof", package, check=False).strip() != pid:
        return {"pid": None, "cpu_ticks": None, "pss_kb": None}
    return {"pid": pid, "cpu_ticks": cpu_ticks(stat), "pss_kb": int(pss.group(1)) if pss else None}


def delta(before, after):
    if before["pid"] is None or before["pid"] != after["pid"]:
        return None
    a, b = before["cpu_ticks"], after["cpu_ticks"]
    return b - a if a is not None and b is not None and b >= a else None


def startup(apk):
    ui.adb("install", "-r", apk)
    launches = []
    try:
        for _ in range(3):
            ui.adb("shell", "am", "force-stop", PACKAGE)
            ui.adb("logcat", "-c", check=False)
            raw = ui.adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
            elapsed = dict((k, int(v)) for k, v in re.findall(r"(TotalTime|WaitTime):\s*(\d+)", raw))
            assert "TotalTime" in elapsed, f"launch timing unavailable: {raw}"
            time.sleep(4)
            before = sample()
            assert before["pid"] is not None, "app exited during startup comparison"
            first_mono = time.monotonic()
            time.sleep(2)
            after = sample()
            assert after["pid"] == before["pid"], "process changed during startup comparison"
            crashes = ui.adb("logcat", "-d", "-b", "crash", check=False)
            assert not re.search(r"Process: " + re.escape(PACKAGE) + r"(?:,|$)", crashes, re.M), "app crash during startup comparison"
            launches.append({**elapsed, "pss_kb": before["pss_kb"], "idle_cpu_ticks": delta(before, after),
                             "sample_interval_ms": round((time.monotonic() - first_mono) * 1000)})
        return launches
    finally:
        # Disposable emulator only, not the real phone or actual Quit test;
        # both packages are measured from new installs and removed afterward.
        ui.adb("uninstall", PACKAGE)


def write(name, result):
    out = Path("ui-tour")
    out.mkdir(exist_ok=True)
    (out / name).write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result, sort_keys=True), flush=True)


if __name__ == "__main__":
    baseline, candidate = sys.argv[1:3]
    write("rust-startup-comparison.json", {
        "scope": "same API35 emulator, identical cold-start and idle CPU/PSS samples; not physical battery/parser-only cost",
        "abi": ui.adb("shell", "getprop", "ro.product.cpu.abi").strip(),
        "api": ui.adb("shell", "getprop", "ro.build.version.sdk").strip(),
        "baseline": startup(baseline), "candidate": startup(candidate),
    })
