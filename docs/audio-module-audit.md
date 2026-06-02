# sb-module-audio — Production-Readiness Audit

_Date: 2026-06-01 · Baseline: `./gradlew :modules:sb-module-audio:build` → **BUILD SUCCESSFUL** (Gradle 8.10.2). Module has **zero tests** (`:test NO-SOURCE`)._

Method: manual deep-read of the core services + a 9-agent workflow that swept all 23 commands, 2 interaction handlers, models and i18n bundles, and **adversarially verified** the load-bearing lifecycle claims (incl. Lavalink v4 / lavaplayer event semantics). Raw output: `.omc` workflow run `wf_d1d14c95-1c1`.

---

## CRITICAL — module is functionally broken on common paths

### C1. `get(create=true)` throws `IllegalStateException: Recursive update` — breaks first `/play` per guild
`PlayerServiceImpl.get()` (line 82) calls `registerInstance(...)` **inside** `instancesByGuild.computeIfAbsent { … }`, and `registerInstance` (`PlayerListenerAdapter.kt:143`) does `instancesByGuild[id] = instance` — a **same-key `put` inside the `computeIfAbsent` mapping function**. On `ConcurrentHashMap` (empty bin → reservation node) this throws `IllegalStateException: Recursive update` (empirically reproduced on JDK 21.0.9). It is not a `DiscordException`, so it escapes `PlayCommand`'s catch → hung "thinking…" + no playback. Also: the `musicConfigService.getOrCreate` (DB) and `lavaAudioService.player(id).block()` (Lavalink REST) run **while holding the bin lock**, and `@Transactional` on `get()` is a **no-op** (bypassed by `getOrCreate→get` self-invocation).
**Fix:** return the bare `PlaybackInstance(id, player)` from the lambda (computeIfAbsent stores it); hoist the DB + `.block()` REST I/O out of the lambda; drop the ineffective `@Transactional`.

### C2. Every `/playlist` subcommand throws `LazyInitializationException`
`Playlist.items` is `@OneToMany(LAZY)`; `PlaylistRepository` finders have no `JOIN FETCH`/`@EntityGraph`. `getByGuild`/`get` are `@Transactional(readOnly=true)`, so the session closes before the command (running on a coroutine, no OSIV) touches `playlist.items`. `/playlist load` (`PlaylistCommand:118-119` + `PlaylistServiceImpl.loadAndPlay:91`), `list` (`:175`) and `show` (`:207-223`) all detonate.
**Fix:** `@EntityGraph(attributePaths=["items"])` on the finders (or map items inside the transactional service method).

---

## HIGH — broken commands & lifecycle correctness

| ID | Finding | Location | Fix |
|----|---------|----------|-----|
| H1 | **`monitor()` is never scheduled** — inactivity auto-disconnect (5 min) + dead-panel GC never run (CONFIRMED) | `PlayerServiceImpl:433`, no caller | Schedule via `scheduleWithFixedDelay(::monitor, 60s)` |
| H2 | **24/7 disconnects on queue-end** — `onTrackEnd→clearInstance` disconnects without checking `twentyFourSeven` (CONFIRMED) | `PlayerServiceImpl:488-527` | Guard disconnect with `if (!instance.twentyFourSeven)` |
| H3 | **`/play` bypasses all queue/duration/duplicate/stream limits** — `validateSingle` has zero callers; only playlists are validated (CONFIRMED) | `ValidationService:32`; `play():259` | Call `validateSingle` before `enqueue` in `play()` |
| H4 | **Double-advance on track exception** — `onTrackException` calls `playNext()`, then lavaplayer's guaranteed trailing `TrackEndEvent(LOAD_FAILED, mayStartNext=true)` calls it again → an extra track is skipped (CONFIRMED, exception path only) | `PlayerServiceImpl:500` | Remove `playNext` from `onTrackException`; **keep** it in `onTrackStuck` (stuck emits no autonomous end event) |
| H5 | **`/remove` & `/move` off-by-one** — `/queue` numbers the first *upcoming* track as `1` (= full index `cursor+1`), but commands pass `index-1`, so they hit the wrong track / always fail on position 1 | `RemoveCommand:43`, `MoveCommand:46` | Map position through cursor base (`cursor + position`), not `position-1` |
| H6 | **`/playlist delete` authorization bypass** — `delete()` ignores `requesterId`, always returns true; any member deletes any playlist | `PlaylistServiceImpl:41`, `PlaylistCommand:147` | Load + compare owner id, reject mismatch |
| H7 | **`/history` shows the *upcoming* queue, not played tracks** — uses `queueSnapshot()` (future) instead of `playlist[0..cursor]` | `HistoryCommand:38` | Add `historySnapshot()` returning played slice |
| H8 | **`/lyrics` `IndexOutOfBoundsException`** on empty-but-non-null lyrics (`"".chunked(4000)` → `pages[-1]`) | `LyricsCommand:63,70-73` | Guard `isNullOrBlank()`; clamp page into `pages.indices` |
| H9 | **Queue pagination "Prev" crash** — `prev` branch not re-clamped to `totalPages-1`; on a shrunk/stale panel `subList(from>to)` throws on the JDA event thread → "interaction failed" | `QueuePaginationHandler:60-64` | `newPage.coerceIn(0, (totalPages-1).coerceAtLeast(0))` |
| H10 | **`/play` deferred reply leaks non-`DiscordException` failures** as a permanent "thinking…" (load errors, the C-cast, reactive empties) | `PlayCommand:45-54,47` | Safe-cast channel; broaden catch (rethrow `CancellationException`), edit hook with localized error |
| H11 | **`CancellationException` swallowed** in `PlayerButtonHandler` coroutines (`catch (e: Exception)`) — also in `PlayerServiceImpl` connect-retry loop & track handlers | `PlayerButtonHandler:94,106` | Rethrow `CancellationException` before generic catch |

### i18n (HIGH subset)
- **H12. Missing message keys throw `NoSuchMessageException`:** `discord.command.audio.error.{notInChannel,connectionTimeout,loadFailed,noMatches}` (`PlayerServiceImpl`), all 8 `discord.command.audio.queue.limits.*` (`ValidationService`), and `discord.command.audio.endReason.*` (`AudioMessageManager:356`, panel render) are defined in **no bundle**. The `audio_*.properties` use a different namespace (`audio.*`).
- **H13. Raw keys shown to users:** ~20 command catch blocks do `context.reply(e.message)` where `e.message` is the unresolved i18n key (or a hardcoded English sentence passed *as* a key) → users see `audio.error.no_active_player` verbatim.

---

## MEDIUM / LOW (34 / 15) — mostly i18n + polish (full list in workflow output)

- **Systemic i18n gap:** ~all command success/error strings are hardcoded English even though localized `audio.*` keys already exist in `audio_en/ru.properties` (87 keys each, in sync). No `messages_ru.properties` exists.
- `/seek` defers then sends a follow-up → leaves a stray empty placeholder message (`SeekCommand:40`).
- `RepeatMode` emoji uses Discord shortcodes `Emoji.fromFormatted(":repeat:")` JDA can't resolve (latent — currently unused).
- **Dead code / ignored config:** `searchProviders: List<IAudioSearchProvider>` injected but unused (no impls); `Connection.timeoutMs` config ignored (hardcoded `10_000` in `connectAndWait`); `discovery != null` always-true check; deprecated `scheduleWithFixedDelay` overload; `LyricsCommand:42` "condition always true" (compiler warning).
- **Startup:** `DefaultAudioServiceImpl.configure` does `runBlocking { addNodes() }` blocking up to 30s on the startup thread.

---

## Cross-cutting: zero tests
No `src/test`. For a "production-quality" bar, the cheapest high-value coverage is the **pure-logic state machine** in `PlaybackInstance` (queue/cursor across all repeat modes, `enqueue`/`nextToPlay`/`moveTo`/`removeByIndex`/`skipTo`/`clear` math, concurrency), then regression tests pinning C1, H1–H5. `mockk` + `kotlinx-coroutines-test` are already in the version catalog.

---

## Recommended remediation order (tightest constraint = playback lifecycle)
1. **Crashes:** C1 (recursive-update + lock/I-O + `@Transactional`), C2 (lazy-init).
2. **Lifecycle correctness:** H1 (schedule monitor), H2 (24/7), H4 (double-advance), H3 (validate bypass), H11 (cancellation).
3. **Command correctness:** H5 (off-by-one), H6 (auth), H7 (history), H8 (lyrics), H9 (pagination), H10 (`/play` error handling).
4. **i18n:** H12 (add missing keys — stops crashes), H13 (resolve keys in reply path), then migrate hardcoded strings to existing `audio.*` keys.
5. **Polish/perf:** dead code, ignored config, non-blocking startup, `/seek` UX.
6. **Tests:** `PlaybackInstance` first, then lifecycle regressions for the above.

---

## RESOLUTION STATUS — remediation pass (2026-06-02)

_Verification: `./gradlew :modules:sb-module-audio:build` → **BUILD SUCCESSFUL**, zero compile errors/warnings, all tests green (`--rerun-tasks` confirmed). en/ru bundles key-identical._

### Crashes
- **C1 — FIXED.** `get(create=true)` no longer mutates the same key inside `computeIfAbsent`: it builds `PlaybackInstance(guildId, player)` and publishes via `putIfAbsent`; DB `getOrCreate` + Lavalink `.player()` REST I/O hoisted out of any map lambda; ineffective `@Transactional` removed. Regression test: `PlayerServiceImplTest.getOrCreate on a fresh guild …`.
- **C2 — FIXED.** `@EntityGraph(attributePaths=["items"])` on `PlaylistRepository.findAllByGuildId/findByUuid/findById(Long)` — `/playlist load|list|show` no longer hit `LazyInitializationException`.

### Lifecycle (HIGH)
- **H1 — FIXED.** `monitor()` annotated `@Scheduled(fixedDelay = 60_000L)`.
- **H2 — FIXED.** Queue-exhaustion routes through `handleQueueExhausted(...)`: 24/7 resets+stays connected, otherwise clears. No disconnect while `twentyFourSeven`.
- **H3 — FIXED.** `play()` calls `validationService.validateSingle(request, member)` before announce/enqueue.
- **H4 — FIXED.** `onTrackException` no longer calls `playNext` (the trailing `TrackEndEvent(LOAD_FAILED)` advances). `onTrackStuck` still advances (no autonomous end event).
- **H5 — FIXED.** New `skipToUpcoming/removeUpcoming/moveUpcoming` map the user's 1-based upcoming position through the cursor base (no `-1`).
- **H6 — FIXED (design).** No owner column exists on `Playlist`; playlists are guild-shared, so `/playlist delete` is gated on `Permission.MANAGE_SERVER` (`delete(playlistId)` dropped `requesterId`).
- **H7 — FIXED.** `historySnapshot()` returns the already-played slice (reversed); `/history` uses it.
- **H8 — FIXED.** `/lyrics` guards `isNullOrBlank()` and clamps page into range.
- **H9 — FIXED.** Pagination clamps `newPage.coerceIn(0, (totalPages-1).coerceAtLeast(0))` both directions.
- **H10 — FIXED.** `/play` safe-casts the channel before defer, rethrows `CancellationException`, edits the hook with a resolved localized error.
- **H11 — FIXED.** `CancellationException` rethrown before generic catch in `PlayerButtonHandler` + `PlayerServiceImpl` connect-retry loop.

### i18n — full localization migration (DONE)
- **Root cause (deeper than H12):** the `audio.*` bundle was never registered as a `ModuleMessageSource`, so *no* `audio.*` key resolved and missing keys surfaced as **raw key text** (not `NoSuchMessageException` — `MessageServiceImpl` passes the code as `defaultMessage`). Fixed: `AudioModuleConfig.audioMessageSource()` now returns `ModuleMessageSource("audio")`.
- **DiscordException** exposes `val arguments` so the reply layer can resolve parameterized keys: `messageService.getMessage(e.message, *e.arguments)`.
- **H13 / systemic gap — FIXED.** All 27 command catch blocks + both interaction handlers now resolve keys via injected `MessageService`. Every `throw DiscordException("literal")` and discrete `context.reply("literal")` migrated to `AudioMessages.*` keys (existing translated keys reused; ~9 new keys added with en+ru). Two raw-key-shipped bugs in `PlayCommand` (lines 53/67) fixed.
- **Zero-args safety:** `AbstractMessageSource` skips `MessageFormat` when args are empty, so a `{0}`-bearing key resolved with no args would ship literal `{0}`. Mapping is behavior-preserving (no-interp literals → no-placeholder keys; the catch fallback `ERROR_UNEXPECTED` is placeholder-free). Pinned by `AudioMessagesResolutionTest`.
- **messages_ru — DONE.** `audio_ru.properties` is key-identical to `audio_en.properties`.

### Polish / perf (DONE)
- Removed unused `searchProviders: List<IAudioSearchProvider>` injection (+ import + test arg).
- Wired `Connection.timeoutMs` (default 10000) into `connectAndWait` — replaced hardcoded `10_000`.
- Removed always-true `discovery != null` check (`LavalinkDiscovery` is non-null).
- Fixed deprecated `scheduleWithFixedDelay(Runnable, long)` → `(Runnable, Duration)` (`DefaultAudioServiceImpl`; `AudioMessageManager` already used the `Duration` overload).
- Removed dead `RepeatMode.emoji` property (the `fromFormatted(":repeat:")` shortcodes JDA can't resolve; never read anywhere).
- `/seek` stray placeholder removed (H-level item, done in command-correctness pass).

### Tests added
- `PlaybackInstanceTest` (pure state machine), `PlayerServiceImplTest` (C1 regression), `AudioMessagesResolutionTest` (bundle wiring + key presence + zero-arg fallback safety + arg substitution, en/ru).

### Embed localization (DONE — user-requested extension)
- Embed **titles & section labels** are now localized across `/queue`, `/nowplaying`, `/history`, `/playlist list|show`, `/lyrics`, and `QueuePaginationHandler` (titles, "Now Playing"/"Up Next" headers, "by {author}", Volume/Repeat/Filter line, "LIVE", "No upcoming tracks.", "…and N more", "N total track(s)", lyrics Artist/Page/Source footer). ~5 new keys + 3 constants over existing keys, en+ru. Pinned by `AudioMessagesResolutionTest.embed label keys resolve …`.
- **Intentional exception — paginated "Page x/y" footers stay English.** `QueuePaginationHandler.extractCurrentPage` (`:140`) parses the message footer with `Regex("Page (\\d+)/")` to recover the current page on prev/next. Localizing that footer would break page extraction. The `/queue` and pagination footers are therefore left English by necessity until page state is moved into the button customId. Per-track unit suffixes (e.g. "track(s)" in playlist list lines) are also left as-is (data lines, awkward pluralization, negligible value).

### Deliberately deferred (documented decision, not an omission)
- **`runBlocking { addNodes() }` startup gate** (`DefaultAudioServiceImpl.configure`) — left intentional. It is not a bug: it returns as soon as one node connects (fast happy path); the 30s is only a worst-case bound + readiness log. Making startup non-blocking would let the bot serve audio before Lavalink is ready (now handled cleanly by `ERROR_LAVALINK_UNAVAILABLE`, but a behavior change without clear benefit). Evaluated and kept to preserve the readiness guarantee.
