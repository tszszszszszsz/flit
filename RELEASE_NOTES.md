# Flit — release notes

## Planned — v0.3.2 security closeout wave

This section describes changes that have landed in source; it is not a finished
release. Build files still declare `0.3.1` (code 4), and no `v0.3.2` artifact has
been assembled here. The last recorded four-module test XML shows 1,479 tests (463
protocol + 187 core + 257 app + 572 harness) with zero failures, zero errors and
zero skipped cases; the release assembly is green after the R8 keep-rule fix.

The prepare gate binds a Flit-marked sender's declared fingerprint to a signed
certificate digest and checks it against persisted pinned or QR-known rows. The
CLI exposes `--only-trusted`, `--qr-only`, `--pinned` and `--known` on `serve`;
all are off by default, so v2.2 senders keep the auto-accept path. The send path
can require the TLS peer certificate to match an expected fingerprint and refuses
before any body leaves the sender when it does not match. Replay boundaries and
announce admission were tightened. `flit-cli relay` binds loopback by default,
requires a strong token for a non-loopback bind, backs off repeated wrong tokens
per address, caps parked tickets and uses a finite park timeout. Dependency pins
moved to Bouncy Castle 1.87 and a single Netty patch level, 4.2.21.Final, with a
resolution floor of at least 4.2.18.Final.

v2.2 routes, DTO fields and status codes are unchanged; the new prepare headers
are Flit-only and are ignored when no gate is on. Evidence is JVM-pure and
in-process harness; no device walk is claimed and no security proof is made. No account, cloud,
advertisement, telemetry or phone-home dependency was added, and no desktop app
is part of this planned release.

## v0.3.1

A signed JOIN proof closes fingerprint impersonation at admission. A joining
member signs a stateless proof bound to the host fingerprint, circle id, invite,
its own fingerprint and a five-minute clock bucket; the host recomputes it from
the request before admitting anyone. An invited party that cannot prove it holds
the claimed fingerprint is refused, and a client that still sends a pre-proof
JOIN is refused with an exact reason. The routes, headers, DTO fields and v2.2
status codes are unchanged.

A shared authority gate makes rekey officer-only. The app, the CLI and the host
fold an answer by one rule: a JOIN is never folded out of a host answer, a REKEY
is folded only when its author is a current owner or admin, and ordinary events
fold only inside their own circle. A departing officer cannot hand the group key
to a remaining member in the same batch, and a forced rotation on departure
outranks a rekey admitted alongside it.

The replay guard is restored on app ingress. The app verifies a signed event
before reserving its id, dedups by id in canonical order and keeps the batch and
log caps, so a forgery cannot burn a valid event's id and a replay cannot be
folded twice.

The CLI verifies host answers with `--host-fp`. The fingerprint printed by
`serve` is pinned at join, and every later answer must be signed by that host;
rotated keys are learned only from host-signed REKEY events in the signed log
and installed by generation. A key carried in an unverified answer or a sync
response is never adopted.

Wire routes, headers, DTOs and status codes are unchanged by this release; only
the admission proof and the shared fold rule are added, and pre-proof JOIN
clients are refused. No device walk is claimed: the evidence is JVM-pure
protocol tests plus in-process app and CLI harness tests from the green rig.

## v0.3.0

* **Circle pad.** A Circle can keep one shared, line-oriented text pad in the
  signed event log. Members put a keyed line, delete a key, and read a derived
  view on the phone or with `flit-cli circle pad put|del|show`. The view is
  rebuilt from the log on every fold; there is no second stored copy and no new
  route or wire field. Per key, the operation with the greatest
  `(lamport, authorFp, id)` wins, so members resolve the same log to the same
  view regardless of delivery order.
* **Signed delivery receipts.** Sender and receiver record a receipt for each
  delivered drop; the app and CLI show the same author tally. Receipts ride the
  existing Circle event path; no new route or status code was added.
* **Per-drop content keys.** Each Circle file drop carries its own content key,
  wrapped to member certificates. A member who leaves no longer unwraps later
  drops; earlier drops keep their bytes.
* **QR air-gap parcels.** A parcel can be encoded into PNG frames and decoded
  from a camera feed without a network between devices. The frame codec and the
  courier carry path stay inside the existing v2.2 wire rules.
* **Courier carry.** An offline member's signed events can travel through a
  second device. Carry is used only by an explicit peer-to-peer handoff; there
  is no user-facing opt-in setting. Parcels expire on their own 24 h TTL, not
  the Circle replay window.
* **Small surface additions.** Fingerprint fallback labels use a derived short
  code, pad search runs on the pad card, and the shipped BLE duty cycle is
  checked at start-up as an observation only; a violation is logged and does
  not change carrier behavior.
* Wire protocol remains v2.2. A v0.2.0 peer sees the same routes, headers, DTO
  fields and status codes as before. No account, cloud, advertisement,
  telemetry or phone-home dependency was added.

Counts, commands and the evidence table are in `docs/TESTING.md`. The dated
layer records are under `docs/completions/`.

## v0.2.0

* **Works when Wi‑Fi doesn't.** With no network between the phones (mobile data only,
  dead access point) the roster keeps working: the engine lights Bluetooth discovery at
  exactly that moment, and the same secure v2.2 exchange rides the Bluetooth carrier once
  you turn on **Transfer over Bluetooth** (off by default). The prompts you see are the
  OS's own (nearby-devices permission, radio power), each asked once per device.
* **The "send later" queue keeps its promise end to end:** a second share to an
  already-waiting peer joins that batch instead of failing; a flush broken by the peer
  walking out keeps its row and retries when they're back; completed batches release
  their storage grants.
* **Cache hygiene:** a start-time sweep reclaims disk from staged copies a previous
  process left behind (queue-referenced copies are remembered and kept).
* Harness: `bt-sim` runs a full protocol exchange (both ends one process) through the
  simulated Bluetooth pipe against the production server and client — the
  transport-agnostic regression gate for everything above.
* Same wire protocol v2.2, byte-identical on the Bluetooth pipe; TLS and resume behave
  exactly as over Wi‑Fi — **within one carrier**: the kept prefix is bound to the
  requester's origin (IP over Wi‑Fi, MAC over Bluetooth), so switching carriers takes a
  clean full resend rather than a cross-transport continuation.

> **Dated correction (2026-11-25):** the original v0.2.0 copy said "No new settings, no
> new vocabulary — the prompts you see are the OS's own." That contract was superseded
> on **2026-11-24** by the opt-in **Transfer over Bluetooth** option in Options (off,
> inert by default). It is deliberately a new setting and a new string; discovery-only
> LE still surfaces nothing. Bluetooth is a reachability fallback, not a speed upgrade.

---

## v0.1.0 — (GitHub Releases / Play "What's new")

### Highlights

* **Device-to-device over your own Wi-Fi.** No accounts, no cloud, no cables.
  Register and file exchange ride mutual TLS with pinned fingerprints; UDP
  announce metadata is plain JSON on the LAN.
* **Resumable transfers.** An interrupted upload keeps its prefix and continues
  from there when the device is back — hash-exact both ways.
* **Direct-to-storage receive.** Incoming files stream into a pending
  Downloads/Flit row, your chosen default folder, or a per-device folder for
  trusted devices — no temp files, no double copies.
* **Send later.** Send to an offline device and the queue completes it the
  moment it reappears.
* **Text notes** ride the same secure wire as files — from the share sheet or
  the in-app composer.
* **Options that matter:** Material You theme (light/dark/auto), rename your
  device, trusted-senders-only gate, hidden mode, start-on-boot, battery
  opt-out helper.
* **Received ledger:** tap to open, one-tap re-share.
* Quick settings tile, progress notifications with live speed, cross-platform
  via the open protocol v2.2 (compatible with other protocol v2.2 clients).

## Install

- `app-release.apk` — sideload, locally signed build. No AAB has been assembled;
  a Play upload bundle is a future plan.

Verification: the local APK verifies against `keystore/flit-release.jks`
(SHA-256 `b6f08dea473266189b0e49f1c41eb32d3b022915258be0a35844b045e94687ed`).
CI builds without `keystore.properties` fall back to debug signing.
