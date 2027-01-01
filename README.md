# MCP ADB Android Logger

Android Logcat monitoring and a bounded diagnostic AI MCP bridge, using the **same shared N2K02 template** as mRadio and AAYouTube.

**Development:** reuse the single `experimental` branch/PR for Shizuku changes. Protected stable branches accept changes only through reviewed, green CI. GPL-3.0-or-later (LogFox-derived parsing).

## Stable and experimental: one Shizuku APK per channel

The release layout is **one Stable release** and **one Experimental release**, each published directly to GitHub Releases with **one Shizuku APK** (no grouped download releases). The canonical branches are `main` (stable) and `experimental` (experimental). Existing signed Shizuku APKs and their signing lineage must remain update-compatible.

**Branch consolidation:** [PR #59](https://github.com/N2K02/McpAdbAndroidLogger/pull/59) migrates Shizuku stable onto `main`. After it is merged and the stable release verifies successfully, `main-shizuku` can be retired; use `experimental` for future Shizuku changes. Historical integrated-ADB releases must not be offered as Shizuku updates, and previously published versioned releases should remain available for update continuity.

See [Release channels and cleanup policy](docs/RELEASE_CHANNELS.md) for the rollout and deletion gates.

## Start here: public MCP connection through Cloudflare Worker

**Cloudflare Worker setup is required only once.** Cloudflare **Deployments → Ready** means the code deployed, not that the Android app can be reached.

**Verified deployment gotcha:** The Worker needs a **runtime secret** called `DEVICE_TOKEN` (32+ characters) under **Worker Settings → Variables and Secrets**. A build-time variable is not sufficient. Without the runtime secret, the Worker returns `503 Stable relay is not provisioned` and Android remains **Offline** even if the Worker shows **Ready**. The `MCP_ROUTE` Durable Object binding must also be present.

1. Deploy **Worker** (not Cloudflare Pages/static site) from GitHub `main`: root directory `stable-relay`, build command **None**, deploy command `npx wrangler deploy`, Worker name `mcpadbandroidlogger` as defined in `stable-relay/wrangler.toml`.
2. Add **runtime Secret** `DEVICE_TOKEN` with your own private 32–256 character secret and deploy it. The phone **Worker registration secret** must be exactly the same value.
3. In Cloudflare **Domains**, copy the actual `https://<worker>.<your-subdomain>.workers.dev` hostname. Append `/mcp`. Do not use GitHub Pages or the hidden Quick Tunnel URL.
4. Android **Settings → MCP connection → Public MCP**: enter the complete Worker `/mcp` URL and **Worker registration secret**, tap **Save and connect → Start server → Reconnect tunnel**.
5. When Android reports **Online**, add the single `/mcp` URL to a compatible remote MCP client using **OAuth + Dynamic Client Registration (DCR)**. Your separate existing **MCP client access key** remains unchanged and is entered only on the OAuth approval page.

**Offline diagnosis:** In Chrome open your real Worker address ending in **`/health`** (not `/mcp`). `Stable relay is not provisioned` means the runtime `DEVICE_TOKEN` is missing; `Android phone is offline or route expired` means the device has not registered a fresh tunnel; `Android tunnel unavailable` means the route exists but the tunnel is unreachable; `{"service":"mcp-adb-logger","status":"ok"}` means the Worker reached the phone. Keep your keys private.

**Full step-by-step setup and troubleshooting:** [Cloudflare Worker permanent URL guide](stable-relay/README.md). This includes where to set runtime secrets (not build variables), Durable Object checks, HTTP errors, connection recovery, OAuth and security guidance.

## Components

- **Android app:** Material 3 Expressive via `dev.n2k02:theme:0.1.0-exp-bbf520932885`, mRadio-style navigation, Logs, settings and Quit.
- **In-app updater:** `dev.n2k02:updater:0.1.0-exp-11a68d0c2f74`, Shizuku-scoped stable/experimental channels, shared update UI and signer validation.
- **Privileged shell:** external Shizuku service and its authorized Binder-backed shell. This app's Shizuku variant does **not** embed an ADB pairing/TCP transport.
- **Logcat:** on-demand bounded snapshots through Shizuku shell access (no continuous polling), LogFox-inspired parsing, package/UID filtering and crash/ANR detection; read-only.
- **MCP gateway:** outbound HTTPS ingestion and authenticated Streamable HTTP MCP server. The gateway cannot execute device commands.

## Build

Requires JDK 17, Android SDK platform 37 and `N2K02_PACKAGES_TOKEN` with read:packages access to `N2K02/n2k02theme` and `N2K02/n2k02updater`:

```bash
export N2K02_PACKAGES_TOKEN='your_read_only_package_token'
./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

This repository's Actions secrets must be configured; secrets from other repositories are **not inherited**. CI uses its GitHub token as a fallback if both packages grant this repository access.

## Device setup

1. Install the Shizuku APK and install/start Shizuku (or the supported LocalADB-hosted Shizuku server).
2. Authorize this app in Shizuku, then verify its status in the app's Shizuku settings. The privileged shell should pass its expected shell-identity check before log access.
3. Use **Logs → Search** or a read-only Logcat MCP tool. Each request reads a bounded snapshot, without continuous capture.
4. For remote AI access, follow the Cloudflare Worker setup above. Use the existing public MCP URL, OAuth/DCR and client access key; do not rotate credentials to troubleshoot a Worker deployment.

The embedded ADB pairing-code UI, TCP/5555 promotion and wireless debugging recovery belong to the historical integrated-ADB variant, **not** the Shizuku release.

## Legacy external MCP gateway (optional, not the recommended phone-hosted flow)

The following Docker/Python gateway setup is legacy functionality and **is not required for the permanent Cloudflare Worker URL**. Its `DEVICE_API_KEY` and `MCP_CLIENT_TOKEN` settings are **not** the Worker `DEVICE_TOKEN` and should not be entered in the Android Public MCP card.

The app's **Generate secure keys** button only creates secrets; it does not register or deploy a public hostname. **Test gateway** calls the non-sensitive public `GET /health` endpoint to verify that the deployed HTTPS gateway is reachable, but does not authenticate the MCP client. Key rotation requires updating gateway environment variables and restarting the gateway. Don't give Claude or ChatGPT the **device upload key**; use the separate **MCP client token**.

```bash
export DEVICE_API_KEY='different-strong-device-secret'
export MCP_CLIENT_TOKEN='strong-ai-client-secret'
docker compose up --build -d
```

By default Docker binds only localhost:8000. Put an authenticated TLS reverse proxy in front of the service. Mobile ingestion uses `POST /ingest` with `X-Device-Key`; MCP clients use `Authorization: Bearer <MCP_CLIENT_TOKEN>` against `/mcp`. **Do not expose plain HTTP publicly.**

MCP tools: `get_device_status`, `list_installed_apps`, `get_live_logs`, `search_logs`, `get_crashes`, `get_anrs`. These are read-only, bounded and redact common secrets. Device monitoring starts and stops locally, not through an AI command.

A static bearer-token MCP gateway is compatible with clients supporting that authentication method. **Claude's remote MCP connector may require an OAuth-capable proxy/provider**; the Android app does not make custom MCP connectors available in the official ChatGPT Android app. Both require supported client configuration.

```bash
python -m pip install -r gateway/requirements.txt
pytest gateway/tests
```

## APK configuration: stable and experimental

**After PR #59 cutover**, publish only two user-facing Shizuku channels:

- **Stable:** source `main`, tag `shizuku-vX.Y`, signed asset `McpAdbAndroidLogger-SHIZUKU-X.Y.apk`.
- **Experimental:** source `experimental` through its PR into `main`, prerelease tag `experimental-shizuku-pr-N-run-R`, signed asset `McpAdbAndroidLogger-SHIZUKU-X.Y-experimental.R.apk`.

Stable and Experimental publish directly to their versioned GitHub Releases from `main` and `experimental` respectively; do not create `downloads-stable` or `downloads-experimental` grouped releases, and do not add ADB APK assets. Release tags, version metadata and Shizuku track selection must remain compatible with existing installed Shizuku builds. ADB-to-Shizuku switching is a manual migration, never an automatic update. Avoid lowering versionCode or changing the application ID or signing identity.

The release workflow builds/tests a debug APK, then publishes an R8-minified **release** APK signed with the configured release key. Secrets missing or a signing mismatch must fail CI; never publish a debug-signed fallback. Require gateway tests, unit tests, Android lint, signed APK verification, release-contract checks and all branch protection checks before a stable publication.

Older architecture-specific releases and grouped-download tags are historical; they do not drive update selection. Preserve versioned releases until the new stable release and updater continuity are verified on a device. See [Release channels and cleanup policy](docs/RELEASE_CHANNELS.md).

## Hardware validation needed

Verify Shizuku authorization and restart/reboot recovery, Android 13+ Logcat access, foreground-service lifecycle, update signer/version continuity, and Cloudflare Worker/OAuth connectivity on an actual device. A green CI build alone cannot establish device-level reliability.

## Permanent MCP URL (Cloudflare Worker)

The embedded Cloudflare Quick Tunnel remains an internal Android transport.
The app presents only **one permanent public MCP URL** and **one persistent MCP
client access key** on a single **MCP connection → Public MCP** card.
Cloudflare Worker + Durable Object provides the permanent address; the app
publishes each newly connected hidden `trycloudflare.com` address to it
automatically using a separate private device registration token. Neither
reconnecting nor restarting the app rotates the MCP client key. OAuth remains
on the Android phone, and the Worker stores no logs.

**GitHub Pages cannot provide `/McpAdbAndroidLogger/mcp` as a functional
endpoint** because it cannot run an HTTP/OAuth reverse proxy. The stable endpoint
must be a real server-side Worker, for example
`https://mcpadbandroidlogger.<your-account-subdomain>.workers.dev/mcp`.
See [stable-relay/README.md](stable-relay/README.md) for the one-time Worker
deployment and secret configuration. Cloudflare account access is unavoidable;
there is no way to deploy a permanent URL from a GitHub Pages static repo alone.
Never commit a registration secret to source control.

## Phone-hosted MCP (no separate server)

Opening the app starts a bounded diagnostic **local MCP server** at
`http://127.0.0.1:8765/mcp` in the foreground service. Supported ARM64
phones also run Cloudflare Quick Tunnel in the app, forwarding traffic to the
local server through the single configured permanent Worker endpoint.
The changing Quick Tunnel URL is deliberately hidden and is never a user
connection option. No Docker, Termux, or separate PC is needed.

On the **Public MCP** card, configure the deployed Cloudflare Worker URL
and private registration secret once. After connecting, copy the one permanent
MCP URL and the existing MCP client access key. The key stays the same across
normal reconnects, tunnel renewals, device restarts, and app updates. Some
clients require OAuth and account-side connector approval; those requirements
cannot be bypassed.

The loopback server address works only with apps on the Android phone; GitHub
Pages cannot proxy cloud-hosted ChatGPT/Claude traffic. The app uses JSON-only
Streamable HTTP MCP responses; its hidden Cloudflare Quick Tunnel URL may
change without altering the public Worker URL.

The signed APK contains the official Cloudflare 2026.10.7 ARM64 binary
verified with SHA-256. Other CPU architectures expose only local MCP.
No executable is downloaded at runtime. The server binds to 127.0.0.1,
validates Origin, uses constant-time bearer-token authentication and strict
request size limits. Log tools trigger one bounded, read-only Shizuku shell Logcat dump, redact
results and return them; they do not grant an MCP client arbitrary shell access.

Logcat is idle between explicit refreshes; Quit stops the service, local MCP,
and Cloudflare tunnel. Foreground-service and battery restrictions may stop
background connectivity. The previous external gateway implementation is
retained for legacy use but no longer uploads logs in phone-hosted mode.

## MCP package filtering (remote Logcat tools)

The Android **Logs** page already has an app/package picker. **Remote MCP
clients now have their own optional `package_name` argument**, independent of
the phone's UI filter, on `get_live_logs`, `search_logs`, `get_crashes` and
`get_anrs`. To find exact names call `list_installed_apps` first (the Shizuku
shell lists third-party packages with UID mappings).

For example, ask your connected MCP agent to call
`get_live_logs` with `{"package_name":"com.example.app","limit":100}` or
`search_logs` with
`{"package_name":"com.example.app","query":"exception","limit":50}`.
You can similarly filter `get_crashes` and `get_anrs`. The
`after_cursor`, `level` and `query` options on `get_live_logs` continue
to combine with the package filter as before.

**Matching is UID-based, not a substring of the log message.** If a requested
package has no verified UID mapping or is not currently discoverable, the
query returns **no entries**, never all-device logs. Omit `package_name` to
read logs from all captured packages. Android-system crash/ANR records may use
system UIDs rather than the target app's UID and therefore may not appear in a
package-scoped query; omit the filter to investigate such records.

All filtering is read-only: each MCP log query triggers one bounded Android Logcat
snapshot, followed by filtering of the deduplicated 2,000-entry in-memory cache.
This preserves cursor continuity and local review without continuous collection.
**MCP request arguments affect only that MCP response.** The server does not
change the Logs screen's package picker, text search, severity, time/crash
filters, selected app, or last manual-refresh marker. It does not narrow
the on-device list to the events returned by the remote query. Logs fetched by
an MCP request may enter the shared bounded cache, but the local UI continues
to display them using only filters chosen on the phone.
Permissions, public MCP URL, registration token, and client access key are
unchanged. Update the experimental APK to receive this behavior.

## Home, MCP Audits and manual Android Logcat

The bottom navigation is **Home · Audits · Logs · Settings · Quit**.
Home shows connection health, Local issues and MCP activity (read count, active
tools and last read time). Manual Logcat is available only from Logs. Home has
no performance or connection tabs, and MCP reads never modify manual Logs or
manual search statistics. Shizuku access and MCP connection settings remain under Settings.

**Logs** is for manual Logcat only. Tap **Search** for an explicit device
snapshot, then use its app, severity, time, text, tag or PID filters. The
2,000-entry private local cache and its export are separate from MCP captures.
Copy or export redacted TXT, JSON or ZIP (TXT + JSON) through Android's
document picker. Custom diagnostic tag profiles can be saved/deleted locally,
and MCP agents can list/use those profiles but cannot edit them.

After each search a **smart summary** appears above the rows: crashes, frozen apps and errors that
keep repeating, with a plain explanation where the cause is well known. Tap one to see its rows. It
works entirely on the phone, reads nothing extra and sends nothing. Errors that repeat on three
different days are learned as this phone's normal noise and left out; only numbers are remembered,
never log text.

**Audits** is the second root destination. The app-private audit journal
remains available locally, but MCP agents cannot request audit history.
Remote Android diagnostics are on demand; no broad background capture, streaming or arbitrary shell access. Optional locally enabled structured incident retention performs one narrow local crash/ANR scan every 15 minutes at most while the existing service and verified idle shell are available, independent of the remote relay. See
[Diagnostic MCP tools](docs/DIAGNOSTIC_LOGCAT.md).

## Shizuku access and persistent background MCP

The canonical app uses **Shizuku Binder-based privileged shell access** and does not perform embedded ADB pairing, TCP/5555 promotion or ADB key management. The historical integrated-ADB implementation remains isolated from Shizuku releases.

The phone-hosted MCP listener and tunnel run under the app's foreground service and can continue when the UI is closed, subject to Android battery, task-manager and foreground-service policies. Cloudflared retries transient network errors. Stopping the server or using Quit stops app-owned MCP, tunnel and diagnostic work; it does not stop the external Shizuku service.

## OAuth for any remote MCP agent (Claude, ChatGPT, other providers)

The same public HTTPS MCP URL supports OAuth 2.1 Authorization Code + S256 PKCE,
Dynamic Client Registration (DCR), Protected Resource Metadata (RFC 9728),
Authorization Server Metadata (RFC 8414), refresh token rotation and revocation.

1. Add the public MCP URL to any compatible client's remote MCP connector.
2. Choose OAuth and automatic client registration (DCR). Claude may also offer
   "Use published identity"; select **Register automatically** for this server.
3. Check the registered client name AND actual callback domain on the approval
   page. Enter your existing MCP client key only on the phone-hosted approval
   page, not in the third-party service's custom HTTP headers.
4. Approve. The remote client receives separate opaque OAuth access/refresh
   tokens scoped only to `logcat:read`, never the existing key.
5. Settings → MCP connection → Authorized MCP agents can revoke individual
   clients without affecting the others. Rotating the master key revokes all
   outstanding OAuth tokens as well as any legacy direct-key access.

Android tools remain read-only; optional app-private incident acknowledgements change only the retained review journal. OAuth client
registration works with arbitrary compatible vendors (no provider allowlist);
clients must provide secure registered redirect URIs, and the approval page
displays the real callback host for explicit verification. This app currently
uses **DCR**, not Client ID Metadata Documents (CIMD): choose DCR where a client
offers both. A few clients may require CIMD, confidential client credentials
or external OAuth hosting and therefore cannot connect to this version.

Phone-hosted OAuth remains available only while the connectedDevice foreground
service and its public tunnel are running.


## OAuth consent on Android browsers

The approval page keeps keyboard input inside the browser: pasting the MCP
access key automatically blurs the password field and focuses **Approve access**
without submitting on its own. The button is disabled once submitted to avoid
accidental duplicate POSTs. A second request using an already-approved ticket
shows a friendly completion page; it never grants a second code. The first
successful approval returns HTTP 302 to the registered OAuth callback. For
connection verification, look for a subsequent POST /oauth/token with HTTP 200
and an authenticated MCP initialize in the audit, not only the approval 302.

## Chrome/Safari consent redirect compatibility

The OAuth consent page applies a callback-specific CSP: its form action stays
same-origin (`POST /oauth/approve`), while the browser may follow the
successful HTTP 302 redirect to **only the previously registered callback
origin**. A blanket `form-action 'self'` blocks this redirect in Chrome and
Safari after the server has already consumed the approval ticket, leaving the
button stuck at "Approving…" even though the audit shows HTTP 302. The CSP on
all other responses remains restricted, and the server never sends the shared
access key to the OAuth client. Security regression tests cover exact callback
origins, local loopback ports, hostile URI input and retry forms.

## MCP OAuth compatibility references and verification

This phone-hosted server follows the OAuth authorization-code + PKCE flow and
publishes RFC 9728 protected-resource metadata, RFC 8414 authorization-server
metadata and a DCR registration endpoint. Follow the official references:

- MCP SDK end-to-end OAuth story:
  https://github.com/modelcontextprotocol/python-sdk/tree/main/examples/stories/oauth
- MCP SDK authentication server/client example:
  https://github.com/modelcontextprotocol/python-sdk/tree/main/examples/servers/simple-auth
- ChatGPT remote MCP authentication:
  https://developers.openai.com/plugins/build/auth
- MCP authorization specification:
  https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization

Connect ChatGPT using the **public HTTPS /mcp URL**, OAuth with **dynamic
client registration (DCR)** and S256 PKCE. This version does not yet support
Client ID Metadata Documents (CIMD); never advertise CIMD until fetching and
verifying remote metadata can be done safely with SSRF protection. Clients
using the DCR registration endpoint remain compatible.

The MCP audit sequence should show: initial 401 challenge; discovery (200);
DCR registration (201); authorization page (200); approval (302);
**POST /oauth/token (200)**; **POST /mcp initialize (200)**; tools/list (200).
If token exchange fails, the audit Reason now distinguishes unknown/replayed
codes, a mismatched redirect URI, PKCE verifier failure, changed resource,
and revoked or expired refresh grants **without exposing secret values**.
A 302 approval by itself does not mean ChatGPT finished connecting.

Do not rotate the public URL or access key during the OAuth flow. If the
callback cannot reach ChatGPT, restart connection setup using the current URL.

## Clear Logcat and reset Home cards

- **Logs → Clear** removes only captured in-memory Logcat events, preserving
  Android's original system buffers. An in-flight snapshot result is discarded
  so it cannot refill the list with pre-clear entries.
- **Logs → Clear device Logcat (all buffers)** requires a separate confirmation,
  a connected and newly verified Shizuku shell UID 2000, and executes
  `logcat -b all -c`. This deletes Android's available system-wide Logcat
  buffers (including logs from other apps). It resets the app's captured-log
  cache, dedup window and current-session counters only on success. New
  events appear after the next explicit manual or MCP refresh.
- None of these actions deletes **Audits** records; use that
  screen's separate Clear history button for the private MCP audit journal.

These are on-device UI actions only. No remote MCP clear/reset tool exists.

## Audits

The **MCP audits** page captures MCP JSON-RPC requests processed by the
embedded phone server, linked to the OAuth agent's registered name, callback
domain and client ID. Direct shared bearer-key requests appear as **Direct
key** (that key cannot identify which application sent them). Unauthorized MCP
attempts are counted but their untrusted payloads and submitted credentials
are not stored.

For each request the screen shows timestamp, agent, method/tool, result,
duration, and expandable **sanitized request and response payloads**. Requests
and responses are recorded at the server socket after writing the response,
before any further tunnel or external network transport. The audit can show
what was handed off to the network, not prove that the remote AI received it.
All audit payloads are redacted and bounded: input previews are limited to
10,000 characters, response previews to 25,000 characters, with truncation
labels; the actual MCP response is never shortened. Only the latest 160
records persist in app-private **no-backup** storage. Audits are preserved
across app Quit and restart until cleared or overwritten by retention.

Search and filter by agent, tool, status and time. Tap an entry to see payloads
and copy details. **Export** uses Android's system document picker to save the
filtered audit snapshot. **Clear** deletes the local journal without revoking
the agents or clearing Android Logcat. No OAuth browser authorization forms,
API keys, bearer tokens or HTTP headers are written to the audit journal.


## CPU and graphics performance snapshots (on demand)

The **Home → CPU & frame timing** card requires verified local Shizuku shell
UID 2000. Nothing polls CPU or GPU in the background. Remote MCP agents can
request one of the following read-only tools after installing the experimental
APK and refreshing their MCP tool catalog:

- **get_cpu_usage**: one short Android top process sample, listing PIDs,
  process names, resident memory and CPU percent. Optional exact
  package_name filter and limit 1–50. Multicore CPU can exceed 100%.
- **get_frame_timing**: requires exact package_name. Reads Android gfxinfo
  framestats and returns recent UI frame-count, p50/p95/p99/worst frame times,
  slow-frame count, and (where available) GPU completion latency.
  frame_budget_ms defaults to 16.67 (60 Hz reference); use 8.33 for
  120 Hz. Allowed range is 5–50 ms.
- **get_performance_snapshot**: combined CPU sample and optional
  package-specific UI frame timing.

These are **not** raw GPU hardware-utilization counters. gfxinfo may not
capture video/SurfaceView or Vulkan/OpenGL rendering. The optional
GPU-completion latency includes scheduling and must not be treated as GPU
execution time. When UI frame stats are unavailable, the response is
no_ui_framestats, not an invented 0% GPU load.

Only fixed built-in commands are executed by the authorized Shizuku shell
client; package names are strictly validated to prevent shell argument
injection. There is no public arbitrary-command endpoint, no daemon running
CPU/GPU probes, no persisted traces, and no file writes. One performance
request at a time is accepted. Each shell command has a finite timeout and
responses are bounded.


## Portrait-first Logs, Filters and Storage tabs

The **Logs** destination is optimized for a portrait phone with three internal
tabs: **Logs** (dense, expandable log rows with search, refresh and overflow
actions), **Filters** (application, level, time, crash/ANR, tag, PID and reset),
and **Storage** (today's private cache, count, export, clearing actions and
the explicit system-wide device Logcat clear). The Log list takes all
remaining height; rows expand on tap for PID/UID and Copy.

While the foreground MCP service is active, the app rotates its **private,
in-memory** Logcat buffer at local midnight, resetting that day's counters
and deduplication window. The daily task performs no shell commands. Each
manual or authenticated MCP Logcat refresh accepts entries from the current
local day only, even if Android's system-wide logd still contains earlier
messages. The rolling cache remains capped at **2,000 entries**, with
monotonic MCP cursors. Stopping the service stops the midnight task. There is
no ongoing Logcat sampling: new messages are collected only when requested.

**Daily rotation NEVER runs `logcat -c` or deletes Android's system buffers**.
Clearing the actual device Logcat requires separate confirmation in the More
menu. Export anything you wish to retain before the local midnight rollover;
the app deliberately does not save previous days' captured logs.

Manual capture statistics continue to use the local day and reset at local
midnight; they are no longer displayed on Home. Performance snapshots perform no background CPU/GPU polling;
parsing of potentially large gfxinfo output is dispatched off the UI thread
and only the latest 240 UI frame records are retained.


## Portrait Logcat and MCP audit retention

The portrait-first Home screen uses **Overview / Performance / Connection** tabs,
retaining the global **Home / Logs / Settings / Quit** navigation. Overview
shows compact daily captured/buffered/read-cycle/last-refresh metrics and
quick access to connection status. Only the Performance tab starts manual
CPU or UI frame probes; no CPU/GPU background sampler is enabled.

The Logs tab includes compact in-place App, Level, Time and Crashes/ANRs
filters. Every line shows a prominent color-coded severity indicator and a
chevron. Tap any line to expand its full, redacted message, severity name,
tag, millisecond timestamp and PID/UID; Copy remains protected by redaction.
More detailed filter options are in Filters; cache controls are in Storage.

**MCP audits are also current-day only.** The app-private atomic audit journal
keeps a maximum of 160 sanitized entries for the local calendar day. Older
entries are permanently pruned at midnight while MCP Logger runs, on restart
or opening the audit page, on an MCP audit query and on each new audit write.
The midnight task performs no shell commands. In-memory reuse avoids
re-reading the audit JSON file for each request. Export needed audit
history before the local midnight cutoff. This does not clear Android
Logcat, stored exports or revoke MCP agent authorization.


## On-demand device health and screen-off investigation

**Home → Performance → Device health** includes Battery, RAM / PSI,
Wakelock snapshot, Start baseline and Compare. Equivalent authenticated MCP tools
require verified Shizuku shell UID 2000:

- get_cpu_usage: already implemented; a single bounded top process sample.
- get_battery_diagnostics: battery level, charging state, temperature and
  available per-UID estimated mAh **since the last charge**, with the time on
  battery and with the screen off that they cover. These estimates
  are not current electrical power or guaranteed individual-app attribution.
- get_memory_pressure: /proc/meminfo RAM and swap plus Linux memory PSI
  10/60/300-second stall percentages when accessible.
- get_wakelock_usage: currently held partial CPU wakelocks from dumpsys power,
  plus cumulative per-UID partial-held time from batterystats checkin. Modern
  Android `awl` aggregate counters are preferred; `wl` tag-level counters
  are the fallback, with version-tolerant parsing. Shared UIDs are labeled
  conservatively; raw wakelock names/tags never leave the phone.
- get_screen_off_baseline: explicit in-memory counter snapshot. Turn off the
  screen after invoking it. **No timer, sampler or wakelock is started.**
- get_screen_off_report: explicit second read showing the delta in the
  system-reported screen-off time, the largest per-UID partial wakelock
  hold deltas and the estimated mAh each UID used since the baseline. Keep
  the phone unplugged throughout. Durations can overlap and exceed elapsed
  time. Counters that reset are reported as unavailable, not as zero.
- get_surfaceflinger_layers: one bounded `dumpsys SurfaceFlinger --list`
  snapshot, matched against actual installed Android packages to return
  **per-package layer counts only**. The raw layer/window names can include
  private activity or notification text and are intentionally discarded.
  Package layer counts are not per-app rendering rates, compositor CPU or
  hardware GPU usage. Shizuku/Android permission limitations are reported explicitly.
  A matching read-only button is available under Home → Performance →
  Device health.
- get_surfaceflinger_activity: one explicit 3–10-second TimeStats window (default
  5 seconds), returning installed-package frame counts, dropped frames, FPS
  estimates, and a **shared SurfaceFlinger process CPU percentage** across that
  interval. Rankings reflect frame activity and *cannot allocate compositor CPU
  to any one app*. TimeStats `-clear -enable` resets device-wide TimeStats at
  the start and `-disable` is called on completion or cancellation.
- get_surfaceflinger_perfetto: the same short TimeStats/CPU snapshot plus a
  temporary Perfetto trace with `android.surfaceflinger.frametimeline`,
  `sched/sched_switch` and process metadata. On ARM64 builds it uses a
  **build-time SHA-256-verified official Perfetto Trace Processor v57.2** bundled
  as an executable installed native library, when Android has no system
  `trace_processor_shell`. It runs through the existing verified Shizuku shell
  UID 2000, only during an explicit deep diagnostic. The binary is 13.1 MB
  uncompressed, so the APK becomes larger; it is never downloaded at runtime.
  Other ABIs and devices that reject native binary execution safely report
  `processor_unavailable`/`capture_unavailable` with TimeStats fallback.
  The Shizuku variant relies on authorized Shizuku shell access; no root permission is required.
  The CPU/TimeStats endpoint is captured before SQL trace analysis for
  consistent timing. Only aggregate verified-package frame/jank counts and
  shared compositor scheduled CPU time are returned; raw trace data, window
  titles and layer names never leave the phone. Trace files are bounded
  (16 MiB) and deleted on normal or exceptional termination; abnormal
  process death may prevent immediate cleanup. No background tracing,
  polling or remote arbitrary shell is introduced.
  Two buttons (Render activity / Deep Perfetto) appear in Home → Performance.
  The deep analysis now performs an actual shell UID 2000 processor execution
  probe before recording, preserves the original shell command exit codes, and
  returns privacy-safe statuses independently for capture, processor execution,
  FrameTimeline SQL and scheduling SQL:
  `perfetto_capture_status`, `perfetto_processor_status`,
  `perfetto_frame_status`, `perfetto_scheduler_status`,
  `perfetto_trace_bytes` and `perfetto_processor_source`.
  SQL uses a CSV-producing Trace Processor `query` command (with `-Q`
  compatibility fallback for older processors). Unsupported SQL schemas,
  missing data sources, shell execution restrictions, empty frame results and
  missing scheduling events are distinct outcomes, not all reported as
  `processor_unavailable`. If shell UID 2000 cannot execute the bundled
  library in place, an optional fallback copies the same verified executable
  to a random-named `/data/local/tmp` shell-only path (0700), probes it and
  deletes that copy in noncancellable cleanup; no persistent daemon is started.
  The response then uses `perfetto_processor_source: bundled_arm64_shell_copy`.
  Only categorical error codes are returned; no raw trace, CLI error strings,
  window titles, paths or SQL are sent to ChatGPT.
  The follow-up reliability pass differentiates `source_table_missing`,
  `source_column_missing`, `sql_syntax_error`, and `cli_unsupported`
  rather than attributing all of these to the processor itself. Trace Processor
  queries now limit output rows and bytes and use `--no-ftrace-raw` to reduce
  temporary analysis memory. The system CLI fallback is attempted only for
  unsupported CLI flags, not for unavailable device trace data. These are
  bounded best-effort diagnostics; an Android build that does not expose a
  trace source cannot be made to produce that source by Shizuku or shell UID
  2000. Partial captures continue to return TimeStats and process CPU.
  MCP socket handling now uses a bounded worker queue with capacity for
  independent health requests. The stable relay heartbeat's
  once-per-minute check, which uses the network only when a renewal is due, also triggers a debounced tunnel restart after three successive
  observations with no live Cloudflare tunnel, including a stale edge log state
  or a stopped supervisor, while retaining the configured URL and credentials.
  Worker registration failures show a bounded error code and retry without
  rotating the tunnel merely because the Worker is unavailable. Quit closes
  the activity, cancels recovery, and shuts down the tunnel and shell; an
  explicit reopen waits for teardown. No additional polling loop is introduced.



These tools do not alone establish why a phone is hot. An active wakelock
is not proof of CPU load. OEM builds may restrict batterystats data; missing
metrics are explicitly reported as unavailable. When `/proc/pressure/memory`
cannot be read, `get_memory_pressure` preserves the RAM/swap figures and
reports the PSI reason as `permission_denied`, `not_supported`, or
`unavailable` rather than silently replacing it with zero.
PSI cannot be reconstructed accurately from swap or available RAM alone.

SurfaceFlinger is Android's shared display compositor, not a package. Its
individual CPU usage cannot identify an app at fault. The
`get_surfaceflinger_layers` tool shows a **single point-in-time list of
package-associated surface counts**, with no private layer names. The new
TimeStats and Perfetto tools improve **frame activity attribution**, and
synchronize a compositor CPU sample over the same interval, but they still
cannot provide an exact per-app share of SurfaceFlinger CPU. Actual correlated
FrameTimeline records require a compatible trace processor; the verified
ARM64 processor is now bundled at build time and selected only on demand.
Device SELinux, trace permissions and hardware/ABI support still vary.

Commands are fixed read-only shell literals, bounded in time and output,
and executed only for authenticated, explicit user requests. MCP cannot send
arbitrary shell commands. In-memory baselines clear on Stop/Quit and are not
persisted. Existing logging/OAuth behavior is retained.

**Install the updated APK and refresh/reconnect the MCP integration** to
discover the new tools; older APKs can still advertise just the original six.


### Verify the MCP tool catalog after an APK update

The **existing** `get_device_status` tool reports
`mcp_catalog_revision`, `mcp_tool_count`,
`mcp_tool_names`, `on_demand_health_available`, and
`on_demand_health_ready` without running any privileged diagnostics.
The current Shizuku catalog contains **29 built-in tools**, including
`get_app_runtime`, `get_app_ops`, and four read-only system diagnostic tools. The MCP audit tool is not exposed.
`get_device_status` reports the installed catalog revision.

If ChatGPT still offers only the original six tool names but
`get_device_status` reports 29 built-in tools, the phone server is updated
and the *ChatGPT MCP integration's cached tool schema* is out of date.
Reconnect or re-add the existing MCP integration (using the same public MCP URL
and authorized access) to force tool rediscovery. Merely rebuilding or
restarting the Android app cannot force a client that cached `tools/list`
to update its exposed command definitions. If the status response lacks the
`mcp_catalog_revision` field, the app running on the phone is an older build
or the connector is pointed at another server; verify installed APK and MCP URL.
No access keys, OAuth tokens or raw log payloads are included in this status.


## Authorized MCP agents: registration dates and duplicates

The **Authorized MCP agents** section on the Connection page now displays each
active agent's **Added** date/time (the first successful OAuth authorization)
and a short client ID suffix to distinguish similarly named registrations.
Existing authorizations that predate date tracking are labeled
**Unavailable (authorized before update)** rather than assigned a fake date.

Dynamic OAuth client registration (DCR) can legitimately create a new client
ID every time an agent is re-added. After the **new** registration successfully
exchanges an approved authorization code, the server automatically retires
older registrations with the same agent name, callback domain **and full set of
redirect URIs**, including their access/refresh tokens and pending codes.
Registering without completing authorization does **not** revoke an existing
working connection. Different callback URL sets or other providers are kept.
Existing duplicate entries with unknown dates can be identified by their short
client IDs and individually revoked; the app does not arbitrarily guess which
legacy authorization is newest. OAuth secret values remain hidden.

### Experimental native log parser

Large on-demand Logcat snapshots can use a small, dependency-free Rust parser (`native/log-parser`) for canonical ASCII epoch/UID rows. Kotlin preserves the original line, timestamp conversion, filtering, crash summaries and redaction; noncanonical/Unicode rows, tiny snapshots and unsupported native ABIs use the existing Kotlin parser. There is no new background collector, privilege or network access. The native component is loaded lazily only when parsing a sufficiently large snapshot, and its memory is bounded to the incoming snapshot plus a fixed maximum number of UTF-16 offset records. It uses `no_std` in production, not an embedded Rust runtime with third-party crates.

Build on Linux/macOS with Rust **1.101.0**, Android NDK **28.2.13676358**, and `aarch64-linux-android`, `x86_64-linux-android`, `armv7-linux-androideabi` and `i686-linux-android` Rust targets. Gradle builds all four APK ABIs’ shared libraries from locked source and packages them in the existing APK. CI runs Rust property tests, required host JNI/Kotlin parity tests and a same-input timing/CPU/JVM-allocation benchmark. The signed APK must contain all four correctly aligned ELF libraries, pass the host and Android unit tests, lint, and signature verification. The emulator Logcat search (including explicit proof it used Rust), startup/layout/Quit and prior stable comparison are available via a manual Build APK workflow dispatch, without publishing a release. Automatic PR and main APK publication does not run emulator tests; prefer physical-phone testing using the logger. Host allocation figures exclude native scratch; emulator PSS/idle CPU is not physical battery evidence. The APK size and compressed/uncompressed native payload are recorded rather than assumed to shrink.


## Private incident reports (experimental)

Open **Settings → Local issues**, the Home issue card, or **Logs → Storage → Open Local issues**.
The local-only page shows unread, AI-delivered/awaiting-review, and marked-for-deletion
reports with expandable structured evidence, delivery/review timestamps, and the
72-hour deletion eligibility countdown. Viewing a report in the UI does not issue
an AI receipt, acknowledge a review, or delete it. Counts update on archive changes.
To manually remove an individual report (unread, AI-read or pending deletion), tap
**Delete report** on its card and confirm **Delete permanently**. This deletes only
that local saved report, not Android Logcat, audits or other reports. The archive
retains a bounded retired-ID marker so the same retained event does not just
reappear. Cancel leaves the report alone; if deletion cannot be confirmed, the
app refreshes the list and reports the problem. No remote MCP delete action is
added. The automatic 72-hour policy remains unchanged.
Enable **Save private incident reports** and **Automatic local checks** locally,
or use the existing controls under Logs → Storage.
Existing manual/authenticated Logcat reads save only bounded structured crash/ANR
markers, verified attribution where possible, allowed exception class and up to
three app-frame method/line identifiers, never raw messages, traces, tokens or
private paths. Missing root cause or package attribution stays unknown.
An optional *Local automatic checks* switch uses at most one bounded
15-minute crash/ANR scan while the existing foreground service and verified
idle shell are available, even offline. Android severe thermal callbacks save
device-level evidence without guessing an app cause. The logger does not
establish a connection, add a wake lock, run after Quit, or continuously stream.
New stored incidents update the in-app Local Issues dashboard and unread badge only.
Like PBar and NetSpeed, Logger does not declare or request notification permission.
Android still requires a foreground-service notification object internally; Android 13+
keeps it out of the notification drawer when permission is unavailable, although the
system's active-apps task manager can still show it. Older Android releases may display
the required silent service notification.
Android may defer or overwrite events; the last successful scan is visible,
not a promise of complete coverage. No automatic AI invocation or upload.

The no-backup private atomic journal has 64 report/256 KiB bounds. A full
archive rejects new reports and reports drop attempts, never evicts unread
reports or shortens reviewed grace. No automatic upload or system Logcat
deletion. Authorized MCP tools, all requiring the exact selected device ID:
- `list_incident_reports`: metadata, bounded paging and capture status.
- `read_incident_report`: full immutable structured evidence, delivered receipt.
- `ack_incident_review`: mark only a successfully read report using its receipt;
  idempotent and deletion eligible after 72h. Pending reports remain readable.
- `capture_health_incident`: explicit selected-app bounded CPU/PSS/RAM, battery
  attribution and thermal snapshots; sequential evidence, not causation, null
  for unavailable, never guesses shared-UID energy.

Same-boot cleanup requires both elapsed time and wall time. After a confirmed
later boot wall time is used; rollback delays cleanup. Existing daily pruning
and later reads perform eligible cleanup; Android can defer it while unavailable.
The app-private journal has confirmed local deletion, independent of device
Logcat controls. Report content and review receipts are omitted from MCP audit
payloads. No automated review acknowledgement by the app itself.

The stable-relay source catalog includes these tools; live Worker deployment
requires separate authorized deployment and verification. Older remote catalog
caches need refresh. Physical battery/retention coverage is not measured.

### Local health anomaly detection

While automatic local checks are enabled and the existing service is running,
Logger takes sparse local health samples at most every 15 minutes. Unplugged,
continuously screen-off observations can flag battery drain or CPU activity;
repeated low-memory readings can flag pressure. A suspicious battery/CPU window
may request two bounded Android aggregate wakelock counter snapshots, with
counter-reset and screen-off coverage checks. No app cause is guessed. Missing
privilege, unavailable counters, charging, screen changes and long gaps suppress
unsupported conclusions. Six-hour per-category cooldowns limit repeat reports.
No new wake lock, remote polling, automatic upload or AI invocation is added.

### Privileged pressure diagnostics (experimental)

The existing `get_memory_pressure` tool checks memory, CPU and I/O PSI through shell procfs access first. If any required resource is missing, an explicit request may collect a five-second `linux.sys_stats` Perfetto trace (500 ms cadence), using Android's supported system probes and the existing verified local trace processor. Temporary files are removed after the request; no root, SELinux changes, background trace or raw trace upload is used. `pressure` contains resource-specific counters, `direct_psi_status` preserves procfs errors, and `perfetto_psi_status` reports capture/analysis availability. Perfetto window percentages are measured from cumulative nanosecond counter deltas, not invented rolling averages. The original `psi` field remains the memory resource. Correlation includes bounded LMKD log evidence; device-wide PSI is not proof of app-specific causality. Production firmware support must be verified on-device.


The diagnostic parser also batches bounded multi-marker incident correlation, numeric aggregate battery/partial-wakelock counters, and allowlisted Perfetto PSI window reduction. Rust uses ephemeral equality/ordinal keys for incident indexing, and receives only numeric aggregate records or validated PSI samples; Kotlin retains authorization, archive storage, process attribution, redaction, Android shell commands, all report schemas and the managed fallback. No new background tasks or permission changes. Host tests use synthetic fixtures only: JNI included, 2,000 rows with 32 incident markers used 1.14 vs 1.35 MB JVM allocation (similar CPU time); 1,800 synthetic battery counter groups used 2.04 vs 2.74 MB allocation and 0.92 vs 1.14 ms CPU; strict 512-UID wake counters 0.05 vs 0.45 ms and 0.09 vs 0.45 MB; 100 PSI rows 0.15 vs 0.20 ms CPU. These illustrative JVM figures exclude native scratch and do not establish real-phone battery savings. Sparse incident batches stay managed because indexing can cost more than a simple scan. Signed emulator fixtures verify actual native archive context and battery entry points; the optional Perfetto producer depends on the device's supported trace sources.

### Automated APK deployment

See [experimental deployments](docs/experimental-deployments.md) for the local per-app Stable / Experimental / Disabled channel selector, verification requirements, installation history and MCP deployment commands. Stable channel requires a newer release and a verified main-branch APK build; it never downgrades a newer experimental version.

Deployment settings now show searchable installed apps, per-app approval switches, four release channels and independent automatic-check and MCP-triggered modes. See [deployment documentation](docs/experimental-deployments.md) for compatible sources and unattended operation requirements.

APK installations now uses one explicit global consent switch and a direct release APK URL rather than per-app setup. See [installation workflow](docs/experimental-deployments.md).
