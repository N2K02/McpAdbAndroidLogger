# Target SDK 37 readiness (Logger, 2026-12-31)

Compile SDK is 37.2, min SDK is 26; target remains 35 in this experimental PR. Raising the target is a behavioral migration, not a dependency refresh. This audit is source-based: API35 signed release CI is a baseline, not a claim of API37 or handset compatibility.

| Area | Current implementation and migration gate |
|---|---|
| Local network, Android 17 | The manifest lacks the new runtime `ACCESS_LOCAL_NETWORK` permission. Wireless ADB via shared adb-core/libadb uses local TCP and discovery; audit the shared library and app permission request, denial/revocation, retries and reconnect without prompting in a background service. Test wireless debugging/pairing, LAN discovery and reconnect after network change, while loopback MCP on 127.0.0.1:8765 and outbound Cloudflare remain distinct paths. Shizuku binder access does not prove ADB LAN compatibility. This is a concrete blocker to target 37. |
| UI and navigation | MainActivity already opts into predictive Back and edge-to-edge; verify Back from every settings subpage, Home default Back, landscape/large font, gesture and three-button navigation on API36 and API37, including system bar/cutout insets. API35 screenshot/semantic checks provide a reference only. |
| Background and boot | LogMonitorService is connectedDevice FGS, with corresponding manifest permission and Wi-Fi multicast prerequisite. BootReceiver starts only when boot settings permit and explicit Quit is not persisted. Verify user starts, notification denied/granted, screen-off, process death, reboot/upgrade, backend switches, active foreground service notification, worker quota/backoff and no restart after Quit. Android 16 job quota changes also affect existing target levels. Test actual Shizuku/ADB service behavior on API36/37. |
| Native and TLS | Bundled cloudflared/traceprocessor are executable native artifacts, not evidence of ABI or TLS behavior on newer API levels. Verify exact signed ABI payload, execution on 16KB devices, library loading and supported TLS/certificate transparency behavior for Java networking versus bundled binaries; do not reduce transport security or alter the live Worker to pass a test. |
| Storage and permissions | Current private app data/cache and share/intent entry points require real migration and install/upgrade checks. Verify export/open via supported URI grants, notification permission and Shizuku access independently of LAN permission. No broad storage permission workaround. |

Before bump: coordinate shared-core changes in its experimental PR and consume an approved published version; add deterministic permission-state tests (allow/deny/revoke/no retry storm), API35 control, API36/37 signed release launch/navigation/quit tests, then physical wireless ADB and Shizuku, background and boot tests with owner authorization. Do not merge/publish stable solely because compileSdk 37.2 and API35 CI pass.

## Baseline and limitations

The existing signed API35 x86_64 release smoke runs three cold launches, checks the local authenticated MCP listener after Android Home, then exercises live log features. Reliability coverage records `am start -W` TotalTime/WaitTime per run, display/API/ABI, app PSS where reported, teardown observation time, active-job status and screenshots for all root/settings pages plus font 1.3 and light/dark Settings. Quit is tapped in the actual UI; no force-stop during teardown, and a subsequent explicit reopen must restore one monitor service. A stopped, inert cached Android process is not a lifecycle failure. Finite observation is not proof about a 15-minute watchdog; existing lifecycle guards and cancellation of pending boot recovery complement the emulator check. Screenshots are visual review artifacts, not calibrated contrast or pixel-golden assertions. Startup/PSS are observational baseline data, not pass/fail performance thresholds. Physical battery drain, temperature and long-running privilege behavior remain unmeasured.

Official Android references:
- [Android 17 behavior changes for apps targeting 37](https://developer.android.com/about/versions/17/behavior-changes-17)
- [Local network permission](https://developer.android.com/privacy-and-security/local-network-permission)
- [Android 16 target changes](https://developer.android.com/about/versions/16/behavior-changes-16)
- [Android 16 changes affecting all apps](https://developer.android.com/about/versions/16/behavior-changes-all)
- [Foreground service changes](https://developer.android.com/develop/background-work/services/fgs/changes)
