# MCP ADB diagnostics (experimental)

## On demand only

Android diagnostic MCP requests execute bounded read-only snapshots and return. Private incident metadata/read/ack tools operate only on the app-private structured journal after local opt-in.
There are **no MCP-triggered background monitors, timers, streams, or remote
shell commands**. The optional local incident switch performs narrow crash/ANR checks (at most every 15 minutes) while the existing service and verified idle shell are available, independent of the relay, and observes severe Android thermal callbacks. No new wake lock, shell connection or AI request. Android's circular Logcat buffers permit repeated snapshots;
an agent may call again when it needs new evidence. A completed ADB request
can take longer than 10 seconds on a slow or blocked transport; a universal
10-second capture guarantee is not advertised.

Home and the Logs menu are for **manual Logcat**. Their cache, search count,
and captured-entry statistics are separate from MCP reads. Home additionally
shows a read-only MCP Logcat request count and active tool count. The Logs
page includes a **Search** button and owner-only TXT, JSON, ZIP export.

MCP Audits is the second main-navigation item, available only in the Android
UI. Remote access to audit history has been removed; request metadata remains
recorded locally for troubleshooting.

## MCP diagnostic features

- `list_logcat_profiles`: read built-in and locally saved tag profiles.
- `get_live_logs`, `search_logs`, `get_crashes`, `get_anrs`:
  bounded Android Logcat snapshots with optional verified package UID,
  tag/priority, PID, time, buffer, text and severity filters.
  Without `buffers`, `get_crashes`, `get_anrs` and `get_crash_triage` read
  Android's own crash buffer, including earlier days, plus the freeze rows that
  are left. A read with a package or tag filter searches everything the phone
  still holds and returns up to 2,000 matching rows; other reads take the
  latest 2,000 rows.
- `get_app_runtime`: exact-package, read-only snapshot of visible process IDs,
  per-app memory PSS (when exposed) and Android permission grant states.
  Raw process tables, package dumps and private paths are not returned.
- `get_app_ops`: read-only, allowlisted AppOps modes (audio recording, camera,
  location, notifications, background execution, overlays and media). No
  timestamps or proxy-attribution details are returned.
- `get_app_services`: exact-app ActivityManager service and foreground hints.
- `get_app_audio_state`: exact-app audio focus, playback and recording mentions.
- `get_app_jobs`: exact-app JobScheduler activity and restriction hints.
- `get_thermal_state`: available Android thermal severity and temperatures.
  These four commands return only sanitized counts/measurements, no raw dumps.
- `get_crash_triage`: group recent crash/ANR events by bounded, sanitized
  signatures. Optional package filter uses verified app UID and explicitly
  reports `insufficient_evidence` or `package_uid_unavailable` rather than
  claiming the app is crash-free. No raw stack traces are transmitted.
- `get_device_capabilities`: on-demand `dumpsys -l` service-discovery map.
  An advertised service may still reject privileged dumps. No root bypass.
- Audio and JobScheduler tools now include structured signal/restriction hints,
  while their current-state or quota verdict remains `unknown` without direct
  reliable platform evidence.
- `get_diagnostic_correlation`: sequential Logcat, CPU, memory and battery
  observations with a capture window and explicit non-causality caveat.
- Existing CPU, frame timing, battery, PSI memory, wakelock, screen-off,
  SurfaceFlinger and Perfetto tools remain available on demand.

Custom profiles are created/deleted locally in the Logs menu, validated
before private persistence, and only listed/read remotely. Presets include
`audio`, `crashes`, `performance`, `battery`, and `system`.

Sample Logcat arguments:

```json
{
  "profile": "audio",
  "tags": ["SEQ-Audio:V", "AndroidRuntime:E"],
  "buffers": ["main", "system", "crash"],
  "limit": 100
}
```

Sample app diagnosis:

```json
{"package_name": "com.example.app"}
```

## Important limitations

- Actual ADB capture keeps the LogFox-compatible `uid` and `epoch` output
  format regardless of the optional `format` argument. This is intentional:
  switching the transport format would break the existing parser. Use event
  timestamps and fields instead of assuming native `threadtime` output.
- ADB snapshot capture currently retains the newest 2,000 lines; old events
  already evicted by Android's Logcat ring buffer cannot be recovered.
- `since` filters parsed events, not a live kernel or continuous capture.
- Package filtering uses a verified UID mapping. Android framework logs under
  system UID are not falsely attributed to a target app.
- `get_app_runtime` is a sequential snapshot; reported processes may exit
  before subsequent commands. Android version, SELinux and OEM policies can
  prevent memory or permission details from being visible.
- Some existing SurfaceFlinger / Perfetto tools deliberately sample for 3–10
  seconds and alter transient TimeStats collection state. They are explicit
  tool calls, not persistent monitoring, and may exceed 10 seconds end to end.

## Recommended next tools

1. OEM-specific adapters for reliable *current* audio recording/focus state,
   with an explicit unknown fallback when Android hides the information.
2. Version-aware JobScheduler quota decisions and stopped-app restrictions,
   only when the corresponding system-service output can be attributed.
3. More complete crash signature correlation using additional verified
   platform event sources, without exposing another package's private data.
4. Per-device diagnostic capability probes that verify read permissions,
   not merely service presence, while remaining bounded and read-only.

Avoid remotely exposing arbitrary `adb shell`, `am` actions, writes to
system settings, permission grants, full bugreports, content providers, or
unredacted `dumpsys` output. Privileged ADB access does not imply root or
unrestricted access to protected Android app data.
