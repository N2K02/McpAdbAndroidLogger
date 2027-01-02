package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject

/** MCP Streamable HTTP: bounded read-only Android diagnostics plus a private incident review journal. No remote shell access. */
internal object LocalMcpProtocol {
    const val VERSION = "2025-11-25"
    // Readable through the original get_device_status tool even when an MCP client
    // still has an old tools/list cache. Never starts a shell diagnostic.
    const val CATALOG_REVISION = "2027-01-02-ui-session-5"
    private val names = listOf("get_device_status", "list_installed_apps", "get_live_logs",
        "search_logs", "get_crashes", "get_anrs", "get_cpu_usage",
        "get_frame_timing", "get_performance_snapshot", "get_decoder_surface_profile",
        "get_adb_transport_profile", "get_battery_diagnostics", "get_memory_pressure", "get_wakelock_usage",
        "get_screen_off_baseline", "get_screen_off_report",
        "get_surfaceflinger_layers", "get_surfaceflinger_activity",
        "get_surfaceflinger_perfetto", "list_logcat_profiles",
        "get_diagnostic_correlation", "get_app_runtime", "get_app_ops",
        "get_app_services", "get_app_audio_state", "get_app_jobs", "get_thermal_state",
        "get_crash_triage", "get_device_capabilities", "list_incident_reports", "read_incident_report",
        "ack_incident_review", "capture_health_incident", "get_deployment_status", "queue_experimental_update",
        "queue_ui_session", "get_ui_session_status", "end_ui_session", "observe_ui", "perform_ui_action", "launch_ui_app", "capture_ui_image", "run_ui_test")

    internal val uiSessionTools = setOf("queue_ui_session", "get_ui_session_status", "end_ui_session", "observe_ui", "perform_ui_action", "launch_ui_app", "capture_ui_image", "run_ui_test")

    internal val deploymentTools = setOf("get_deployment_status", "queue_experimental_update")

    internal val incidentTools = setOf("list_incident_reports","read_incident_report","ack_incident_review","capture_health_incident")

    internal fun builtInToolNames(): List<String> = names.toList()

    fun invalidJson() = error(JSONObject.NULL, -32700, "Parse error")
    private fun error(id: Any, code: Int, text: String) =
        JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("error", JSONObject().put("code", code).put("message", text))

    /** Optional local-only capability; null means the feature is disabled. */
    fun execute(req: JSONObject, auditReader: (() -> List<McpAuditEntry>)? = null,
                logsReader: (() -> List<LogEvent>)? = null,
                appsReader: (() -> List<String>)? = null,
                performanceReader: ((String, JSONObject) -> JSONObject)? = null,
                captureReader: ((DiagnosticLogcat.Options) -> List<LogEvent>)? = null,
                deviceIdentity: JSONObject? = null,
                incidentReader: ((String,JSONObject)->JSONObject)? = null,
                deploymentReader: ((String,JSONObject)->JSONObject)? = null,
                uiSessionReader: ((String,JSONObject)->JSONObject)? = null): JSONObject? {
        val id = req.opt("id") ?: JSONObject.NULL
        val method = req.optString("method")
        if (req.optString("jsonrpc") != "2.0" || method.isEmpty())
            return error(id, -32600, "Invalid JSON-RPC request")
        if (!req.has("id")) return null
        return try {
            val result: Any = when (method) {
                "initialize" -> JSONObject().put("protocolVersion", VERSION)
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject().put("name", "MCP ADB Android Logger")
                        .put("version", CATALOG_REVISION))
                "ping" -> JSONObject()
                "tools/list" -> JSONObject().put("tools", toolList())
                "tools/call" -> {
                    val params = req.optJSONObject("params") ?: JSONObject()
                    val name = params.optString("name")
                    MonitorState.beginMcpTool(name)
                    val body = try {
                        val args = params.optJSONObject("arguments") ?: JSONObject()
                        if (args.has("device_id")) require(deviceIdentity != null &&
                            args.optString("device_id") == deviceIdentity.optString("device_id"))
                        if(name in incidentTools) {
                            require(deviceIdentity!=null && args.opt("device_id") is String &&
                                args.optString("device_id")==deviceIdentity.optString("device_id"))
                            val allowed=when(name){
                                "list_incident_reports"->setOf("device_id","limit","after")
                                "read_incident_report"->setOf("device_id","report_id")
                                "ack_incident_review"->setOf("device_id","report_id","review_receipt")
                                else->setOf("device_id","package_name")
                            }
                            require(args.keys().asSequence().all{it in allowed})
                            for(key in allowed-"limit") if(args.has(key))require(args.opt(key) is String)
                            if(args.has("limit"))require(args.opt("limit") is Number&&args.optInt("limit") in 1..25)
                            if(name in setOf("read_incident_report","ack_incident_review"))require(args.optString("report_id").matches(Regex("[a-f0-9]{64}")))
                            if(name=="ack_incident_review")require(args.optString("review_receipt").length in 32..100)
                            if(name=="capture_health_incident")require(PerformanceDiagnostics.validPackage(args.optString("package_name")))
                        }
                        if (name in deploymentTools) {
                            require(deviceIdentity != null && args.opt("device_id") is String &&
                                args.optString("device_id") == deviceIdentity.optString("device_id"))
                            val allowed = if (name == "queue_experimental_update") setOf("device_id", "package_name", "apk_url", "ui_test_steps") else setOf("device_id")
                            require(args.keys().asSequence().toSet().let { keys -> keys.all { it in allowed } && keys.contains("device_id") && (name != "queue_experimental_update" || keys.contains("apk_url")) })
                            if (args.has("apk_url")) require(args.opt("apk_url") is String && DeploymentPolicy.directRelease(args.optString("apk_url")) != null)
                            if (name == "queue_experimental_update" && args.has("package_name")) require(args.opt("package_name") is String && DeploymentPolicy.validPackage(args.optString("package_name")))
                            if (name == "queue_experimental_update" && args.has("ui_test_steps")) {
                                require(args.has("package_name") && UiTestPlan.parse(args.optJSONArray("ui_test_steps")) != null)
                            }
                        }
                        if (name in uiSessionTools) {
                            require(deviceIdentity != null && args.opt("device_id") is String &&
                                args.optString("device_id") == deviceIdentity.optString("device_id"))
                            val keys = when(name) {
                                "queue_ui_session" -> setOf("device_id","package_name","request_id")
                                "observe_ui", "launch_ui_app", "capture_ui_image" -> setOf("device_id","session_id","package_name")
                                "run_ui_test" -> setOf("device_id","session_id","package_name","steps")
                                "perform_ui_action" -> setOf("device_id","session_id","package_name","snapshot_id","node_id","action")
                                else -> setOf("device_id","session_id")
                            }
                            val required = if (name == "perform_ui_action" && args.optString("action") == "set_text") keys + "text" else keys
                            require(args.keys().asSequence().toSet() == required && required.filter { it != "steps" }.all { args.opt(it) is String })
                            if (name == "run_ui_test") require(UiTestPlan.parse(args.optJSONArray("steps")) != null)
                            if (name == "queue_ui_session") {
                                require(PerformanceDiagnostics.validPackage(args.optString("package_name")))
                                require(args.optString("request_id").matches(Regex("[A-Za-z0-9_-]{16,80}")))
                            } else {
                                require(UiAutomationPolicy.uuid(args.optString("session_id")))
                                if (name in setOf("observe_ui","perform_ui_action","launch_ui_app","capture_ui_image","run_ui_test"))
                                    require(PerformanceDiagnostics.validPackage(args.optString("package_name")))
                                if (name == "perform_ui_action") {
                                    require(UiAutomationPolicy.uuid(args.optString("snapshot_id")))
                                    require(UiAutomationPolicy.node(args.optString("node_id")))
                                    require(args.optString("action") in UiAutomationPolicy.actions)
                                    if (args.optString("action") == "set_text") require(UiAutomationPolicy.testText(args.optString("text")))
                                }
                            }
                        }
                        val output = if (name in uiSessionTools) {
                            uiSessionReader?.invoke(name,args) ?: throw IllegalStateException("UI session unavailable")
                        } else if (name in deploymentTools) {
                            deploymentReader?.invoke(name,args) ?: throw IllegalStateException("Deployment unavailable")
                        } else if(name in incidentTools) {
                            incidentReader?.invoke(name,args)?:throw IllegalStateException("Incident archive unavailable")
                        } else readTool(name, args,
                            auditReader, logsReader, appsReader, performanceReader, captureReader)
                        if (name == "capture_ui_image" && output is JSONObject) {
                            val image = output.remove("_window_image") as? String
                            uiImageResult(withDevice(output,deviceIdentity),image)
                        } else toolResult(withDevice(output, deviceIdentity), false)
                    } catch (e: IllegalArgumentException) {
                        throw e
                    } catch (e: Exception) {
                        // Only stable error codes; never expose shell stderr or commands.
                        val reason = when {
                            e is IllegalStateException && e.message == "diagnostic_busy" ->
                                "diagnostic_busy"
                            e is java.util.concurrent.TimeoutException ||
                                e.javaClass.simpleName == "TimeoutCancellationException" ->
                                "diagnostic_timeout"
                            else -> "diagnostic_failed"
                        }
                        toolResult(withDevice(JSONObject().put("status", "unavailable")
                            .put("reason", reason).put("retryable", name !in setOf("perform_ui_action","launch_ui_app","run_ui_test"))
                            .apply { if (name in uiSessionTools) put("next","observe_ui") }, deviceIdentity), true)
                    } finally {
                        MonitorState.endMcpTool(name)
                    }
                    body
                }
                else -> return error(id, -32601, "Method not found")
            }
            JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
        } catch (_: IllegalArgumentException) {
            error(id, -32602, "Invalid tool arguments")
        } catch (_: Exception) {
            error(id, -32603, "Internal error")
        }
    }

    internal fun withDevice(body: Any, identity: JSONObject?): Any {
        if (identity == null) return body
        val result = if (body is JSONObject) body else JSONObject().put("data", body)
        for (key in identity.keys()) result.put(key, identity.get(key))
        return result
    }

    internal fun toolResult(body: Any, failed: Boolean): JSONObject =
        JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text")
            .put("text", readable(body)))).put("isError", failed)

    internal fun uiImageResult(body: Any, image: String?): JSONObject = toolResult(body,false).apply {
        if (image != null && image.length in 1..400_000)
            getJSONArray("content").put(JSONObject().put("type","image").put("mimeType","image/jpeg").put("data",image))
    }

    /** Indented, because people read tool answers in their AI app. */
    private fun readable(body: Any): String = when (body) {
        is JSONObject -> body.toString(2)
        is JSONArray -> body.toString(2)
        else -> body.toString()
    }

    private fun toolList(): JSONArray {
        val toolNames = names
        val descriptions = listOf(
            "Read cached ADB shell status and whether a Logcat request is currently running",
            "Fetch the installed third-party app list from Android on demand",
            "Fetch one bounded Android Logcat snapshot on demand; return redacted events using a cursor and optional verified package_name",
            "Search a freshly fetched bounded Android Logcat snapshot; optionally filter by verified package_name",
            "Fetch recent Android crashes on demand; optionally filter by verified package_name",
            "Fetch recent Android ANRs on demand; optionally filter by verified package_name",
            "Read one bounded top CPU process snapshot; optional exact package_name filter",
            "Read recent UI frame timing and GPU completion latency (not GPU utilization) for one app",
            "Read CPU plus optional app UI frame timing in a bounded on-demand request",
            "Read decoder/surface lifecycle hints plus separate main-app and Chromium renderer CPU snapshots",
            "Read selected ADB or Shizuku shell verification and latency",
            "Read battery temperature, charge state and estimated per-UID energy since charge on demand",
            "Read RAM, swap and device-wide memory/CPU/I/O PSI; uses bounded on-demand Perfetto fallback if direct procfs access is restricted",
            "Read currently held partial wakelocks plus per-UID partial hold times since charge",
            "Store an in-memory battery/wakelock baseline for a later screen-off comparison; no polling",
            "Read delta wake-lock durations and actual reported screen-off duration since the baseline",
            "List app-associated SurfaceFlinger layers (not per-app CPU or GPU); private layer titles omitted",
            "Sample 3-10 seconds of SurfaceFlinger TimeStats frames and compositor CPU, rank likely app render contributors; momentarily resets TimeStats",
            "Collect a 3-10 second Perfetto FrameTimeline and scheduling trace where an on-device processor is available; returns sanitized per-app counts and shared compositor CPU only",
            "List built-in and locally saved diagnostic Logcat profiles",
            "Capture bounded sequential Logcat, CPU, memory/PSI, LMKD evidence and battery diagnostics; no causal attribution",
            "Inspect exact app processes, total PSS and Android runtime permission grants on demand",
            "Read safe AppOps modes for a validated app without revealing operation history",
            "Inspect exact-app running service and foreground-service hints on demand",
            "Summarize app audio-focus, recording and playback hints without raw audio data",
            "Inspect exact-app JobScheduler activity and restriction hints on demand",
            "Read thermal status and available CPU, GPU, skin and battery temperature summaries",
            "Group recent Logcat crash and ANR signatures without raw traces or false UID attribution",
            "Discover supported Android diagnostic services and explain privilege limitations",
            "List bounded local private incident report metadata; explicit selected phone, no new capture",
            "Read one complete structured incident report; receipt is only valid after a complete response",
            "Acknowledge reviewed report using its read receipt; deletion eligible after 72 hours, never clears Android logs",
            "Save an explicit bounded selected-app health report with CPU/RAM, device-wide PSI, battery and thermal evidence",
            "Read global APK installation consent, queued requests and installation history",
            "Queue a verified unattended APK update using an exact public GitHub release APK URL. The device identifies the installed package, checks the successful build, digest, signing certificate and newer version. Requires global local installation consent. Optional package_name asserts the expected APK identity. Optional ui_test_steps run after verified installation and launch in the same exclusive lane."
,
            "Reserve one app-scoped UI test session on this phone in FIFO order. This reservation does not grant screen capture or input permission.",
            "Read your own UI session state and queue position. Active session polling renews its bounded idle lease.",
            "End your active UI session or cancel your queued session; the next queued session becomes eligible.",
            "Read visible accessibility components in an active authorized same-signer app; returns a fresh snapshot and supported actions, not screenshots or editable text.",
            "Perform one semantic action on an exact component of a fresh single-use snapshot and return acceptance plus the next observation. Never blindly retry mutations.",
            "Launch only the installed authorized session target. Returns launch acceptance and next observation guidance; do not repeat blindly.",
            "Capture only the authorized foreground app window on Android 14 or newer. Requires a safe component hierarchy and returns a bounded MCP image plus metadata.",
            "Run a bounded sequential UI test (1-8 steps) in the active exclusive session. Exact selectors, assertions and semantic actions; stop on first failure. Action tests require a final assertion."
        )
        return JSONArray().apply {
            toolNames.forEachIndexed { index, name ->
                val fields = JSONObject()
                if (name in setOf("list_installed_apps", "get_live_logs", "search_logs",
                        "get_crashes", "get_anrs", "get_cpu_usage", "get_wakelock_usage",
                        "get_screen_off_report", "get_surfaceflinger_layers",
                        "get_surfaceflinger_activity", "get_surfaceflinger_perfetto")) {
                    fields.put("limit", JSONObject().put("type", "integer")
                        .put("description", if (name in setOf("get_cpu_usage", "get_wakelock_usage",
                                    "get_screen_off_report", "get_surfaceflinger_layers",
                                    "get_surfaceflinger_activity", "get_surfaceflinger_perfetto")) "1-50" else "1-500"))
                }
                if (name in setOf("get_surfaceflinger_activity", "get_surfaceflinger_perfetto")) {
                    fields.put("duration_seconds", JSONObject().put("type", "integer")
                        .put("description", "Explicit capture duration 3-10 seconds, default 5."))
                }
                if (name in setOf("get_live_logs", "search_logs", "get_crashes", "get_anrs")) {
                    fields.put("profile", JSONObject().put("type", "string"))
                    fields.put("tags", JSONObject().put("type", "array")
                        .put("items", JSONObject().put("type", "string"))
                        .put("description", "Exact tag names or TAG:PRIORITY filters; bare tags default to V."))
                    fields.put("buffers", JSONObject().put("type", "array")
                        .put("items", JSONObject().put("type", "string")))
                    fields.put("format", JSONObject().put("type", "string")
                        .put("description", "Legacy accepted parameter. Captures always use " +
                            "uid+epoch for parser compatibility; JSON response format is fixed."))
                    fields.put("mode", JSONObject().put("type", "string")
                        .put("description", "snapshot only; no remote continuous capture"))
                    fields.put("since", JSONObject().put("type", "integer")
                        .put("description", "Epoch milliseconds"))
                    fields.put("pid", JSONObject().put("type", "integer"))
                }
                if (name == "get_live_logs") {
                    fields.put("after_cursor", JSONObject().put("type", "integer"))
                    fields.put("level", JSONObject().put("type", "string"))
                    fields.put("query", JSONObject().put("type", "string"))
                }
                if (name in setOf("get_app_runtime", "get_app_ops", "get_app_services",
                        "get_app_audio_state", "get_app_jobs")) {
                    fields.put("package_name", JSONObject().put("type", "string")
                        .put("description", "Required exact installed Android package name"))
                }
                if (name == "get_diagnostic_correlation") {
                    fields.put("package_name", JSONObject().put("type", "string"))
                    fields.put("profile", JSONObject().put("type", "string"))
                    fields.put("limit", JSONObject().put("type", "integer"))
                }
                if (name == "get_crash_triage") {
                    fields.put("package_name", JSONObject().put("type", "string")
                        .put("description", "Optional exact package from verified UID map"))
                    fields.put("limit", JSONObject().put("type", "integer")
                        .put("description", "1-50 grouped signatures"))
                }
                if (name == "search_logs") fields.put("query", JSONObject().put("type", "string"))
                if (name in setOf("get_live_logs", "search_logs", "get_crashes", "get_anrs")) {
                    fields.put("package_name", JSONObject().put("type", "string")
                        .put("description", "Optional exact Android package name from list_installed_apps, " +
                            "e.g. com.example.app. Matches the verified UID, not mentions in log text. " +
                            "Unknown or unavailable packages return no logs; omit for all packages."))
                }
                if (name in setOf("get_cpu_usage", "get_frame_timing", "get_performance_snapshot", "get_decoder_surface_profile")) {
                    fields.put("package_name", JSONObject().put("type", "string")
                        .put("description", "Exact Android package, e.g. com.vrec.app. Required for frame timing."))
                    if (name in setOf("get_frame_timing", "get_performance_snapshot")) {
                        fields.put("frame_budget_ms", JSONObject().put("type", "number")
                            .put("description", "Frame budget 5-50 ms; 16.67 is 60 Hz and 8.33 is 120 Hz."))
                    }
                }
                if(name in incidentTools) {
                    fields.put("device_id",JSONObject().put("type","string").put("description","Exact selected device_id from device status"))
                    when(name) {
                        "list_incident_reports" -> {
                            fields.put("limit",JSONObject().put("type","integer").put("description","1-25 metadata records"))
                            fields.put("after",JSONObject().put("type","string").put("description","Exact next_cursor from prior page"))
                        }
                        "read_incident_report","ack_incident_review" -> fields.put("report_id",JSONObject().put("type","string").put("description","Exact ID from list_incident_reports"))
                        "capture_health_incident" -> fields.put("package_name",JSONObject().put("type","string").put("description","Exact installed app package"))
                    }
                    if(name=="ack_incident_review")fields.put("review_receipt",JSONObject().put("type","string").put("description","Receipt from a successfully read complete report"))
                }
                if (name in deploymentTools) {
                    fields.put("device_id", JSONObject().put("type", "string").put("description", "Exact selected device_id from device status"))
                    if (name == "queue_experimental_update") {
                        fields.put("package_name", JSONObject().put("type", "string").put("description", "Optional expected installed package name; APK identity is verified"))
                        fields.put("apk_url", JSONObject().put("type","string").put("description","Exact public GitHub release APK URL; any supported release channel"))
                        fields.put("ui_test_steps", JSONObject("{\"type\":\"array\",\"description\":\"Optional bounded UI test plan to run after verified installation and launch. Requires exact package_name and local UI testing authorization. Only results, not selectors, enter deployment history.\",\"minItems\":1,\"maxItems\":8,\"items\":{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{\"operation\":{\"type\":\"string\"},\"selector_type\":{\"type\":\"string\"},\"selector_value\":{\"type\":\"string\"}},\"required\":[\"operation\",\"selector_type\",\"selector_value\"]}}"))
                    }
                }
                if (name in uiSessionTools) {
                    fields.put("device_id", JSONObject().put("type", "string").put("description", "Exact selected device_id from device status"))
                    if (name == "queue_ui_session") {
                        fields.put("package_name", JSONObject().put("type", "string").put("description", "Exact target Android package"))
                        fields.put("request_id", JSONObject().put("type", "string").put("description", "Unique job ID, reused for retries only; 16-80 URL-safe characters"))
                    } else if (name in setOf("observe_ui","perform_ui_action","launch_ui_app","capture_ui_image","run_ui_test")) {
                        fields.put("session_id", JSONObject().put("type", "string").put("description", "Exact active UI session ID"))
                        fields.put("package_name", JSONObject().put("type", "string").put("description", "Exact session target package"))
                        if (name == "perform_ui_action") fields.put("snapshot_id", JSONObject().put("type", "string").put("description", "Exact single-use snapshot ID from the latest observation"))
                        if (name == "perform_ui_action") fields.put("node_id", JSONObject().put("type", "string").put("description", "Exact node ID from the observation"))
                        if (name == "run_ui_test") fields.put("steps", JSONObject("{\"type\":\"array\",\"description\":\"Each step has operation, selector_type (resource_id, text, description), selector_value. Operations: click, long_click, scroll_forward, scroll_backward, assert_visible, assert_checked, assert_unchecked, assert_enabled, assert_disabled, wait_visible.\",\"minItems\":1,\"maxItems\":8,\"items\":{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{\"operation\":{\"type\":\"string\"},\"selector_type\":{\"type\":\"string\"},\"selector_value\":{\"type\":\"string\"}},\"required\":[\"operation\",\"selector_type\",\"selector_value\"]}}"))
                        if (name == "perform_ui_action") {
                            fields.put("action", JSONObject().put("type", "string").put("description", "One of click, long_click, scroll_forward, scroll_backward, set_text"))
                            fields.put("text", JSONObject().put("type","string").put("description", "Synthetic test text for set_text only (1-120 characters); blank editable non-sensitive fields only."))
                        }
                    } else fields.put("session_id", JSONObject().put("type", "string").put("description", "Exact session ID returned by queue_ui_session"))
                }
                val schema = JSONObject().put("type", "object").put("properties", fields)
                    .put("additionalProperties", false)
                if(name in incidentTools){
                    val required=JSONArray().put("device_id")
                    if(name=="read_incident_report"||name=="ack_incident_review")required.put("report_id")
                    if(name=="ack_incident_review")required.put("review_receipt")
                    if(name=="capture_health_incident")required.put("package_name")
                    schema.put("required",required)
                }
                if (name in deploymentTools) schema.put("required", JSONArray().put("device_id").apply { if (name == "queue_experimental_update") put("apk_url") })
                if (name in uiSessionTools) schema.put("required", JSONArray().put("device_id").apply {
                    if (name == "queue_ui_session") { put("package_name"); put("request_id") } else {
                        put("session_id")
                        if (name in setOf("observe_ui","perform_ui_action","launch_ui_app","capture_ui_image","run_ui_test")) put("package_name")
                        if (name == "perform_ui_action") { put("snapshot_id"); put("node_id"); put("action") }
                        if (name == "run_ui_test") put("steps")
                    }
                })
                if (name == "search_logs") schema.put("required", JSONArray().put("query"))
                if (name in setOf("get_frame_timing", "get_decoder_surface_profile", "get_app_runtime", "get_app_ops",
                        "get_app_services", "get_app_audio_state", "get_app_jobs"))
                    schema.put("required", JSONArray().put("package_name"))
                put(JSONObject().put("name", name).put("description", descriptions[index])
                    .put("inputSchema", schema)
                    .put("securitySchemes", JSONArray().put(
                        JSONObject().put("type", "oauth2")
                            .put("scopes", JSONArray().put("logcat:read")))))
            }
        }
    }

    private fun readTool(name: String, args: JSONObject,
                         auditReader: (() -> List<McpAuditEntry>)?,
                         logsReader: (() -> List<LogEvent>)?,
                         appsReader: (() -> List<String>)?,
                         performanceReader: ((String, JSONObject) -> JSONObject)?,
                         captureReader: ((DiagnosticLogcat.Options) -> List<LogEvent>)?): Any {
        val limit = args.optInt("limit", 100).coerceIn(1, 500)
        return when (name) {
            "get_device_status" -> JSONObject().put("adb", MonitorState.adb.value)
                .put("monitoring", MonitorState.active.value)
                .put("manual_logcat_reading", MonitorState.active.value)
                .put("mcp_tools_active", JSONArray(MonitorState.mcpToolsInFlight.value.sorted()))
                .put("local_mcp", MonitorState.localMcp.value)
                .put("package", MonitorState.selectedPackage.value)
                .put("buffered_logs", MonitorState.logs.value.size)
                .put("manual_buffered_logs", MonitorState.logs.value.size)
                .put("mcp_catalog_revision", CATALOG_REVISION)
                .put("pressure_diagnostics_revision","perfetto-psi-1")
                .put("mcp_tool_count", names.size)
                .put("mcp_tool_names", JSONArray(names))
                .put("logcat_snapshot_max_lines", 2000)
                .put("logcat_retention", "current Android circular buffer; day-scoped locally")
                .put("package_log_filter", "exact UID; system-UID crash/ANR lines may be omitted")
                .put("diagnostic_coverage_notes", JSONArray().apply {
                    put("ADB shell authorization does not guarantee all dumpsys and procfs access")
                    put("A missing app-specific record is unknown, not evidence of inactivity")
                    put("SurfaceFlinger TimeStats sampling temporarily resets global TimeStats")
                    put("Perfetto trace capture can succeed without usable frame/scheduler events")
                })
                .put("on_demand_health_available", names.containsAll(listOf(
                    "get_cpu_usage", "get_battery_diagnostics", "get_memory_pressure",
                    "get_wakelock_usage", "get_screen_off_baseline", "get_screen_off_report")))
                .put("on_demand_health_ready", MonitorState.adb.value.startsWith(
                    "UID 2000 verified"))
            "list_logcat_profiles" -> DiagnosticLogcat.catalog()
            "list_installed_apps" -> JSONArray((appsReader?.invoke() ?: MonitorState.packages.value).take(limit))
            "get_cpu_usage", "get_frame_timing", "get_performance_snapshot", "get_decoder_surface_profile",
            "get_adb_transport_profile", "get_battery_diagnostics", "get_memory_pressure", "get_wakelock_usage",
            "get_screen_off_baseline", "get_screen_off_report",
            "get_surfaceflinger_layers", "get_surfaceflinger_activity",
            "get_surfaceflinger_perfetto" -> {
                val performance = name in setOf("get_cpu_usage", "get_frame_timing",
                    "get_performance_snapshot", "get_decoder_surface_profile")
                val pkg = if (performance) args.optString("package_name", "") else ""
                if (performance) {
                    require((pkg.isBlank() && name !in setOf("get_frame_timing", "get_decoder_surface_profile")) ||
                        PerformanceDiagnostics.validPackage(pkg))
                }
                val budget = args.optDouble("frame_budget_ms", 16.67)
                if (name in setOf("get_frame_timing", "get_performance_snapshot"))
                    require(budget.isFinite() && budget in 5.0..50.0)
                val duration = args.optInt("duration_seconds", 5)
                if (name in setOf("get_surfaceflinger_activity", "get_surfaceflinger_perfetto"))
                    require(duration in 3..10)
                val limitCpu = args.optInt("limit", 20).coerceIn(1, 50)
                val safeArgs = JSONObject().put("package_name", pkg)
                    .put("limit", limitCpu).put("frame_budget_ms", budget)
                    .put("duration_seconds", duration)
                performanceReader?.invoke(name, safeArgs)
                    ?: throw IllegalStateException("Performance diagnostics unavailable")
            }
            "get_app_services", "get_app_audio_state", "get_app_jobs" -> {
                val pkg = AppRuntimeDiagnostics.validate(args.optString("package_name", ""))
                performanceReader?.invoke(name, JSONObject().put("package_name", pkg))
                    ?: throw IllegalStateException("App system diagnostics unavailable")
            }
            "get_thermal_state" -> performanceReader?.invoke(name, JSONObject())
                ?: throw IllegalStateException("Thermal diagnostics unavailable")
            "get_device_capabilities" -> performanceReader?.invoke(name, JSONObject())
                ?: throw IllegalStateException("Capability diagnostics unavailable")
            "get_crash_triage" -> {
                val pkg = args.optString("package_name", "")
                require(pkg.isBlank() || PerformanceDiagnostics.validPackage(pkg))
                val options = DiagnosticLogcat.parseFor(name, JSONObject())
                val events = captureReader?.invoke(options) ?: logsReader?.invoke()
                    ?: throw IllegalStateException("Crash capture unavailable")
                CrashTriageDiagnostics.summarize(events, pkg, MonitorState.diagnosticPackageUids.value.ifEmpty { MonitorState.packageUids.value },
                    args.optInt("limit", 20).coerceIn(1, 50))
            }
            "get_app_ops" -> {
                val pkg = AppRuntimeDiagnostics.validate(args.optString("package_name", ""))
                performanceReader?.invoke("get_app_ops", JSONObject()
                    .put("package_name", pkg))
                    ?: throw IllegalStateException("AppOps diagnostics unavailable")
            }
            "get_app_runtime" -> {
                val pkg = AppRuntimeDiagnostics.validate(args.optString("package_name", ""))
                performanceReader?.invoke("get_app_runtime", JSONObject()
                    .put("package_name", pkg))
                    ?: throw IllegalStateException("App runtime diagnostics unavailable")
            }
            "get_diagnostic_correlation" -> {
                val pkg = args.optString("package_name", "")
                require(pkg.isEmpty() || PerformanceDiagnostics.validPackage(pkg))
                val options = DiagnosticLogcat.parseFor(name, JSONObject().apply {
                    if (args.has("profile")) put("profile", args.getString("profile"))
                    put("package_name", pkg)
                }, MonitorState.packageUids.value)
                val before = System.currentTimeMillis()
                val events = captureReader?.invoke(options) ?: logsReader?.invoke()
                    ?: throw IllegalStateException("Logcat capture unavailable")
                val verified = McpLogQuery.select(
                    DiagnosticLogcat.select(events, options),
                    "get_live_logs", pkg, MonitorState.packageUids.value,
                    limit = args.optInt("limit", 50).coerceIn(1, 100))
                val reader = performanceReader ?:
                    throw IllegalStateException("Performance diagnostics unavailable")
                val cpu = reader.invoke("get_cpu_usage",
                    JSONObject().put("package_name", pkg).put("limit", 20))
                    ?: throw IllegalStateException("CPU diagnostics unavailable")
                val memory = reader.invoke("get_memory_pressure", JSONObject())
                val battery = reader.invoke("get_battery_diagnostics", JSONObject())
                val after = System.currentTimeMillis()
                JSONObject().put("window_start_ms", before)
                    .put("window_end_ms", after)
                    .put("source", "sequential bounded snapshots, not simultaneous sampling")
                    .put("causality", "Temporal overlap does not establish causality")
                    .put("package_name", pkg)
                    .put("logcat", JSONArray().apply {
                        verified.forEach { event ->
                            put(JSONObject().put("time", event.epochMillis)
                                .put("uid", event.uid.take(32))
                                .put("pid", event.pid.take(32))
                                .put("level", event.level.take(1))
                                .put("tag", SensitiveLogRedactor.redact(event.tag).take(120))
                                .put("message", SensitiveLogRedactor.redact(event.message).take(2000)))
                        }
                    })
                    .put("cpu", cpu).put("memory", memory).put("battery", battery)
                    .put("lmkd_evidence",PressureDiagnostics.lmkEvidence(events))
            }
            "get_live_logs", "search_logs", "get_crashes", "get_anrs" -> {
                val after = args.optLong("after_cursor", 0).coerceAtLeast(0)
                val query = args.optString("query").take(200)
                val level = args.optString("level").take(1)
                if (name == "search_logs" && query.isBlank()) throw IllegalArgumentException()
                val options = DiagnosticLogcat.parseFor(name, args,
                    MonitorState.packageUids.value)
                val events = DiagnosticLogcat.select(
                    (captureReader?.invoke(options) ?: logsReader?.invoke()
                        ?: LogMonitorService.snapshot(0, 2000)), options)
                val logs = McpLogQuery.select(
                    // Scan the fresh bounded Android buffer before applying UID filters.
                    // A cursor is assigned only for previously unseen entries.
                    // Older rows can arrive after newer ones: keep time order, so the limit
                    // always keeps the latest.
                    events = events.filter { it.id > after }.sortedBy { it.epochMillis },
                    tool = name,
                    packageName = args.optString("package_name", ""),
                    packageUids = MonitorState.packageUids.value,
                    query = query,
                    level = level,
                    limit = limit,
                )
                // Remote arguments scope only this MCP response. The on-device
                // Logs filters, selected app, and manual review remain unchanged.
                JSONArray().apply {
                    logs.forEach { e ->
                        put(JSONObject().put("cursor", e.id).put("time", e.epochMillis)
                            .put("uid", e.uid.take(32)).put("pid", e.pid.take(32))
                            .put("level", e.level.take(1))
                            .put("tag", SensitiveLogRedactor.redact(e.tag).take(120))
                            .put("message", SensitiveLogRedactor.redact(e.message).take(2000)))
                    }
                }
            }
            else -> throw IllegalArgumentException()
        }
    }
}
