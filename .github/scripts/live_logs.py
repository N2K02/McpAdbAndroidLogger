#!/usr/bin/env python3
"""Uses the emulator's own ADB listener on port 5555 to prove a real, verified log search and the
smart summary in the signed release app."""
from pathlib import Path
import re
import time
from collections import Counter

import ui_tour as ui
import native_profile as profile

SOURCE = Path("app/src/main/java/dev/n2k02/mcplogger/core/DiagnosticLogcat.kt")

PKG = "dev.n2k02.mcplogger"


def labels():
    return [t for n in ui.nodes() if (t := n.get("text") or n.get("content-desc"))]


def fail(reason):
    print("  shows:", " | ".join(labels()))
    print(ui.adb("logcat", "-d", "-v", "brief", "-t", "300", check=False)[-10000:])
    raise SystemExit(f"::error::Live log test: {reason}")


def until(what, part, seconds):
    end = time.time() + seconds
    while time.time() < end:
        shown = labels()
        if any(t.startswith("Allow USB debugging") for t in shown):
            ui.tap(ui.find("Allow"))
        if any(part in t for t in shown):
            print("OK:", what, flush=True)
            return
        time.sleep(1.5)
    fail(what + " did not happen")


def tap(text):
    node = ui.wait_for(text)
    if node is None:
        fail(f"'{text}' was not found")
    ui.tap(node)


def crash_history():
    """A real crash of another app must still be found after 3,000 newer rows."""
    constant = SOURCE.read_text().split("const val CRASH_HISTORY_COMMAND =")[1].split("\n\n")[0]
    history = "".join(re.findall(r'"([^"]*)"', constant))
    victim = "com.android.settings"
    ui.adb("shell", "am", "start", "-W", "-a", "android.settings.SETTINGS")
    pids = ui.adb("shell", "pidof", victim).split()
    if not pids or any(not pid.isdigit() for pid in pids):
        raise SystemExit("::error::Test crash victim has no verified running process")
    markers = [f"Process: {victim}, PID: {pid}" for pid in pids]
    def has_marker(rows):
        return any(
            re.search(re.escape(marker) + r"(?![0-9])", rows) for marker in markers
        )
    def has_crash(rows):
        return "FATAL EXCEPTION" in rows and has_marker(rows)
    ui.adb("shell", "am", "crash", victim)
    # First prove the actual test crash reached retained logs and the latest window.
    # A slow emulator/logd may not have committed it at a fixed three-second delay.
    for _ in range(15):
        time.sleep(1)
        latest = ui.adb("shell", "logcat -b main -b system -b crash -v uid -v epoch -d -t 2000")
        if has_crash(latest):
            break
    else:
        raise SystemExit("::error::The emulator did not retain the triggered test crash")
    # As in one_app(), logd can drop burst writes; use bounded batches until the
    # identified crash, not some unrelated fatal event, leaves the latest window.
    for _ in range(6):
        ui.adb("shell", "seq 1 3000 | log -t LiveNoise")
        time.sleep(2)
        latest = ui.adb("shell", "logcat -b main -b system -b crash -v uid -v epoch -d -t 2000")
        if not has_marker(latest):
            break
    else:
        print("  noise rows among the latest 2,000:", latest.count("LiveNoise"))
        raise SystemExit("::error::The noise did not bury the crash, so this check proves nothing")
    found = ui.adb("shell", history)
    if not has_crash(found):
        print(found[-3000:])
        raise SystemExit("::error::The crash history misses the exact PID crash that Android still holds")
    print("OK: the identified real crash is found where the latest 2,000 rows miss it")
    ui.adb("shell", "input", "keyevent", "KEYCODE_HOME")


def one_app():
    """Reading one UID must reach rows older than the latest 2,000."""
    def own_rows():
        return ui.adb("shell", "logcat -b main -b system -b crash -v uid -v epoch -d -s LiveOwn:V '*:S' "
                      "| tail -n 2000")

    def latest_rows():
        return ui.adb("shell", "logcat -b main -b system -b crash -v uid -v epoch -d -t 2000")

    # Android drops rows that arrive faster than its log service reads them, so on a busy emulator one
    # write proves nothing: first see that the row is stored, then write until newer rows bury it.
    for _ in range(5):
        ui.adb("shell", "log -t LiveOwn first own row")
        time.sleep(1)
        if "first own row" in own_rows():
            break
    else:
        raise SystemExit("::error::The emulator did not store the test's own row")
    for _ in range(6):
        ui.adb("shell", "seq 1 3000 | log -t LiveNoise")
        time.sleep(2)
        latest = latest_rows()
        if "first own row" not in latest:
            break
    else:
        print("  noise rows among the latest 2,000:", latest.count("LiveNoise"))
        raise SystemExit("::error::The noise did not bury the own row, so this check proves nothing")
    if "first own row" not in own_rows():
        print(ui.adb("shell", "logcat -g", check=False))
        raise SystemExit("::error::A filtered read does not reach past the latest rows")
    own = [r for r in ui.adb("shell", "logcat -b main -v uid -v epoch -d | "
           "grep -E '^ *[0-9.]+ +1000 ' | tail -n 5").splitlines() if r.strip()]
    if not own or any(r.split()[1] != "1000" for r in own):
        raise SystemExit("::error::The UID pattern does not fit this Android's rows")
    print("OK: a filtered read reaches rows that the latest 2,000 rows miss")


crash_history()
one_app()
ui.adb("logcat", "-c", check=False)
ui.adb("shell", "am", "start", "-W", "-n", PKG + "/.MainActivity")
tap("Settings")
tap("Connection")
tap("Confirm connection method")
until("the shell is verified", "UID 2000", 60)
# A single manual search containing at least 64 synthetic repeated shapes
# exercises the real bounded Rust cache batch, not just the parser.
for _ in range(3):
    ui.adb("shell", "for a in a b c d e f g h; do for b in a b c d e f g h i j; do "
           "for i in $(seq 1 8); do log -p e -t LiveHabit$a$b synthetic retry; done; done; done")
    time.sleep(2)
    latest = ui.adb("shell", "logcat -b main -v brief -d -t 1600")
    tags = Counter(re.findall(r"\bLiveHabit[a-z]{2}\b", latest))
    if sum(v >= 5 for v in tags.values()) >= 64:
        break
else:
    raise SystemExit("::error::Insufficient retained synthetic repeated shapes to prove native batch")
ui.adb("shell", "for i in $(seq 1 60); do "
       "log -p e -t LiveTest request $i failed: java.net.SocketTimeoutException "
       + "synthetic-padding-" * 8 + "; done")
# One process writes all three rows, as in a real crash.
ui.adb("shell", "printf 'FATAL EXCEPTION: main\\nProcess: com.example.live, PID: 1\\n"
       "java.lang.IllegalStateException: test\\n' | log -p e -t AndroidRuntime")
tap("Logs")
before = profile.sample(PKG)
started = time.monotonic()
tap("Search")
until("the search works and the smart summary names what matters",
      "com.example.live crashed with IllegalStateException", 40)
after = profile.sample(PKG)
# Must prove the real signed minified release used the native path, not merely
# that the Kotlin fallback still works. The production marker contains no rows.
marker = ui.adb("logcat", "-d", "-s", "LoggerRust:I", "*:S")
if "Native log snapshot parser active" not in marker:
    fail("native Rust parser did not process a real snapshot")
if "Native noise cache batch active" not in marker:
    fail("native Rust noise cache did not process a substantial manual summary")
print("OK: actual signed release search used native Rust parser", flush=True)
profile.write("rust-live-search.json", {
    "scope": "synthetic emulator UI search including shell, rendering and UI automation; not parser-only cost",
    "elapsed_ms": round((time.monotonic() - started) * 1000),
    "cpu_ticks_delta": profile.delta(before, after),
    "pss_before_kb": before["pss_kb"], "pss_after_kb": after["pss_kb"],
    "native_search": True,
})
print("  shows:", " | ".join(labels()))
tap("Expand smart summary")
until("a repeated error is explained", "LiveTest keeps reporting", 10)
tap("LiveTest keeps reporting")
until("tapping it shows its rows", "60 shown", 10)
print("PASS: live log test")
