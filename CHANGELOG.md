# Changelog

All notable changes to this project are documented here. Format is loosely based on [Keep a Changelog](https://keepachangelog.com/); this project follows [Semantic Versioning](https://semver.org/) from 1.0.0 onward.

## [Unreleased]

## [1.2.0] - 2026-12-12

### Added
- Location: `LocationForegroundService` (`foregroundServiceType="location"`) so continuous GPS route recording survives backgrounding and screen-off.
- Maps: offline-first tile serving via `OfflineTileInterceptor` serving downloaded MBTiles locally by default, with an explicit user toggle for online tiles.
- Content: `PackStatus.COMING_SOON` status for unimplemented knowledge/map packs so they display honestly as disabled instead of running simulated downloads.
- Chat: session switcher / new-session controls in `ChatContent` and inline dismissible AI error banners instead of replacing the entire screen.
- Knowledge: favorite toggle wired on article cards and detail views; Settings gear button in `TerminalStatusBar` wired to Settings navigation.

### Changed
- Chat: reasoning ("thinking") blocks are now collapsible and collapsed by default, including while streaming; tap the ▶ THINKING… header to watch live reasoning.
- Chat: auto-scroll now smoothly follows the last line while streaming (including an expanded thinking block) and only disengages on a real user drag.
- Chat: rewritten system prompt — emergency-first ordering, numbered steps, ~150-word cap, no invented dosages/identifications, and an explicit instruction to keep internal reasoning short (mitigates minute-long thinking spirals on reasoning models like Qwen); the direct (non-agent) engine path now shares the same rules.
- Models: RAM-aware `recommendedVariant` selection now picks the largest model that fits in ~80% of device RAM instead of always returning MiniCPM5-1B (#77).
- Native: dropped static `+i8mm` from `GGML_CPU_ARM_ARCH` (`armv8.2-a+dotprod+fp16`) to prevent `SIGILL` crashes on armv8.2 devices without i8mm.
- Maps: `OfflineTileManager` now uses a bounded `tileRegionIndex` for O(1) `getTile()` lookups (#77), configurable tile URL template with rate-limiting/backoff on 429/503, WAL mode, and lazy `Sequence<TileCoord>` iteration with analytic tile-count caps in `TileCalculator`.
- Settings & Onboarding: replaced hardcoded `VER: 4.0.2-OMEGA` with `BuildConfig.VERSION_NAME`, honest download status/progress for AI models and `COMING_SOON` packs, and moved storage/pack I/O off the main thread.

### Fixed
- Native & AI: synchronized all JNI entry points with `std::mutex` and Kotlin `Mutex` (with reentrant session locking) to eliminate native data races and `unload()`/`switchModel()` interleaving; replaced JNI `NewStringUTF` with UTF-8 byte-array decoding to prevent 4-byte emoji/UTF-8 aborts; handled invalid UTF-8 byte sequences with `U+FFFD` instead of stalling; wired `llama_set_abort_callback` for prefill/decode cancellation; removed `ReentrantReadWriteLock` across suspend calls in `AIEngineManager`; replaced hanging `callbackFlow` in `LlamaCppEngine.generateStream()` and verified loaded file path in `ensureLoaded()`; rethrew `CancellationException` in `ChatToolRegistry`; stopped `GgufMetadata` from rejecting valid GGUFs that omit optional `general.name`.
- Chat: surfaced agent iteration cap note (`cappedNote`) when hitting `MAX_ITERATIONS` (#74); fixed duplicate `LazyColumn` key (`id = 0`) crash on user/compacted messages; moved `ChatTurnReducer` state reads inside `_uiState.update`.
- Database & Location: rethrew `CancellationException` in `Result.runCatching`, `LocationRepository`, and `LocationTrackerService`; sanitized orphaned `location_snapshots.routeId` values in `MIGRATION_5_6` to prevent FK migration crashes; fixed `beginRoute()`/`endRoute()` FK ordering race, input validation, and haversine clamping; added 20s timeout and leak-safe listener cleanup on one-shot location requests (#77); checked runtime location permissions and Play Services availability with `LocationManager` fallback; escaped SQL `LIKE` wildcards in `NoteDao`/`NoteRepository`.
- Maps & Content: moved `OfflineTileManager.createRegion()` off the main thread (#76) and removed dead main-thread tile-list computation in `MapsViewModel.startDownload()` (#75); forwarded Activity lifecycle events to `MapView`, cancelled active track collectors cleanly, fixed location permission check (`any`), and surfaced map errors in UI; hardened `DownloadService` (`ServiceCompat.startForeground` + `onTimeout`), download preflight validation, `StatFs` space checks, byte-count & GGUF magic header verification, cooperative cancellation, and `sanitizePath()` root-dir rejection; switched `KnowledgePackLoader` to direct `R.raw.survival_content` so release resource shrinking cannot strip it.
- UI & Navigation: fixed `EmergencyScreen` `rememberSaveable` crash on rotation/process death; fixed `NotesViewModel` collector leaks, `NoteEditorScreen` save-before-back (`BackHandler`) and delete ID handling, `NotesScreen` back-stack `popUpTo`, and typed `NavHost` `noteId` argument; kept `KnowledgeScreen` search/category controls visible on empty results and moved bundled content loading to `Dispatchers.IO`; prevented cold-start onboarding flash and drove `isAiOnline` from actual AI readiness in `NomadApp`; fixed `OnboardingScreen` boot-sequence typing bug and `TerminalCard` accent bar height.

### Removed
- Chat: removed the Fast/Balanced/Deep thinking-power selector, All/First Aid/Navigation filter chips, and dead image-attachment UI (text-only LLM).
- UI & Power: removed permanent `FLAG_KEEP_SCREEN_ON` from `MainActivity`, fake `[ SIGNAL MONITOR ]` and `SYSTEM LOG` from `SettingsScreen`, hardcoded fake `recentActivity` from `DashboardScreen`, and `ZimMockSearch` from production search paths in `KiwixManager`.

## [1.1.1] - 2026-07-16

### Changed
- llama.cpp bumped b9371 → b10046 (~7 weeks of upstream kernel/quant improvements), and the ARM CPU baseline is now actually applied: `GGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16+i8mm` + KleidiAI matmul kernels (`GGML_CPU_KLEIDIAI=ON`). Previous builds compiled plain `armv8-a` — the documented baseline existed only in a comment. Noticeably faster prompt processing/decode on modern SoCs; device floor rises to armv8.2 (#73)
- perf: MBTiles tile inserts batched in explicit transactions (#70)
- de-hardcode the version number from docs (README, AGENTS.md, quickstart, configuration) — `app/build.gradle.kts` + git tags are the only version homes, ending the 1.0.0-in-docs drift after 1.1.0 shipped
- troubleshooting: blocked vendor logcat now points at the shared `adb-connect` skill (vivo dialer unlock) instead of an out-of-repo personal note

### Fixed
- security: HTTPS-only enforcement on content-pack downloads — scheme check in `ContentPackRepository.downloadPack` (#71) and `ContentPackManager.downloadFile()` (#72), plus SSL-to-plaintext redirects blocked on the OkHttp client (#69)
- location: fallback single-update path now requests a fresh fix instead of a stale cached one (#68)
- chat: `CancellationException` is rethrown instead of being swallowed by a catch-all (#67)

## [1.1.0] - 2026-07-09

### Added
- Models: two additional downloadable AI models at onboarding/settings — **Qwen3.5-0.8B** (Q4_K_M, ~508 MB) and **Gemma-4-E2B** (Q4_K_M, ~2.9 GB; a multimodal model run text-only). MiniCPM5-1B remains the default/recommended. Supersedes the prior single-model policy.
- Models: **Liquid LFM2.5-230M** (Q4_K_M, ~146 MB) — an ultra-compact hybrid (LIV conv + GQA) instruction-tuned text model from the official `LiquidAI/LFM2.5-230M-GGUF` repo; the lightest model in the catalogue.
- Chat: model-driven tool calling — the LLM decides when to read offline data via `search_knowledge_base` and `search_notes` tools (read-only, auto-run, no approval prompt), driven by a new `ChatAgent` loop over the existing `LlamaBridge` tool primitives.
- Chat: collapsible "thinking" UI — model reasoning (`<think>…</think>`, including MiniCPM5's implicit-close form) renders as a tappable "THOUGHT FOR A MOMENT" section instead of being discarded.
- Chat: interleaved tool-call cards showing the tool, arguments, status, and a collapsible result.
- Chat: stick-to-bottom streaming scroll that disengages when the user scrolls up and re-engages on send, with a jump-to-latest button.

### Changed
- Chat: retrieval is now tool-driven — the always-on RAG context injection in `ChatViewModel` is replaced by model-decided `search_knowledge_base` calls. When no model is loaded, chat still falls back to the rule-based engine.

### Removed
- `RAGEngine` (and its DI provider/tests): superseded by tool-driven retrieval; it had no remaining consumer.

### Fixed
- Database: remove `fallbackToDestructiveMigrationFrom(1, 2, 3, 4)` from the Room builder, which overlapped the supplied `MIGRATION_1_2`..`MIGRATION_4_5` start versions and made `Room.Builder.build()` throw `IllegalArgumentException` on every launch (including fresh installs), crashing the app before any UI rendered. The full 1→6 migration chain makes destructive fallback unnecessary.

## [1.0.0] - 2026-06-19

### Added
- On-device AI chat via vendored llama.cpp build (`libnomad_llm.so`) running OpenBMB MiniCPM5-1B (Q4_K_M GGUF, ~656 MB), with `LlamaCppEngine`, `RAGEngine`, and rule-based `FallbackEngine` behind a common `AIEngine` interface.
- Retrieval-augmented generation grounding LLM answers in a searchable offline knowledge base.
- `LlamaBridge` Kotlin facade over the llama.cpp JNI, plus `GgufMetadata` GGUF header validator.
- Offline maps (MapLibre Native) with MBTiles storage, GPS tracking, waypoints, route recording, and offline tile download.
- Knowledge browser for offline Wikipedia (Kiwix ZIM) and bundled survival content, with content pack management.
- Emergency tools (first aid, survival checklists, quick-reference procedures).
- Markdown notes with live preview, search, and offline storage.
- Pip-Boy retro-futuristic CRT terminal UI (phosphor green palette, scanlines, monospace) with first-run boot sequence.
- Room database (v6, 9 entities, 5 migrations); MVVM + Repository + Hilt architecture.
- CMake/llama.cpp native build (arm64-v8a only) with ProGuard keeps for the JNI bridge.
- CI publishing `main` builds to a rolling `latest-build` release; APK named `nomad-android-<version>.apk`.

### Fixed
- Maps: surface failed tile count on offline download completion (#45); guard final `setMetadata` in `downloadRegion` against a closed DB (#43); eliminate TOCTOU gap in `OfflineTileManager.getTile()` (#38).
- Chat: cancel DB collector before streaming to stop placeholder clobber (#41); make `generateStream` mutex unlock cancellation-safe (#33); queue concurrent requests via `lock` instead of `tryLock` (#25); show error feedback when a message exceeds the 10K char limit (#20).
- Notes: surface save/delete errors instead of silently dropping them (#42).
- Content: sanitize `packId` against path traversal in `ContentPackManager` (#34); apply `sanitizePath()` to simulated download destinations (#40).
- Database: write compacted/auto-compacted context to DB before updating the UI (#21, #31, #35, #39); make `autoCompactIfNeeded` atomic with `@Transaction` (#16).
- Native: cap `GgufMetadata` array count and guard `Long.toInt()` overflow against malformed GGUF (#26, #29); broaden `LlamaBridge` static-init catch to `Throwable` (#27).
- Services: add 2-hour WakeLock timeout safety net to `DownloadService` (#30); hold WakeLock until downloads complete (#24); cancel `LocationTrackerService` CoroutineScope on destroy (#36).
- Manifest: disable `allowBackup` to prevent DB/file inconsistency (#46).

### Changed
- Switched the AI stack from MediaPipe/LiteRT to llama.cpp + MiniCPM5-1B; removed `LiteRTLMEngine` and MediaPipe `tasks-genai`.
- Strip punctuation and filter stopwords in `RAGEngine` keyword search; corrected token budget to the actual 4K context window.
