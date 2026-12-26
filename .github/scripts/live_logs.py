#!/usr/bin/env python3
"""Uses the emulator's own ADB listener on port 5555 to prove a real, verified log search and the
smart summary in the signed release app."""
import time

import ui_tour as ui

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


ui.adb("shell", "am", "start", "-W", "-n", PKG + "/.MainActivity")
tap("Settings")
tap("Connection")
tap("Confirm connection method")
until("the shell is verified", "UID 2000", 60)
for i in range(9):
    ui.adb("shell", "log", "-p", "e", "-t", "LiveTest", f"request {i} failed: java.net.SocketTimeoutException")
# One process writes all three rows, as in a real crash.
ui.adb("shell", "printf 'FATAL EXCEPTION: main\\nProcess: com.example.live, PID: 1\\n"
       "java.lang.IllegalStateException: test\\n' | log -p e -t AndroidRuntime")
tap("Logs")
tap("Search")
until("the search finds the rows", "LiveTest", 40)
until("the smart summary names what matters", "com.example.live crashed with IllegalStateException", 15)
print("  shows:", " | ".join(labels()))
tap("Expand smart summary")
until("a repeated error is explained", "LiveTest keeps reporting", 10)
tap("LiveTest keeps reporting")
until("tapping it shows its rows", "9 shown", 10)
print("PASS: live log test")
