#!/usr/bin/env python3
"""Uses the emulator's own ADB listener on port 5555 to prove a real, verified log search and the
smart summary in the signed release app."""
from pathlib import Path
import re
import time

import ui_tour as ui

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
    ui.adb("shell", "am", "crash", victim)
    time.sleep(3)
    ui.adb("shell", "seq 1 3000 | log -t LiveNoise")
    time.sleep(2)
    latest = ui.adb("shell", "logcat -b main -b system -b crash -v uid -v epoch -d -t 2000")
    if "FATAL EXCEPTION" in latest:
        raise SystemExit("::error::The noise did not bury the crash, so this check proves nothing")
    found = ui.adb("shell", history)
    if "FATAL EXCEPTION" not in found or f"Process: {victim}" not in found:
        print(found[-3000:])
        raise SystemExit("::error::The crash history misses a crash that Android still holds")
    print("OK: the crash is found behind 3,000 newer rows, where the latest 2,000 rows miss it")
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
ui.adb("shell", "for i in $(seq 1 60); do "
       "log -p e -t LiveTest request $i failed: java.net.SocketTimeoutException; done")
# One process writes all three rows, as in a real crash.
ui.adb("shell", "printf 'FATAL EXCEPTION: main\\nProcess: com.example.live, PID: 1\\n"
       "java.lang.IllegalStateException: test\\n' | log -p e -t AndroidRuntime")
tap("Logs")
tap("Search")
until("the search works and the smart summary names what matters",
      "com.example.live crashed with IllegalStateException", 40)
print("  shows:", " | ".join(labels()))
tap("Expand smart summary")
until("a repeated error is explained", "LiveTest keeps reporting", 10)
tap("LiveTest keeps reporting")
until("tapping it shows its rows", "60 shown", 10)
print("PASS: live log test")
