# MCP APK installations

Settings → APK installations has one global permission and installation history. Enable it once to let connected MCP clients queue verified APK updates without further per-app approval or release channel selection. Previous per-app authorization does not silently enable this broader permission.

Call queue_experimental_update with device_id and apk_url. package_name is optional and, when supplied, must match the archive. The URL identifies the public GitHub release and channel (stable, experimental, beta or alpha). MCP can select any supported channel per request. get_deployment_status reports permission, active/queued requests and recent history. Successful queue admission is not proof of installation.

The logger independently checks the exact GitHub release asset, SHA-256 digest, version code and successful compatible CI build. Standard `experimental-pr-<PR>-run-<run>` and Gecko `experimental-gecko-pr-<PR>-run-<run>` tags both require the exact successful pull-request build number and a build commit linked to the tagged head. It downloads using NetworkCore on eligible Wi-Fi, parses the actual APK identity, requires an existing non-system launcher app, matching installed signing certificates and a strictly newer version. No arbitrary sources, downgrade, uninstall, first-time package install, or replacement of logger, LocalADB, NShield or Shizuku. Third-party releases must meet the supported release metadata contract. A failed verification never installs.

The phone must be unlocked with the logger and Shizuku running. Requests wait in memory for readiness up to 24 hours; process restarts clear them. Disabling the switch revokes pending requests and cancels transfers; an Android transaction already submitted may complete. The logger attempts relaunch and records post-install diagnostics separately. History retains 40 attempts. No repository list or periodic app polling remains; MCP must submit the APK URL when a build is ready. Normal shared updater remains manual.

The tool schema must be deployed to the Cloudflare relay as well as installed on the phone.
