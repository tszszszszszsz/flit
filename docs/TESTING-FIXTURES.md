# Shared fixtures for flaky-pattern hazards

> Design note only. This file is the sole deliverable of this subagent; no source,
> build, Gradle or git change is made here. The proposal below is a *specification*
> for a future test-only helper, not a claim that the helper already exists.
>
> Read first, as rules and master plan: `docs/TESTING.md` (§1 evidence levels,
> §3 rig command, §7.4 two-bot recipe, **§8 flaky patterns and fixes**, §9 how to
> add tests) and `docs/roadmap/00-plan.md` (the four-addition plan and its
> "Existing seams used" table). The fixture must not change what any test claims:
> §1 weakest-level rule and §9's "exercise the production seam" rule still govern.

## 1. Why a shared fixture is warranted

§8:974-975 introduces the table as "timing and state hazards observed while
running the suite, with the mitigation each test uses"; §9:1012-1018 promotes
those mitigations into rules (deterministic inputs, `finally` cleanup, watchdog
shape). The same mitigations are currently re-implemented per class:

- **Four private `user.home` locks** for one JVM-global property:
  `ParcelCliTest.kt:47`, `ParcelCliHarnessTest.kt:60`, `CourierCliTest.kt:44`,
  `CourierCarrierHarnessTest.kt:63`. §8:989 names the underlying state-sharing
  hazard; `ParcelCliTest.kt:46` itself says "`user.home` is JVM-global: only one
  test may switch it at a time". Four independent locks do not actually
  serialise four classes against each other.
- **Five recursive-delete helpers**:
  `ParcelCliTest.kt:50-57`, `ParcelCliHarnessTest.kt:66-73`,
  `CourierCliTest.kt:46-51`, `CourierCarrierHarnessTest.kt:72-77`,
  `RelayServerTest.kt:402-407`.
- **23 test files** call `Files.createTempDirectory` directly.
- **Five copies of the harness-home root rule** — besides the four
  `harnessHome()`-based helpers above, `CourierCliTest.kt:78-83` re-implements
  the env-then-`user.home` path as `expectedHome()` with the comment "kept local
  so this test needs no fixture".
- **Six abort set/reset pairs** on one process-wide knob:
  `LinkServerParityTest.kt:199/212`, `:361/373`, `:527/531` and
  `RelayServerTest.kt:188/194` (reset also in `finally` at `:224`).

The shared fixture should own only **process-global / JVM-global** state and
boilerplate that has exactly one correct shape. Semantics that distinguish one
test's claim from another stay in the test.

## 2. Evidence map — §8 citation → current source

Line numbers in §8 are from an older snapshot; where they drift, both are given.
The current-source column is the one to use when editing.

| Hazard | §8 / other doc evidence | Current source evidence | Duplication / drift note |
| --- | --- | --- | --- |
| **FLIT_HARNESS_HOME isolation** | `TESTING.md:989` (identity/state sharing, "Give each bot its own `FLIT_HARNESS_HOME`"); `TESTING.md:18-19` (zero-skipped is an observation with the var unset); `TESTING.md:905-938` (two bots, distinct homes, one-shot CLI); `TESTING.md:937` cites `docs/circle.md:357-361` | `Harness.kt:104-114` — `harnessHome()` reads `FLIT_HARNESS_HOME` before `user.home`; `Harness.kt:128-134` loads/creates identity there; `ParcelCliTest.kt:43-44,70-88`; `ParcelCliHarnessTest.kt:56-57,75-90`; `CourierCliTest.kt:40-41,78-83,93-105`; `CourierCarrierHarnessTest.kt:59-60,79-85`; `CircleHarnessTest.kt:1056-1059`; `RelayServerTest.kt:594-597,730-733` | §8:989 cites `Harness.kt:81-99` → now `:104-114`; its `docs/circle.md:357-361` pointer now lands on bearer-invite text, not homes. The env is read by `System.getenv` and cannot be redirected in a JDK 21 test JVM without `--add-opens` (comments at `ParcelCliTest.kt:63-65`, `ParcelCliHarnessTest.kt:36-38`). |
| **assumeTrue skip gates** | `TESTING.md:989,991`; rig header `.github/workflows/rig.yml:8-9` — "Zero skipped is asserted, not merely observed: FLIT_HARNESS_HOME and POSIX file attributes can skip cases silently"; `:60-67` asserts all XML counters zero | Same call sites as above: `assumeTrue` at `ParcelCliTest.kt:71-75`, `ParcelCliHarnessTest.kt:76-80`, `CourierCarrierHarnessTest.kt:80-84`, `CourierCliTest.kt:94-98`, `CircleHarnessTest.kt:1056-1059`, `RelayServerTest.kt:594-597`, `:730-733`; plus a distinct POSIX gate at `CourierCliTest.kt:681-684` ("POSIX file attributes are unavailable here") | Eight gates in all, with several different reason strings. A shared gate must keep `assumeTrue` (skip, not pass) so CI's skipped=0 assertion still catches a pinned home or a missing POSIX view. |
| **fresh shells for the rig** | `TESTING.md:990` (concurrent CI runs); `TESTING.md:991` (inherited `FLIT_TRACE` / stale `serve`); `TESTING.md:221-232,269-293` (rig command, `--rerun-tasks` deliberate); `TESTING.md:911-919` (terminal A/B with different exported homes); `:938` (each CLI command is one-shot) | `.github/workflows/rig.yml:18-20` (`concurrency.group = rig-${{ github.ref }}`, `cancel-in-progress`), `:43-51` (`--no-daemon --stacktrace --rerun-tasks`, no `env.sh`), `:60-67` (fresh XML assertion); env reads at `Harness.kt:111` and `PeerHttpClient.kt:110` | §8:990 cites `rig.yml:14-16` → now `:18-20`. This is a **run-discipline** hazard, not a Kotlin fixture: env vars are inherited from the launching shell and are read once per process. |
| **temp roots per test** | `TESTING.md:984` ("`Files.createTempDirectory(...)` per test; assert exact file count and bytes; close servers/clients in `finally`"); `TESTING.md:1013-1015` | `RelayServerTest.kt:113,158,598`; `PartialSidecarTest.kt:68`; `LinkServerParityTest.kt:130,314`; `ParcelCliHarnessTest.kt:63,95-96` (`tempRoots` list + `AfterEach` cleanup at `:85-88`); `CourierCarrierHarnessTest.kt:66,89-94`; `CourierCliTest.kt:54-61`; `CircleHarnessTest.kt:1060` | Five delete helpers (§1). The fixture can own root creation, tracking and deletion; exact-count/hash assertions stay per test. |
| **ephemeral ports** | `TESTING.md:983` ("All network-ish tests use `port = 0` or `ServerSocket(0)`; bind an ephemeral port and pass the assigned value through `SendTarget`"); `TESTING.md:1013` | `RelayServerTest.kt:111,156,231,251,318,411` (`RelayServer().start(0)`), `:277` (`ServerSocket(0)`), `:127,170` (`SendTarget(..., relay.port, ...)`); `CircleHarnessTest.kt:100,424`, `:105,421`; `PadCliTest.kt:288,293`; `DownloadHarnessTest.kt:74,154,163`; `ProtocolServerDoorTest.kt:50`; `TurboProgressTest.kt:55,69` | **Documented exception:** `LinkServerParityTest.kt:153,166,188` uses literal `53317`, but its client is `SimLinkProvider` at `:150` (in-memory pipe, no socket) so no real bind occurs. Do not "fix" those literals blindly. |
| **clock injection** | `TESTING.md:980` — "do not trim [the 11 s sleep] without a clock-injection seam"; `TESTING.md:1010` (fake at transport boundary: "an injected clock or carrier") | `RelayServerTest.kt:210` (`delay(11_000)`, actual site for §8's cited `:187`); CLI clock injection via `CourierCarrierHarnessTest.kt:444-452` (`--ttl droppedAt.toString()`, comment "wall-clock-free"); `CourierCliTest.kt:263-265` (`nowMs` at SWEEP boundary), `:270-271` (non-sweep kinds ignore injected clock); `CircleHarnessTest.kt:65-71` (`nowMs` parameter threading into `createdMs`) | There is no single injectable clock abstraction; the seams are a CLI `--ttl`, explicit `nowMs` parameters and a deliberately long sleep. A fixture cannot pick the seam for a given claim. |
| **seeded random bytes** | `TESTING.md:986` ("Seed every generator; keep the seed in the test source"); `TESTING.md:1012` | `LinkServerParityTest.kt:179` (`Random(4242)`), `:341` (`Random(777)`), `:522` (`Random(909)`); `RelayServerTest.kt:122` (`Random(42)`), `:167` (`Random(99)`); `CircleHarnessTest.kt:254,441`; `ParcelCliHarnessTest.kt:213,254,274`; `DownloadHarnessTest.kt:102,143`; `DropKeyCliTest.kt:192,210,253`; `PartialSidecarTest.kt:68` | §8's `Random(7/42/99)` examples are still present. §9:1013 explicitly says keep the seed in the test source, so a `payload(size, seed)` wrapper would only hide the evidence. |
| **watchdog timeouts** | `TESTING.md:982` (daemon watchdog, 60 s dump + `halt(97)`, `withTimeoutOrNull(90_000)`, interrupt in `finally`; "Copy this shape for any new duplex test"); `TESTING.md:1017-1018` | `LinkServerParityTest.kt:103-125` (parity run: `thread(isDaemon = true)` at `:104`, `Thread.sleep(60_000)` at `:106`, stack dump `:110-116`, `withTimeoutOrNull(90_000)` at `:121`, `harnessWd.interrupt()` at `:124`); `:287-309` (death run, same shape); `:452-462` (unreachable run, `withTimeoutOrNull(90_000)` at `:462`) | Two watchdogs with different thread names/labels, one run without a watchdog. Sharing the *shape* is desirable; sharing a single object would mask which run wedged. |
| **createdMs invariant** | `TESTING.md:987` (pass `createdMs` explicitly for `now − REPLAY_WINDOW_MS − margin`; defaults only for fresh events); `TESTING.md:1012-1013` | `CircleCoreTest.kt:187`; `PadCanonicalTest.kt:250` (`REPLAY_WINDOW_MS == 6 h`) and `:263`; `CircleHardeningTest.kt:138`; `ReplayBoundaryTest.kt:27,128`; `PanicTest.kt:175`; `FlitCircleHostTest.kt:499`; `FlitCircleSyncTest.kt:1651,1659`; `CourierCliTest.kt:595`; `CircleHarnessTest.kt:374`; `CourierCarryDecisionTest.kt:106,127`. Derived-value invariant: `CourierCarrierHarnessTest.kt:239` asserts `expiresMs == createdMs + MAX_PARCEL_TTL_MS` and `:270` asserts `createdMs` survives the fold. | §8 cites `CircleCoreTest.kt:108,256`, `PanicTest.kt:166`, `FlitCircleHostTest.kt:154,370`, `CircleHarnessTest.kt:345` — all have drifted (now `:187`, `:175`, `:499`, `:374`). Only the *rule* is sharable; the boundary arithmetic is per claim. |
| **abort knobs** | `TESTING.md:979` (global mutable knob, set only for the abort window, reset `0L` in `finally`; single JVM); `TESTING.md:1015-1016` | Companion knob: `PeerHttpClient.kt:29-34` (`@Volatile var testAbortBytes`), `:36-40` (`FLIT_TEST_ABORT_BYTES` env + `abortOnceFired`), `:106-111` (resolution to `abortAfter`, env fallback). Set/reset: `LinkServerParityTest.kt:199/212,361/373,527/531`; `RelayServerTest.kt:188/194/224`. App-side setter: `FlitEngine.kt:2008-2010` (`debug.flit.abortbytes`). Per-test carrier-death knobs: `RelayServerTest.kt:176-186` (`connects > 3`), `LinkServerParityTest.kt:514-520` (`dials > 3`) | §8's `RelayServerTest.kt:165,171,201` → now `:188,194,224`. The companion object is the *global* knob; the dial counters are local and must stay local. |
| **global kill switch** | `TESTING.md:982` — the watchdog "dumps all thread stacks and `halt(97)` after 60 s" | `LinkServerParityTest.kt:117` and `:301` — `Runtime.getRuntime().halt(97)`; `:104-118` and `:288-302` are the two threads that own it. Secondary process-wide switch: `PeerHttpClient.testAbortBytes` at `PeerHttpClient.kt:33` (settable from `FlitEngine.kt:2010`), which kills the *first upload body*, not the JVM | `halt(97)` is deliberately global: it terminates the Gradle test JVM so a duplex deadlock cannot hang the rig. It must never be generalised into a routine timeout helper. |
| *(adjacent, not in the proposed API)* QR round-trip under load | `TESTING.md:985` | `ParcelCli.kt:355-367` (escalates 768/1024/1536 px, stages nothing until every frame round-trips); `ParcelCliHarnessTest.kt:153-177` (`frameString` retries scales `1..6` with `TRY_HARDER`) | Production + reader behaviour; per-test by design. |

## 3. Proposed smallest shared-fixture API

One test-only file, in the module that owns the rig and already depends on
`:protocol` (`harness/build.gradle.kts:11-12`):

```
harness/src/test/kotlin/app/flit/share/harness/FlitTestFixtures.kt
internal object FlitTestFixtures { ... }
```

Five members; nothing else:

```kotlin
internal object FlitTestFixtures {
    /** One lock for the JVM-global `user.home` property across every harness class. */
    internal val homeLock = Any()

    /**
     * assumeTrue(FLIT_HARNESS_HOME is unset), then hold [homeLock], point
     * `user.home` at a private temp root for [block], restore the old value and
     * delete the root in `finally`. Skips rather than writing into the caller's
     * real harness home. Use for any test that touches identity or circle state.
     */
    fun <T> isolatedHome(label: String, block: (Path) -> T): T

    /** A fresh per-test temp root with best-effort recursive cleanup in `finally`. */
    fun <T> tempRoot(prefix: String, block: (Path) -> T): T

    /** Recursive delete used by both helpers; NOFOLLOW_LINKS, reverse-order walk. */
    fun deleteRecursively(path: Path)

    /** Bind-and-release a free port for cases that need the number before bind. */
    fun freePort(): Int

    /** Set `PeerHttpClient.testAbortBytes` for the abort window only; reset in `finally`. */
    fun <T> withAbortBytes(bytes: Long, block: () -> T): T
}
```

Why exactly these five:

1. **`homeLock` + `isolatedHome`** collapse the four private locks and the seven
   home-related `assumeTrue` gates into one serialisation point; the fixture also
   replaces `CourierCliTest.kt:78-83`'s `expectedHome()` duplication. It becomes
   the single place that reads `System.getenv("FLIT_HARNESS_HOME")` and mutates
   `user.home`, so the rule "pinned home ⇒ skip" has one implementation and one
   message (the POSIX gate stays its own assumption). It keeps the
   `assumeTrue` (not a silent pass) so `.github/workflows/rig.yml:8-9,60-67`
   continues to fail a run whose shell pinned the variable.
2. **`tempRoot` + `deleteRecursively`** replace five near-identical delete
   helpers and the scattered `createTempDirectory`/`try`/`finally` blocks while
   preserving §8:984's "per test" rule.
3. **`freePort()`** covers `ServerSocket(0)` cases such as
   `CircleHarnessTest.kt:424` and `RelayServerTest.kt:277`. Preferred form when
   the server can be created first is still `ServerConfig(port = 0)` /
   `RelayServer().start(0)` followed by `server.port` into `SendTarget`
   (`RelayServerTest.kt:127,170`; `CircleHarnessTest.kt:105`): it has no
   bind-to-number TOCTOU gap.
4. **`withAbortBytes`** makes §8:979's invariant ("set only for the abort window,
   reset to `0L` in `finally`") impossible to forget. It wraps only the global
   companion knob; the `FLIT_TEST_ABORT_BYTES` env and `debug.flit.abortbytes`
   debug prop stay process-start inputs and are controlled by the fresh shell,
   not by this helper.

**Deliberately excluded:** a generic watchdog/timeout helper, a random-payload
helper, a `createdMs` helper, and any clock wrapper. Each would either hide
test-specific assertions or give a global kill switch a comfortable home.
Protocol/core tests keep their current local patterns; they do not need the
harness fixture and §9:995-1001 puts wire claims in `protocol/`, app-state claims
in `app/`.

## 4. Hazard → owner

| Hazard | Shared fixture | Still per-test |
| --- | --- | --- |
| FLIT_HARNESS_HOME isolation | `isolatedHome` (single env read, single `user.home` switch) | "Give each bot its own home" in the two-bot device walk (`TESTING.md:905-938`) — two shells, not a JVM helper |
| assumeTrue skip gates | `isolatedHome` (uniform skip with reason) | POSIX-file-attribute gate named in `rig.yml:9` and `TESTING.md:18-19`; keep its own assumption |
| Fresh shells for the rig | none — run discipline (§5) | exporting/unsetting env, `--no-daemon --rerun-tasks`, CI concurrency, one-shot CLI bots |
| Temp roots per test | `tempRoot`, `deleteRecursively` | exact file count + bytes/hash assertions; server/client `close()` in `finally`; "delete nothing a queue whitelist should keep" (`TESTING.md:1016`) |
| Ephemeral ports | `freePort()` for pre-bind cases | prefer `port = 0` + `server.port` → `SendTarget`; the `53317` literals in `LinkServerParityTest.kt:153,166,188` are simulate-pipe labels, not sockets |
| Clock injection | none | `--ttl` injection (`CourierCarrierHarnessTest.kt:444-452`), explicit `nowMs` (`CircleHarnessTest.kt:65-71`), and the 11 s stale-window sleep (`RelayServerTest.kt:210`) — choose per claim; never trim the sleep without adding a seam (`TESTING.md:980`) |
| Seeded random bytes | none | every seed stays visible in the test source (`TESTING.md:986,1013`); examples above |
| Watchdog timeouts | none | run-specific watchdog name/label, 60 s `halt(97)` decision and `withTimeoutOrNull(90_000)` at `LinkServerParityTest.kt:104-125,288-309,462` |
| createdMs invariant | none | boundary arithmetic per window (`now − REPLAY_WINDOW_MS − margin`), `REPLAY_WINDOW_MS == 6 h` pinned at `PadCanonicalTest.kt:250`, `expiresMs == createdMs + TTL` at `CourierCarrierHarnessTest.kt:239` |
| Abort knobs | `withAbortBytes` for the companion knob | env/debug-prop sources (`PeerHttpClient.kt:110`, `FlitEngine.kt:2009-2010`); dial-count death knobs (`RelayServerTest.kt:176-186`, `LinkServerParityTest.kt:514-520`) |
| Global kill switch | none — `halt(97)` is intentionally test-local | both JVM-kill watchdogs at `LinkServerParityTest.kt:117,301`; never route them through a shared helper |

## 5. Run discipline: "fresh shells for the rig"

This is the one hazard with no code-level fixture, because the state is the
process environment itself: `harnessHome()` reads it at `Harness.kt:111` and the
abort fallback at `PeerHttpClient.kt:110`. Rules to record alongside the rig:
- Launch each rig from a shell with `FLIT_HARNESS_HOME`, `FLIT_TRACE` and
  `FLIT_TEST_ABORT_BYTES` **unset**; §1:18-19 makes the green count conditional
  on the first, and §8:991 covers the other two.
- Use the CI shape `.github/workflows/rig.yml:43-51`:
  `--no-daemon --stacktrace --rerun-tasks`; no long-lived daemon inherits an
  earlier run's JVM state, and `:60-67` asserts fresh XML with all counters zero.
  Locally the equivalent is `source env.sh && ./gradlew --no-daemon --rerun-tasks …`
  (`TESTING.md:269-293`); `env.sh` itself only pins the JDK on `PATH`.
- Keep the per-ref concurrency group (`:18-20`) so two pushes cannot race on
  build outputs — §8:990.
- For device walks, one shell per bot with a distinct `FLIT_HARNESS_HOME`
  (`TESTING.md:911-919`); a bot must never share a home with `serve`
  (`TESTING.md:935-937`), which is how the fan-out observation became ambiguous.

## 6. Adoption notes

- Introduce the fixture as a new test-only file; then migrate the four
  `homeLock`-owning classes and `RelayServerTest` in one change so the lock is
  genuinely shared. Do not change counts or assertions while migrating — §9:1019-1027
  requires re-running with `--rerun-tasks` and updating counts in §2, §4 and the
  cross-linked docs if names or counts move.
- Verify by class name, not file name (§9:1020), and assert `skipped = 0`: an
  `assumeTrue` gate that fires silently would otherwise turn a hazard into a
  green run.
- **Citation hygiene:** §8's own file:line references have drifted (noted in §2:
  `Harness.kt:81-99` → `:104-114`, `RelayServerTest.kt:187` → `:210`,
  `CircleCoreTest.kt:108,256` → `:187`, `rig.yml:14-16` → `:18-20`, and the stale
  `docs/circle.md:357-361` pointer). When this proposal is implemented, update
  §8 to the current-source column rather than copying the old numbers forward.
