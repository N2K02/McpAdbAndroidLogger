#!/usr/bin/env python3
"""Uses the emulator's own ADB listener on port 5555 to prove a real, verified log search and the
smart summary in the signed release app."""
from pathlib import Path
import re
import time
import json
import urllib.request
import xml.etree.ElementTree as ET
from collections import Counter

import ui_tour as ui
import native_profile as profile
import reliability_smoke as reliability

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
ui.preserve_updater_evidence(PKG)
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
tap("Storage")
until("archive is disabled by default","Incident capture disabled",15)
node=ui.consent_switch(ui.nodes(),PKG,"Save incident reports")
assert node is not None and node.get("checked")=="false","Incident opt-in actionable switch not exposed"
ui.tap(node)
until("signed archive opt-in visibly enabled","Incident capture enabled",15)
node=ui.consent_switch(ui.nodes(),PKG,"Save incident reports")
assert node is not None and node.get("checked")=="true","Incident opt-in did not enable the actual switch"
ui.adb("shell","input","keyevent","KEYCODE_BACK")
until("the Logs tab returns","Search",15)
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


# Actual signed APK incident protocol. Read the disposable emulator's generated
# key only in memory; never print or persist it. Refuse real-device execution.
assert ui.adb("shell","getprop","ro.kernel.qemu").strip()=="1", "Incident auth fixture is emulator-only"
pref=ui.adb("shell","su","0","cat","/data/user/0/"+PKG+"/shared_prefs/mcp_logger.xml")
token=next(n.text for n in ET.fromstring(pref).findall("string") if n.get("name")=="mcp_client_token")
assert token and len(token)>20
ui.adb("forward","tcp:18765","tcp:8765")
try:
    def call(name,args):
        body=json.dumps({"jsonrpc":"2.0","id":91,"method":"tools/call","params":{"name":name,"arguments":args}}).encode()
        req=urllib.request.Request("http://127.0.0.1:18765/mcp",data=body,
             headers={"Authorization":"Bearer "+token,"Content-Type":"application/json","Accept":"application/json"})
        with urllib.request.urlopen(req,timeout=55) as response:
            value=json.load(response)
        assert "error" not in value and not value["result"].get("isError"),"Incident RPC failed: "+name
        return json.loads(value["result"]["content"][0]["text"])
    device=call("get_device_status",{})["device_id"]
    lst=call("list_incident_reports",{"device_id":device})
    assert lst["capture_enabled"],"Signed archive consent not enabled"
    if lst["count"]<=0:
        # Only the synthetic marker generated by this disposable test: report
        # bounded header shape and never raw logs or private message content.
        rows=ui.adb("shell","logcat -b main -b system -b crash -v uid -v epoch -d -t 2000")
        marker_headers=[r.split()[:5] for r in rows.splitlines() if "java.lang.IllegalStateException: test" in r]
        print("Synthetic marker header:",marker_headers[-2:])
        print("Archive diagnostics:",ui.adb("logcat","-d","-s","LoggerIncident:I","*:S")[-2000:])
        raise AssertionError("No retained signed-app incident report")
    item=next(r for r in lst["reports"] if r["kind"]=="java_crash" and r["signature"]=="java.lang.IllegalStateException")
    # A separate synthetic burst exercises the bounded node correlation of
    # the actual signed archive path, without changing the smart-summary fixture.
    ui.adb("shell","for i in $(seq 1 300); do log -p e -t LiveContext synthetic row $i; done; "
           "for i in $(seq 1 16); do log -p e -t libc Fatal signal 6 synthetic marker $i; done")
    call("get_live_logs",{"device_id":device,"limit":10})
    assert "Native incident context batch active" in ui.adb("logcat","-d","-s","LoggerRust:I","*:S"),"Signed incident capture did not run native context indexing"
    battery=call("get_battery_diagnostics",{"device_id":device})
    assert "on_battery_ms_since_charge" in battery,"Missing signed battery diagnostic result"
    assert "Native battery aggregate parser active" in ui.adb("logcat","-d","-s","LoggerRust:I","*:S"),"Signed battery diagnostic did not run native aggregation"
    print("PASS: signed native incident context and battery aggregation, preserving diagnostic schema")
    thermal=call("get_thermal_state",{"device_id":device})
    assert "snapshot_max_c" in thermal and "thermal_status_code" in thermal, "Signed thermal diagnostic schema missing"
    assert isinstance(thermal["snapshot_max_c"],dict)
    assert thermal["status"] in ("ok","unavailable")
    print("PASS: signed thermal diagnostics schema; missing emulator sensors remain unknown")

    args={"device_id":device,"report_id":item["id"]}
    read=call("read_incident_report",args)
    assert read["evidence"]["signature"]=="java.lang.IllegalStateException"
    assert "private reason" not in json.dumps(read)
    wrong=call("ack_incident_review",{**args,"review_receipt":"w"*40})
    assert wrong["status"]=="review_receipt_required"
    ackargs={**args,"review_receipt":read["review_receipt"]}
    for _ in range(5):
        marked=call("ack_incident_review",ackargs)
        if marked["status"]=="pending_deletion":break
        time.sleep(0.2)
    assert marked["status"]=="pending_deletion"
    assert marked["delete_eligible_at_ms"]-marked["reviewed_at_ms"]==72*60*60*1000
    assert call("ack_incident_review",ackargs)["delete_eligible_at_ms"]==marked["delete_eligible_at_ms"]
    assert "evidence" in call("read_incident_report",args),"Reviewed report removed before grace"
    assert marked.get("read_at_ms",0)>0,"AI delivery timestamp missing"
    tap("Settings")
    tap("Local issues")
    until("issue archive overview is visible","Saved issues",15)
    for _ in range(5):
        if ui.find("Reviewed") is not None: break
        ui.scroll()
    tap("Reviewed")
    for _ in range(5):
        if ui.find("Reviewed by AI") is not None: break
        ui.scroll()
    until("acknowledged incident is marked for deletion in the actual UI","Reviewed by AI",15)
    tap("App crash")
    tap("Technical details")
    for _ in range(5):
        if any("AI read:" in label for label in labels()): break
        ui.scroll()
    until("expanded local report shows AI delivery time","AI read:",15)
    ui.adb("shell","input","keyevent","KEYCODE_BACK")
    print("PASS: signed authenticated incident full-read receipt, idempotent review, 72h grace and retained evidence")
    # The triage endpoint deliberately reads the crash/history buffers, not
    # the manual Search fixture in main. Trigger a fresh disposable Settings
    # process crash and wait for the matching PID in Android's crash buffer.
    victim="com.android.settings"
    ui.adb("shell","am","start","-W","-a","android.settings.SETTINGS")
    pids=ui.adb("shell","pidof",victim).split()
    assert pids and all(pid.isdigit() for pid in pids),"No synthetic crash process"
    ui.adb("shell","am","crash",victim)
    for _ in range(15):
        crash_rows=ui.adb("shell","logcat -b crash -v uid -v epoch -d -t 1500")
        if any(re.search(re.escape("Process: "+victim+", PID: "+pid)+r"(?![0-9])",crash_rows) for pid in pids):
            break
        time.sleep(1)
    else:
        raise AssertionError("Synthetic Settings crash missing from crash buffer")
    triage=call("get_crash_triage",{"device_id":device,"limit":50})
    assert triage["event_count"]>0 and any(
        row["type"]=="java_crash" for row in triage["signatures"]
    ),"Signed crash triage did not classify the disposable crash"
    assert "Crash triage aggregation: Rust" in ui.adb("logcat","-d","-s","LoggerTriage:I","*:S"),"Signed triage did not execute Rust"
    # The real disposable Settings crash may leave a system dialog in front of
    # the next app. Return through Android Home, as crash_history() already does.
    ui.adb("shell","input","keyevent","KEYCODE_HOME")
    ui.adb("shell","am","start","-W","-n",PKG+"/.MainActivity")
    print("PASS: signed authenticated crash triage via Rust aggregation")

    prior_night=re.search(r"Night mode:\s*(auto|yes|no)",ui.adb("shell","cmd","uimode","night"))
    assert prior_night,"Unrecognized disposable emulator night setting"
    try:
        ui.adb("shell","cmd","uimode","night","yes")
        time.sleep(3)
        # A theme change after the disposable Settings crash can return to
        # Launcher and recreate Logger. Explicitly reopen and check its own
        # resumed activity and navigation instead of tapping a foreign surface.
        for attempt in range(3):
            launch=ui.adb("shell","am","start","-W","-n",PKG+"/.MainActivity")
            assert "Status: ok" in launch,"Could not reopen signed Logger after theme change"
            try:
                reliability.await_state(lambda: reliability.app_resumed(PKG),10,
                                        "Logger was not resumed after theme change")
                reliability.tap_nav("Settings",PKG)
                break
            except AssertionError:
                if attempt==2: raise
                time.sleep(1)
        # Owner-only local individual deletion on the same disposable synthetic
        # report. Use the pending filter (one reviewed fixture); first Cancel,
        # prove the report and unchanged eligibility remain, then Delete. The
        # real crash-triage fixture above must supply another actual saved report.
        before_delete=call("list_incident_reports",{"device_id":device,"limit":25})
        previous={r["id"]:r for r in before_delete["reports"]}
        assert item["id"] in previous
        assert len(previous)>=2 and before_delete["count"]==len(previous), "Must prove preservation of at least one real unrelated synthetic saved report"
        assert sum(r["status"]=="pending_deletion" for r in previous.values())==1, "Ambiguous synthetic deletion target"
        tap("Local issues")
        until("local archive restored","Saved issues",15)
        for _ in range(5):
            if ui.find("Reviewed") is not None: break
            ui.scroll()
        tap("Reviewed")
        for _ in range(5):
            if ui.find("App crash") is not None: break
            ui.scroll()
        tap("App crash")
        for _ in range(5):
            if ui.find("Delete report") is not None: break
            ui.scroll()
        tap("Delete report")
        until("explicit single-report deletion confirmation","Delete saved report?",10)
        Path("ui-tour/manual-delete-confirmation.png").write_bytes(ui.adb("exec-out","screencap","-p",binary=True))
        tap("Cancel")
        assert call("ack_incident_review",ackargs)["delete_eligible_at_ms"]==marked["delete_eligible_at_ms"]
        assert "evidence" in call("read_incident_report",args),"Cancel accidentally removed the retained report"
        tap("Delete report")
        until("manual deletion confirmation reopened","Delete saved report?",10)
        tap("Delete permanently")
        for _ in range(15):
            after_delete=call("list_incident_reports",{"device_id":device,"limit":25})
            remaining={r["id"]:r for r in after_delete["reports"]}
            if item["id"] not in remaining:break
            time.sleep(0.5)
        else:
            raise AssertionError("Confirmed local deletion did not remove selected synthetic report")
        assert after_delete["count"]==before_delete["count"]-1, "Manual operation must remove exactly one saved report"
        for rid, prior in previous.items():
            if rid!=item["id"]:
                assert rid in remaining,"Confirmed single deletion removed an unrelated report"
                assert remaining[rid]==prior,"Unrelated report metadata or review state changed"
        until("filtered local list refreshes to empty","No matching issues",15)
        Path("ui-tour/manual-delete-done.png").write_bytes(ui.adb("exec-out","screencap","-p",binary=True))
        ui.adb("shell","input","keyevent","KEYCODE_BACK")
        print("PASS: signed local report deletion Cancel preserved receipt/grace; confirmation removed only selected report, preserved "+str(len(previous)-1)+" unrelated report(s), and refreshed UI")
    finally:
        ui.adb("shell","cmd","uimode","night",prior_night.group(1))
        time.sleep(3)

finally:
    ui.adb("forward","--remove","tcp:18765",check=False)
    token=None
