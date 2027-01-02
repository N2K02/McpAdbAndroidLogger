## Experimental
- Improved: Rust log parsing avoids redundant clearing of canonical row offsets while invalid rows retain safe fallback values.
- Added: Automatic verified APK deployments with per-app release channels and installation history.
- Added: Locally authorized MCP deployment status and update requests.
- Changed: Emulator checks are manual; automatic APK builds retain compilation, tests, lint and signature checks.
- Improved: Update status cards keep neutral backgrounds when checking, available, current or awaiting installation.
- Improved: Error details use a neutral panel instead of a large colored warning background.
- Improved: Status icons keep meaningful system accents while the text uses readable theme-matched colors.

- Added: Authorized component observations, semantic actions, app launch, window-only image feedback and automatic post-install UI smoke checks and bounded assertion-based functional test plans in a shared FIFO lane.

## Stable
- Added: Delete a single saved local issue with confirmation, without clearing Android Logcat or other reports.
- Improved: Crash and ANR attribution, structured evidence and diagnostic processing, with safe fallback on unsupported devices.
- Improved: Battery, wakelock, memory-pressure and thermal diagnostics distinguish missing evidence from measured values.
- Improved: Frame timing diagnostics flag sustained slowdowns within a single measured capture.
- Changed: Neutral charcoal surfaces and grouped Settings adapt the controls to the system theme.
- Improved: Update metadata validation, download handling and neutral update panels with system accents.
