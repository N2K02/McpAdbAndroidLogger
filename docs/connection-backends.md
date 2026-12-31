# Connection methods

One APK uses explicitly selected native ADB or Shizuku; ADB is suggested on first setup. The ADB setup and Settings cards are supplied by the same adb-core 0.1.0-exp-9caa17b8470c library as LocalADB. Automatic pairing uses only the system pairing dialog and requires explicitly enabled Accessibility. ADB TCP/5555 may be accessible on the local network; use the shared disable control when not needed. The Shizuku user-service retains live permission and UID checks. No fallback to the other backend.

LocalADB is responsible for its own Shizuku server and resilience settings; the logger does not start another server. MCP URL, authentication and tool names remain unchanged. Test device pairing, TCP disable, boot recovery, permission denial, switching and Quit before merging.
