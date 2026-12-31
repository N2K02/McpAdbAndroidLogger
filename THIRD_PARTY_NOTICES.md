# Third-party notices

* **LogFox** by Maksim Zoteev (2022–2026), GPL-3.0-or-later — source: https://github.com/F0x1d/LogFox. The Logcat epoch/UID parsing approach, command formatting and crash heuristics are adapted in `LogFoxParser.kt` and the equivalent fast-path grammar in `native/log-parser/src/lib.rs`. The complete LogFox project is **not** bundled.
* **VRec** by N2K02 — source: https://github.com/N2K02/VREC. The app-private ADB identity and transport implementations are adapted from VRec's embedded ADB client.
* **Shizuku-Next** — https://github.com/rushiranpise/Shizuku-Next, Apache-2.0. Consulted for discovery and recovery design; no Shizuku server is bundled.
* **Gradle** — wrapper scripts and JAR copied from N2K02/MRadio's Gradle wrapper, distributed under the Apache License 2.0.
* **Rust core / compiler builtins** — Rust Project Contributors, MIT or Apache-2.0; https://github.com/rust-lang/rust. The native Logcat parser is built with Rust 1.101.0 in `no_std` mode; no third-party Cargo crates are included. Toolchain licenses: `native/log-parser/licenses/`.
* Android Jetpack, Bouncy Castle, Conscrypt, libadb-android, MCP Python SDK: third-party dependencies under their respective licenses.

This repository is published under GPL-3.0-or-later because it includes code adapted from LogFox. Preserve copyright and license notices in redistributed copies.
