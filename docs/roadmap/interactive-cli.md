# Interactive CLI — plan

This is a plan. No shell source, launcher, build file or release record has changed. The
wave that produced it was read-only: eight orchestrators, forty design slices and forty
review slices, each owning one file under `/tmp/opencode/cli-plan/`. Counts and claims
below are backed by that evidence or by current source; none is a test result.

## Goal

One installed command, `flit`, opens an interactive shell. It greets the user by CLI
name, shows a prompt, keeps a bounded view of nearby devices, uses color and numbered
selection when a terminal is present, and guides each action through explicit
confirmation. `help` explains every command; `exit` stops discovery and background jobs
before returning. The one-shot `flit-cli` commands remain unchanged and available.

## Scope boundaries

- No wire change: no v2.2 route, header, DTO field, status or byte changes.
- No new Gradle module and no new dependency. All shell sources land in `:harness`
  under `app.flit.share.harness.shell`, except `FlitShell.kt`, which stays flat so the
  compiled main class is `app.flit.share.harness.FlitShellKt`.
- `install-cli.sh` gains a second launcher named `flit`; the existing `flit-cli`
  launcher, distribution name and version stay as they are.
- Wi-Fi and LAN are first-class. Bluetooth remains a labelled boundary in this CLI
  because the radio lives in the Android app. Relay is opt-in and last. Both the shell
  and the one-shot CLI now use the unchanged `SendTarget.relayFor` seam for a
  self-hosted pairer; no relay is started by the shell and no phone-to-phone relay
  walk is recorded.
- No account, cloud, ads, telemetry or SDK that phones home.
- No automatic send, download, listen, trust, pairing or relay action. Every action
  follows an explicit command and, where risky, an explicit confirmation.
- No version or tag claim in shell output. The tree still declares `0.3.1`/code 4 and
  marks `v0.3.2` planned; the shell prints neither.

## Integrator decisions on review findings

The reviewers found three P0 compile blockers and a larger set of P1 conflicts. These
decisions bind the implementation. A slice that contradicts one of them is superseded.

1. **Launcher facade (P0, R01).** Call `app.flit.share.harness.FlitShellKt.main`, not
   `Harness.main`. The compiled facade for `Harness.kt` is `HarnessKt`; `Harness.main`
   does not exist as a JVM entry name.
2. **Discovery start signature (P0, R13).** `UdpDiscovery.start` is `suspend`. The
   session collector's `start` must be `suspend` or launch and await on an injected
   scope. No `runCatching` around a suspend call.
3. **Module boundary (P0, R32).** `:harness` depends on `:protocol` and `:core` only.
   Shell code cannot import `FlitKnown`, `QrUi`, `FlitEngine` or any `:app` class.
   QR onboarding reuses core `Qr`/`parseAddCode`, the protocol `TrustGate` stores and a
   new harness-local 0600 known-devices file; scanned peers are not silently promoted to
   PINNED, and Bluetooth/relay onboarding stays a recorded boundary until reachable.
4. **Registry and session shapes (P0, R16/R17/R18).** One canonical registry API
   (`resolve`, `all`, `available`, `completions`, `stopAll`) and one canonical
   `lastList` shape. `lastList` holds `List<ListRow>` with a stable opaque id, a
   display name, size and digest. Row number is 1-based into that list; `--id` uses the
   opaque id printed by `list`. No `Table`, `GetRow` or `List<DownloadFile>` alternative
   survives.
5. **Process-exit boundary (P0, R34).** The exhaustive `exitProcess` list includes
   `Harness.kt:204` and `BtSim.kt:47,117,133` in addition to the D34 set. `bt-sim` is
   dispatched at `Harness.kt:185`, so an unwrapped handler kills the shell. A display-only
   `showOnce` sink carries one-time handoff values (ticket, invite, token) without
   persisting them; the redaction choke point never replaces a handoff with `<redacted>`
   on its one permitted display. The `EvidenceLevel` definition is a single sealed enum,
   not two class bodies.
6. **Dispatch mode.** Closed routing set per D38/R38: `dispatch` for bounded one-shots
   made `internal`, result-returning and using injected `out`/`err`; a lifecycle runtime
   (`HostRuntime`, `ServeRuntime`, `RelayRuntime`) for `host`, `serve` and `relay`, never
   in-process through `dispatch`; `ProcessOneShotRunner` for handlers that still call
   `exitProcess` or own private state. `dispatch` is `suspend`, with one `runBlocking` in
   the launcher. `exitProcess` remains only in the one-shot `main` and in the shell
   launcher after the loop. `ConsoleDelegate`'s raw `println` calls move to the injected
   sinks; guided `get` sets `expectServerFp` from the session pin or ticket; the pin check
   used by the shell is re-exported as a callable harness seam rather than the
   `internal` protocol function. Subprocess stdout passes through the same redaction
   choke point as in-process output.
7. **TTY signal.** The installed `flit` launcher exports `FLIT_TTY` from a real stdout
   TTY probe. When `FLIT_TTY` is unset, a `/proc/self/fd/1` probe is authoritative; if
   that probe is unavailable, detection returns plain, not `System.console()`. `NO_COLOR`
   (non-empty, including `0`), `TERM=dumb` and unknown `TERM` disable color. Numbered
   selection and number-key entry are the reachable selectors in plain mode. On an
   interactive TTY a slash menu with arrow-key navigation is reachable; raw-mode
   input is confined to that TTY.
8. **Secret handling.** One `ShellRedaction.render` choke point masks tokens, ticket
   URIs, 64-hex pins, invites and group keys before any sink. Hidden input goes through
   `ReplIO.readSecret`, not a global `System.console()` call. A download ticket is shown
   in full exactly once at `host` start to the TTY handoff sink; every later display uses
   the redacted `DownloadCode.toString()`. Session persistence is off by default; when
   enabled it writes a 0600 file and a 0700 directory under `harnessHome()`.
9. **Consent.** One `ShellActionGuard` with tiers READ, LOCAL_WRITE, EXCHANGE and
   PRIVILEGED/DESTRUCTIVE. Exchange accepts an affirmative TTY answer or typed `--yes`
   in non-TTY; privileged and destructive actions require a TTY. `panic` accepts typed
   `--yes`, `courier sweep` does not. The tier table is closed: every registered name
   appears in exactly one tier, including `circle post/poll/vote/sync`,
   `courier drop/carry` and `parcel encode`. `get --all` passes the confirmed ids rather
   than relying on a catalogue that may change between `list` and `get`. Cancellation
   never sends bytes. `circle rekey` is a recorded boundary, not a command: there is no
   dispatch branch, usage line or `CircleRequest` action, and rotation is host-side on
   departure. The serve auto-accept warning cites `Harness.kt:670-690`, not `:772-794`.
10. **Auto-find wording.** Listen-only discovery sends no application announce and
   publishes no identity, but `joinGroup` emits IGMP membership traffic. Documentation
   says "listen-only, no announce, no register", never "zero egress". The daemon starts
   once per session and stops at `exit`; interrupting `find` does not stop it.
11. **Transfer vocabulary.** `--pin` on `send` is an offer code appended as `?pin=` and
   is not verified by the harness receiver. Help calls it `offerCode`. The TLS anchor
   is `--host-fp` → `expectServerFp`. "Pairing code" means a `flit://` QR URI only.
12. **Gate reachability (P0, R33).** `DownloadCli.host` hardcodes its prepare gates off.
    A shell command that enables `onlyTrusted` or `qrOnly` must extend `hostServe` with
    gate config and rosters, or record the boundary and drop the claim. Both gates on
    require the same fingerprint in both rosters, not merely two non-empty lists.
13. **Resume vocabulary.** `ServerCore` has a token-keyed `PartRegistry` and repopulates
    parts from sidecars on restart. The shell records that no *remote* part list is
    exposed; it does not claim no inventory exists. `get` stays non-resumable.
14. **Panic origin.** The shell gates banners on a QR-known or persisted set, not the
    discovery cache, and never attaches an alias from an announced fingerprint alone.
    For relayed alerts the verified origin is "from" and the sender is shown only as
    "via" or "relayed by". HTTP 200 is "accepted", never "delivered".
15. **Evidence labels.** Shell-only captures stay CODE, PURE or SIM-HARN. A PTY smoke
    run is SIM-HARN. No DEVICE row is claimed by this wave; counts come only from fresh
    `--rerun-tasks` XML.

## Command surface

The initial registry has these names. Aliases are first-token only.

| Group | Commands | Notes |
| --- | --- | --- |
| Builtins | `help`, `exit`, `clear`, `set`, `history`, `complete`, `status` | Registered by the registry, not assumed by D10. |
| Discovery | `peers`, `find`, `use`, `info` | `find --sweep` is explicit and bounded; no auto-action. |
| Download | `host`, `list`, `get`, `ticket` | `host` grants by default only when explicitly started; ticket paste uses hidden input. |
| Transfer | `serve`, `send` | Bounded jobs; progress at the existing ~10 Hz cap. |
| Circle | `circle create/join/post/poll/vote/file/receipt/pad/role/kick/leave/sync` | No `rekey` verb; governance needs confirmation. |
| Carry | `courier drop/carry/receive/status/sweep`, `parcel encode/decode` | Bag and frame copies are operator steps; no auto-handoff. |
| Operator | `relay`, `panic`, `parse-qr`, `qr`, `bt-sim`, `trust`, `gates` | Relay opt-in and last; panic is informational only. |

Aliases: `scan|find → discover` is rejected because `find` is canonical in O3/D14;
the settled set is `ls|dir → list`, `dl|download|fetch → get`, `share → host`,
`select → use`, `jobs → status`, `?|h → help`, `q|quit → exit`, `config → set`.
`forget` is a secret-clear builtin, not a peer-row verb; peer removal is recorded as a
boundary.

## Shell flow

On launch: resolve the JDK 21 binary once, start one listen-only discovery daemon,
print the greeting (`flit`, `help`, `exit` on line 1), print a bounded auto-find line,
then the prompt. Auto-find uses one 8-second deadline and the existing announce
interval; an empty roster prints four bounded lines naming `serve`, `host`, the hidden
peer case and `find --sweep`. Any prompt answer may cancel with EOF or Ctrl-C.

`host` asks for folder, bind address and port, mints or accepts a strong token, starts
a managed listener, prints the ticket once, and returns to the prompt with a job handle.
`list` renders a numbered table from `lastList`. `get` accepts row numbers or opaque
ids, checks caps before the first request, writes to `.<name>.part` then moves into
place with `CREATE_NEW`, and prints the same verification summary the one-shot uses.
`get` is non-resumable: an interruption deletes the part and reports retry from start.

## Files proposed (implementation, not started)

- `harness/src/main/kotlin/app/flit/share/harness/FlitShell.kt` — installed main.
- `harness/src/main/kotlin/app/flit/share/harness/shell/` — `ShellLine`, `CommandRegistry`,
  `Repl`, `Theme`, `SelectList`, `ShellHistory`, `Session`, `SessionStore`,
  `ShellRedaction`, `ShellActionGuard`, `ShellCode`, `ShellLog`, `PeerViews`,
  `DownloadTable`, `ProgressRenderer`, `ResumeStatusView`, `TrustOnboarding`,
  `CourierFlow`, `ParcelGuide`, `ShellBanner`, `ShellHelp` and the adapters named in D38.
- `harness/src/test/kotlin/app/flit/share/harness/shell/` — the classes named in D39.
- `install-cli.sh` — add the `flit` launcher and one JDK 21 gate used by both launchers.
- No change to `settings.gradle.kts`, `libs.versions.toml`, `:core`, `:protocol` or `:app`.

Visibility changes are limited to the `private` handlers and stdout-bound functions
listed in D38; each becomes `internal` with an injected `out`/`err` and an `Int` result.

## Tests and gates

Tier A pins pure seams in memory: lexer, registry, theme decision, session, redaction,
banner, help and the flow planners. Class names follow D39's seam-owned list; O8's
umbrella names are tier labels, not separate classes. Tier B runs the installed launcher
with piped stdin/stdout and asserts no `0x1B` byte in non-TTY, help coverage for every
registered name, no-arg parity and clean EOF. The child environment unsets
`FLIT_HARNESS_HOME` and `FLIT_TTY`. Tier C uses a test-only Python stdlib `pty` driver for
color and number-key selection. It is gated on PTY availability, and the gate is
recorded alongside the count so the zero-skipped assertion stays meaningful; it is not
silently skipped.

SIM-HARN walks cover auto-find with a local announcer, host/list/get hash-exact, send
and progress, circle post/vote, courier bag copy and parcel frame copy, each with a
separate `FLIT_HARNESS_HOME`. Gates G0–G6 from O8 and rollout gates RC0–RC3 from D40
apply: no commit before a forced four-module rig, `check-test-xml.py` and
`flit-precommit.py` pass. The XML scanner still covers four modules; new harness cases
must stay under those roots or the scanner is extended in the same change.

## Rollout

W0 contract and pure seams; W1 launcher, prompt, help and registry with no network
action; W2 discovery, peers and selection; W3 download and transfer; W4 circle, courier,
parcel, relay, QR and gates; W5 evidence, docs and closeout. Wi-Fi and LAN paths land
before relay. One integrator commit per wave, with build-ahead allowed. A device walk
against the current APK remains a separate later gate and is not part of this plan.

## Open decisions

- Whether `FLIT_TTY` is exported by the launcher (decision 5 adopts it; D01/O6 text is
  superseded where it disagrees).
- Whether `remember invite/key` values are transient-only or persisted under the 0600
  store; default is transient.
- Whether `find --sweep` ships in the first wave; default is yes behind explicit command.
- Raw-mode input uses the POSIX `stty` utility on a real stdin TTY; no terminal library is accepted (default no).
- Whether the four-module XML scanner is extended if a new module is ever proposed;
  default is no new module for this plan.
