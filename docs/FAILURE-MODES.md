# Failure modes and the conclusion matrix

> Part of the Flit design set. [Ladder and index](transport-bluetooth.md) ·
> [Wire contracts](CONTRACTS.md) · [Security](SECURITY.md) · [Performance](PERFORMANCE.md) ·
> [Testing](TESTING.md) · [Operations](OPERATIONS.md) ·
> [Circle](circle.md) · [Open file / sharing restore](open-file-and-sharing-restore.md) ·
> milestones [A](milestone-a.md), [C](milestone-c.md), [D](milestone-d.md), [E](milestone-e.md).

| Tag | Meaning |
| --- | --- |
| **CODE** | Read from the source at the `file:line` cited. States what the program does, not what was observed running. |
| **PURE** | Deterministic JVM unit test in `protocol/src/test` or `app/src/test` (no Android, no socket, no device). |
| **SIM/HARN** | Harness test or `bt-sim` run against the production client/server over in-process pipes or loopback TLS. The dated roadmap and CLI tables write this tag as SIM-HARN. |
| **DEVICE** | An observation on physical hardware with attached logcat, UI, state or digest from a phone-centred walk. A CLI-only or in-process run stays SIM-HARN. The dated walks are cited; nothing else is claimed as walked. |

Current rig state: last recorded XML (2026-11-28, `docs/TESTING.md` §1) —
**463 protocol + 187 core + 257 app + 632 harness = 1,539 tests, 0 failures, 0
errors, 0 skipped** from the fresh four-module run after the shell landed. That result covers the four test tasks;
the release assembly is also recorded green after the R8 keep-rule change. The 769 figure (359 + 323 + 87), the 714 figure
(330 + 309 + 75) and the three-module 778 green figure are historical; the older
302-test figure was green at `72225f8` and is historical too. The non-profit constraint holds
throughout: no accounts, no cloud, no ads, no telemetry, no phone-home SDKs;
every recovery path below is local.

---

## 0. The one contract that decides every outcome

Almost every "retry or conclude" question reduces to a single rule at the
protocol/app boundary. Milestone A's first hardware walk caught a defect that
deleted a batch (see [milestone A](milestone-a.md#as-first-hardware-walk-caught-a-c-era-defect-2026-11-15)).

> **A returned `SendReport` means exactly one thing: the receiver spoke.**
> A thrown `TransferUnreachable` means no receiver answer exists.

- `TransferUnreachable : IOException` is declared at
  `protocol/.../client/ProtocolClient.kt:70`. It is thrown when the prepare
  handshake cannot reach a receiver (`:255-270`), when per-file attempts exhaust
  on a carrier-shaped failure (`:444-455`), and re-thrown unchanged from the
  per-file wrapper (`:357-358`). Cancellation (`CancellationException`) is
  deliberately *not* converted; it propagates (`:263-264`, `:355-356`,
  `:442-443`).
- `dispatchTo` is `suspend` and runs inline; a throw leaves the app-side owe
  untouched (`app/.../FlitEngine.kt:2582-2600`, `:2727-2748`). Fresh sends
  (`send`/`sendShare`, `:2499-2512`) launch it in `scope`; the queue flush
  (`flushQueueFor`, `:2163-2233`) calls it synchronously and drops tokens only
  after a report returns.
- The receive side mirrors it: a cancelled or failed upload ends the receiver
  session as **cancelled**, never saved
  (`protocol/.../server/ServerCore.kt:628-647`, `:1076-1084`).

The local-only interactive `flit` shell does not change this wire contract. Its
own conclusions are in §3.18; none of them adds a wire row or a DEVICE
observation.

### 0.1 Prepare outcomes — a small table that settles most cases

| Receiver answer at `/prepare-upload` | Sender decision | Bytes / row fate | Evidence |
| --- | --- | --- | --- |
| `200` + `PrepareUploadResponse` | continue to uploads | nothing concluded yet | CODE `ProtocolClient.kt:291-295` |
| `204` (no accepted file after path sanitising) | return empty `SendReport` | concluded; no bytes moved | CODE `:271-273` |
| `403` + `X-Flit-Refusal: declined` | return `SendReport(declined = true)` | **concluded batch** — row/spool released | CODE `:274-287`; PURE `ProtocolRefusalTest` (`a marked prepare decline carries the refusal header …`, `sendFiles turns a marked decline into a concluded report not a throw`) |
| bare `403`, `409`, `5xx` | throw `TransferException` (transient, retriable) | carrier did speak but story not concluded; app-side row survives a throw | CODE `:274-290` |
| connect refused / reset / EOF / re-prepare IO failure | throw `TransferUnreachable` | **kept** — the hunt re-enters the flush | CODE `:265-270`, `:444-455`; PURE `ResumeAndTurboTest`; SIM/HARN `RelayServerTest` |

The refusal marker is `X-Flit-Refusal: declined` with status `403`
(`protocol/.../Protocol.kt:104-105`; `ServerCore.kt:311-324`). A QR-unknown or
untrusted sender is declined at prepare by the app delegate
(`FlitEngine.kt:967-989`); a plain v2.2 peer's unmarked `403` is not a
conclusion. See [CONTRACTS.md](CONTRACTS.md) for the route-level
shape.

### 0.2 Exact constants that bound every retry

| Constant | Value | Where | Effect |
| --- | --- | --- | --- |
| `ACCEPT_TIMEOUT_MS` | 30 000 | `ProtocolClient.kt:771` | prepare may wait for a human |
| `UPLOAD_TIMEOUT_MS` | 120 000 | `ProtocolClient.kt:772` | per-exchange body budget |
| sender upload attempts | 3 (`while (attempt < 3)`) | `ProtocolClient.kt:476` | then `TransferUnreachable` |
| `ServerCore.MAX_ATTEMPTS` | 3 | `ServerCore.kt:1622` | receiver token/IP claim budget (`:448-459`) |
| hunt cadence | 2 s, 5 s, 15 s, 30 s, then 60 s | `FlitRoute.kt:49-50` | owed-fingerprint probes |
| Circle sync backoff | 5 s base ×2ⁿ, cap 120 s; real delays 10/20/40/80/120 s | `FlitCircleSync.kt:44-54` | per-peer fan-out retry |
| Circle delivery-worker tick | 30 000; per-sha backoff 20/40/60 s | `FlitEngine.kt:612-629`, `:603-605` | pending/failed drop retries |
| part aging | 24 h | `ServerCore.kt:1835` | stale `.part` / `.part.token` sweep |
| Circle event cap / replay window / skew / seen | 500 / 6 h / 5 min / 4096 | `FlitCircleStore.kt:72`, `CircleCore.kt:23-29` | bounded log and replay gate |
| Pad body / view caps | `MAX_LINES` 256, `MAX_KEY_CHARS` 128, `MAX_TEXT_CHARS` 4096 | `PadCore.kt` | closed pad body gate and derived-view bound; the whole body also stays under `CircleCore.MAX_BODY_CHARS` (16 KiB) |
| panic hops / replay / skew / seen | 3 / 6 h / 5 min / 1024 | `PanicCore.kt:18-27` | forward budget and dedup |
| `MAX_ENVELOPE_CHARS` | 12 288 (12 KiB) | `CourierEnvelope.kt` | Base64 envelope cap; the framed `parcel` body stays under `MAX_BODY_CHARS` |
| `MAX_PARCELS` | 256 | `CourierCarryCore.kt` | Bag cap; a Full refusal reserves no id |
| `MAX_PARCEL_TTL_MS` | 86 400 000 (24 h) | `CourierCarryCore.kt` | `expiresMs = createdMs + MAX_PARCEL_TTL_MS`; also the courier replay window's past side — a parcel stays openable for its whole carried lifetime |
| bag `MAX_SEEN` | 4096 | `CourierCarryCore.kt` | Bag id reservation shared by `evaluate` and `fresh`, separate from the Circle set |
| courier `open` window / skew | 24 h / 5 min | `CourierEnvelope.kt`, `CourierCarryCore.kt` | Past side is the parcel TTL (`MAX_PARCEL_TTL_MS`), future side is `CircleCore.CLOCK_SKEW_MS`; compared by subtraction, no second replay set |
| app parcel display / paste caps | `MAX_PARCEL_FRAMES` 64, `PARCEL_PASTE_MAX_CHARS` 16 000, `PARCEL_FRAME_INTERVAL_MS` 400L, `PARCEL_FRAME_SIZE_PX` 240 | `ParcelUi` (roadmap "Constants owned here") | Display cap equals codec `MAX_FRAMES`; cadence and render side are configured values, not measured timing |
| QR parcel frame caps consumed unchanged | `MAX_FRAMES` 64, `MAX_CHUNK_BYTES` 512, `MAX_AIR_GAP_PARCEL_BYTES` 131072, `MAX_AIR_GAP_PAYLOAD_BYTES` 5120 | `ParcelCodec.kt:50`, `:56`, `:53`, `:61` | 64 frames and 128 KiB are defensive wire caps; the real payload ceiling is 5120 bytes inside the 12 KiB sealed-envelope Base64 cap (about 24 frames); the app defines no second grammar |
| JOIN proof bucket / body | `JOIN_PROOF_BUCKET_MS` 300 000 (5 min), `FLITJOIN1` tag, `{"proof"}` with a 43-char Base64URL SHA-256 | `CircleCore.kt` | a proof is admitted in the current bucket ±1; stale, future or duplicate is `join proof replay` |
| Replay reservation retain | `REPLAY_WINDOW_MS + CLOCK_SKEW_MS` = 6 h 5 min, saturating at `Long.MAX_VALUE` | `CircleCore.kt:32-37`, `:123-147` | only expired reservations are purged; a live id is never evicted, and a saturated set returns `Full` |
| Prepare binding caps | `MAX_PREPARE_CERT_CHARS` 8 KiB, `MAX_PREPARE_SIG_CHARS` 2 KiB | `ServerCore.kt:1618-1619` | oversized or malformed `X-Flit-Prepare-Cert` / `X-Flit-Prepare-Sig` is refused before the delegate |
| Trust-gate input bounds | `MIN_FINGERPRINT_CHARS` 64, `MAX_FINGERPRINT_CHARS` 128, `MAX_INPUT_CHARS` 256, `CODE_CHARS` 12 | `TrustGate.kt:34-47` | hostile declared or presented strings fail closed without throwing; logs carry a 12-hex code only |
| Announce admission caps | 1 s repeat window, `MAX_PEERS` 256, alias 64, 64-hex fingerprint; wire listener 256 fingerprints / 64 per source / 60 s TTL / 8 registers | `core/AnnounceAdmission.kt:56-223`, `UdpDiscovery.kt:220-340` | a refused announce touches no registry, route, pin or register job |
| Relay policy | 3 wrong tokens → per-IP backoff 1 s doubling to 300 s; 1024 parked tickets; 300 s park TTL; non-loopback token >= 12 chars and ~48 bits | `RelayCore.kt:104-155`, `RelayServer.kt:78-95` | a bad token never pairs; a non-loopback bind without a strong token is refused at startup |
| Gzip unpack ceiling | `MAX_UNPACK_BYTES` 512 MiB | `core/FlitCrush.kt:28-33`, `:86-123` | decoded bytes are counted before each write; a bomb's partial output is deleted |
| Keyed landing name | `MAX_NAME_CHARS` 256; separators, controls, `.`/`..`, trailing dot/space and device names refused | `DropKeyCore.kt:47-101` | an unsafe announced name is refused at parse time and again at the write with `CREATE_NEW` + `NOFOLLOW_LINKS` |
| TLS peer pin | `SendTarget.expectServerFp`, null by default | `ProtocolClient.kt:40,50`, `TlsIdentity.kt:309-322` | a declared pin on plain HTTP throws before a socket; a TLS mismatch throws before the first request byte |

---

## 1. The master matrix (one-line form)

Read this first; the sections below unfold each row. This matrix stays a wire
matrix; the local-only interactive shell is concluded separately in §3.18.

| Flow / bad event | Retries? | Concludes? | Keeps bytes? | Drops? | Evidence |
| --- | --- | --- | --- | --- | --- |
| Prepare declined (marked `403`) | no | yes — `declined = true` report | no — spool/row released | spool copies + queue tokens | CODE / PURE |
| Prepare transient (`409`, `5xx`, unmarked `403`) | yes, via next touch/hunt | no | yes — owe row + spool | nothing | CODE |
| Carrier death before prepare | yes | no | yes | nothing | CODE / PURE |
| Mid-body death, plain, attempts left | yes — up to 3 | no | receiver keeps prefix; sender keeps owe | nothing | CODE / PURE / DEVICE |
| Mid-body death, attempts exhausted | yes (outer hunt) | no — `TransferUnreachable` | both sides keep | nothing | CODE / PURE |
| Full-length body, bad digest | no (sender re-sends clean) | yes — `422` mismatch | **drops** the part/sidecar/entry | corrupt bytes | CODE / PURE |
| Resume base no longer held | no | yes for that attach (`409`) | base part untouched | nothing | CODE / PURE |
| Wi‑Fi ↔ Bluetooth switch | clean full resend | per-file report | origin mismatch refuses old part | old prefix ages out | CODE / DEVICE |
| Queue row, no item openable | yes (manual/cancel) | no | row kept, tokens unchanged | transient spool copies only | CODE |
| Queue row, merged batch partially sent | yes | per-token | surgical `without()` leaves the rest | only concluded tokens/grants | CODE / PURE / DEVICE |
| Relay death mid-transfer | yes — both ends re-subscribe | no — `TransferUnreachable` | receiver prefix + sender owe | nothing | CODE / SIM / DEVICE |
| Relay unpaired / wrong token | yes (calm backoff) | refusal only | no bytes moved | ghost ticket withdrawn | CODE / PURE / SIM |
| Circle drop: thrown carrier / no route | yes (~30 s worker) | no — `PENDING` | spool kept | nothing | CODE / SIM |
| Circle drop: returned decline | no | `REFUSED` (terminal) | spool kept until all recipients terminal | nothing yet | CODE / SIM |
| Circle drop: returned `failed` | no in that pass | `FAILED` (terminal per recipient) | spool kept until all recipients terminal | nothing yet | CODE / SIM |
| Circle drop: returned `sent` | no | `SENT` (terminal) | bytes landed hash-exact | spool after all terminal | CODE / SIM / DEVICE |
| Circle drop: spool file gone | no | record dropped | nothing | delivery record + card status | CODE |
| Circle log: replay / wrong circle / forged cert | no | event skipped | log unchanged | event | CODE / PURE / SIM |
| Circle pad: malformed body / wrong circle / replayed id / over-cap / torn snapshot | no | ignored, deduped or bounded; view unchanged | previous view and signed log unchanged | bad, foreign, repeat, over-cap or unmatched snapshot events | CODE / PURE |
| Circle pad app/CLI: malformed key/text / over-cap / failed post / stale view | no | refused before signing or kept in the signed log for repair; unchanged pad is not republished | previous view and signed log unchanged | rejected input, over-cap body, failed fan-out or stale derived view | CODE / PURE |
| Circle leave/kick | no | membership removed, generation bumped, key rotated | local earlier log stays plaintext | roster entry + old key material | CODE / PURE / SIM / DEVICE |
| Circle JOIN with no JOIN event / only an alias body | no | host-signed `200` refusal `join proof required` | no key, roster unchanged | the bare request | CODE `CircleCore.joinProofFailure`, `ServerCore.circleRoute`; PURE `JoinProofTest` |
| Circle JOIN with malformed, forged or wrongly bound proof | no | host-signed `200` refusal `invalid join proof` | no key; a failed cert is not pinned | the proof event | CODE / PURE `JoinProofTest` |
| Circle JOIN in a stale/future bucket or duplicated | no | host-signed `200` refusal `join proof replay` | no key | the captured or repeated proof | CODE / PURE `JoinProofTest`, `ReplayBoundaryTest` |
| Circle JOIN proof re-signed under a new id with the same digest | no | `join proof replay`: the digest, not the event id, is the single-use key | no key | the re-signed proof | CODE `CircleCore.joinProofFailure`; PURE `ReplayBoundaryTest` |
| Circle event with a replay set full of live ids | yes — a later retry can succeed after a slot expires | `Full`; no id reserved | log unchanged | the newcomer event | CODE `CircleCore.Decision.Full`; PURE `ReplayBoundaryTest` |
| Prepare with no cert/signature while a gate is on, or a mismatched/oversized binding | no | `403` + `X-Flit-Refusal: declined` before the delegate | nothing moved | the prepared batch | CODE `ServerCore.verifyPrepareBinding`; PURE `ProtocolRefusalTest`, `TrustGateTest` |
| Prepare sender whose declared fingerprint differs from the presented certificate digest | no | `CertMismatch` refusal, 12-hex code in the log | nothing moved | the offer | CODE `TrustGate.evaluate`; PURE `TrustGateTest`, `ProtocolRefusalTest` |
| Paired send with a configured TLS peer pin that does not match | no | `IOException` before the first request byte (plain HTTP: before the socket) | sender's queue row and spool kept | nothing | CODE `TlsIdentity.checkPeerPin`; PURE `PeerIdentityPinTest` |
| Panic alert naming a victim origin without the origin's hop-0 signature | no | `403 Forged panic alert`; no pin, no delivery | nothing | the alert | CODE `PanicCore.verifyOrigin`, `ServerCore.panicRoute`; PURE `PanicTest` |
| REKEY / ROLE / admin-mode KICK from a non-officer/non-owner, or any privileged verb with no roles | no | inert history; key, roster and generation unchanged | live key and roster unchanged | the unauthorised event | CODE `CircleAuthority.authorityOf/foldable`; PURE `CircleAuthorityTest` |
| Relay hunt or dispatch leg without explicit `relayFor` plus AUTO/RELAY_ONLY | no | no `register`, no bytes on the relay | owe row kept | nothing | CODE `FlitEngine.relayHuntAllowed/relayDispatchAllowed`; PURE `FlitEngineTest` |
| Announce with bad fingerprint, off-link source, self, `manual@`, repeat or a full registry | no | no discovery callback, no register job | registry, routes and pins unchanged | the datagram | CODE `AnnounceAdmission`, `UdpDiscovery.AnnounceAdmission`; PURE `AnnounceAdmissionTest`, `UdpDiscoveryTest` |
| Keyed drop with an unsafe announced landing name or a symlinked target | no | refused at the body gate and again at write; ciphertext deleted, no ledger row | sealed bytes until cleanup | the unsafe name / symlink target | CODE `DropKeyCore.safeLandingName`, `FlitEngine.writeLandingFile`; PURE `FlitEngineTest` |
| Gzip wire that unpacks past 512 MiB, with traversal or through a symlink | no | unpack refused; partial output deleted; plain name refused | wire bytes untouched | partial output / bad name | CODE `FlitCrush`; PURE `FlitCrushTest` |
| Circle SYNC REKEY from a non-OWNER/ADMIN | no | inert history; key and generation unchanged | roster and live key unchanged | the unauthorised rekey | CODE `CircleAuthority.foldable`, `FlitCircleSync.fresh`, `FlitCircleStore.applyRekey`; PURE `CircleAuthorityTest`, `FlitCircleSyncTest` |
| Circle SYNC same-batch leave + officer rekey | no | officer's rekey refused; host mints a fresh key above the batch generation | old key material dropped on rotation | the officer's hand-off key | CODE host/store/CLI; PURE `FlitCircleHostTest`, `FlitCircleStoreTest`; SIM/HARN `CircleHarnessTest` |
| Circle answer not signed by the pinned host | no | refused before merge; reported as a host-answer failure | local Circle state unchanged | the unsigned answer | CODE `CircleResponse.verify`, CLI `circleAnswerSigned`; SIM/HARN `CircleHarnessTest` |
| QR parcel encode: a frame fails its QR round-trip at every size | no | whole set escalated 768 → 1024 → 1536 px, then exit `2` with nothing staged | source file untouched | no PNG written | CODE `ParcelCli.renderFrames`; PURE `ParcelCliTest` |
| Drop key: no usable recipient cert, or no wrap for the reader | no | no wrap entry / `unwrap` null; no plaintext | source or caller's sealed bytes stay | that entry or the plaintext | CODE / PURE |
| Drop key: roster above `MAX_WRAPS` (32), or wrap over `MAX_WRAPPED_CHARS` (512) | no | `wrap` refuses the whole map; body gate false | source bytes stay with the caller | over-cap map / over-cap body | CODE / PURE |
| Drop key: partial, extra or mistyped keyed body | no | `validFileBody` false; `parseFileKeyBody` null | caller keeps the bytes | the malformed body | CODE / PURE |
| Drop key: tampered `wraps` / `iv` / `cipherSha`, or flipped IV / ciphertext / tag | no | `verify` fails before unwrap, or `open` null | event log / caller's sealed bytes stay | modified event or plaintext | CODE / PURE |
| Per-drop parity: no usable recipient cert at post time | no | refuses — no event, no sealed push | source spool kept | sealed copy if made | CODE / PURE |
| Per-drop parity: roster over `MAX_WRAPS` (32) or wrap over `MAX_WRAPPED_CHARS` (512) | no | refuses the whole map; body gate false | source bytes kept | over-cap map / body | CODE / PURE |
| Per-drop parity: no wrap for the reader, or wrong identity | no | `NO_KEY` / `drop-refused`; no ledger entry | landed ciphertext until cleanup | ciphertext temp; no plaintext | CODE / PURE |
| Per-drop parity: GCM tag failure or plaintext digest mismatch | no | refused; no ledger entry | nothing released | landed ciphertext + temp | CODE / PURE |
| Courier: no recipient cert in log or roster | yes — a later roster answer | no — `seal` refuses | events stay in the sender's own log | nothing | CODE / PURE |
| Courier: bad body keys, oversized envelope, malformed bytes | no | `Invalid` / `decode` null | existing bag unchanged | incoming event or bad row | CODE / PURE |
| Courier: verify fails or cert binding breaks | no | verify false; no pin written | held bytes until `ack` / `expire` | envelope on removal | CODE / PURE |
| Courier: duplicate id or bag at 256 | a Full refusal can be offered again after space frees | `Duplicate` / `Full`; Full reserves nothing | held copy, or all 256 held parcels | incoming copy / offer | CODE / PURE |
| Courier: outside window, expired, wrong `circleId` / `toFp` | no | `OutsideWindow` / `Expired` / `open` refused | existing bag unchanged | incoming or expired parcel | CODE / PURE |
| Courier: pending until encounter, then ack | yes until the addressee is met | Peer accepted the offer at `ack`; no remote proof of opening | parcel until TTL; nothing after ack | acknowledged parcels | CODE / PURE |
| Courier: corrupt bag row or carrier death | yes — persisted bag is re-offered | empty bounded state / no conclusion | unrelated Circle state; persisted `CarryState` | corrupt row / in-memory-only state | CODE / PURE |
| Courier CLI: `--bag` missing or unreadable | no | exit `2`, no state change | nothing moved | nothing | CODE |
| Courier CLI: cert fingerprint differs from `--to`, or bag at quota | no | drop refused, row not added | existing parcels kept | nothing | CODE / PURE |
| Courier CLI: past TTL at `sweep` | no | row `expired` | opened records in `courier-received/` | envelope and row on next sweep | PURE / SIM-HARN |
| Courier CLI: parcel for another fingerprint, or `open` throws | yes — re-export or retry | stays `pending` | envelope kept in `courier-bag/` | nothing | CODE / SIM-HARN |
| Courier CLI: `open` refusal or duplicate id on `receive` | no | row `refused` or `delivered`, no second fold | nothing in Circle state / first folded event | envelope to `courier-rejected/` / duplicate event | SIM-HARN |
| Courier CLI: corrupt `courier.state` or vanished envelope file | no | empty decode with count, or silent skip | bag files / remaining envelopes | stale local rows / nothing | CODE |
| Courier app: no recipient cert for the drop | yes — a later roster answer | no — no `parcel` posted | source events stay in the sender log | nothing | CODE / PURE |
| Courier app: bad `parcel` body or failed signature in `fresh` | no | refused before the bag fold | bag unchanged | incoming event | CODE / PURE |
| Courier app: addressee not met on a sync pass | yes — re-offered via `select` | no — held | bag and signed event stay | nothing | CODE / PURE |
| Courier app: peer accepted the offer | no | `ack`; outcome `handed` = offer accepted, no remote proof | recipient's copy is local and unobserved here | acknowledged bag rows | CODE / PURE |
| Courier app: handoff refused or carrier throws | yes — re-offered on a later pass | outcome `failed`; no `ack` | bag held for retry | nothing | CODE / PURE |
| Courier app: `open` fails at the addressee | held until the core sweep | no fold; no handoff entry or carry line | bag row stays | parsed parcel only | CODE / PURE |
| Courier app: corrupt or absent `courierBag` row | no | empty bag; log line | unrelated Circle state stays | corrupt row | CODE / PURE |
| Courier app: `parcel` row reaches the feed | no | filtered before body parse and tally | signed event stays in the log | feed row only | CODE |
| Courier app: blank SHA/blank outcome, or `handed` read off-device | no | no carry line / generic member line | bytes untouched | nothing | CODE / PURE |
| Courier app: no landed SHA and no matching opening hash behind a carry line | no | `ABSENT`; the carry line never claims delivery | landed copy stays | nothing | CODE / PURE |
| Panic alert | per-device, one attempt per fan-out | `reached/N` confirmed only | banner in memory (max 20) | nothing remote | CODE / PURE / DEVICE |
| Panic forward at hop limit | no | toast, no send | alert stays dismissed locally | forwarded copy | CODE / PURE |
| FGS refused by ROM | no FGS | engine-only while foreground | engine state intact | notification only | CODE |
| `dataSync` 6 h cap (`onTimeout`) | next cold open | notification removed | engine alive while UI open | notification | CODE |
| Process killed (MIUI/memory) | next cold `onCreate`/`onResume` | not concluded | owe row, spools, desired flag | in-memory `running` only | CODE / PURE / DEVICE |

---

## 2. Send / receive failures

### 2.1 Mid-body death, plain upload — what keeps the prefix

**Sender side (CODE).** `uploadAttempts` probes `/partial` on the first attempt
and on every attempt with a confirmed carry (`carried > 0 || attempt == 1`,
`ProtocolClient.kt:411-420`). On a body exception before attempt 3 it polls the
probe up to four times (`:456-463`); any `base` in `1 until total` becomes the
new `carried` and the retry sends only the tail (`:464-469`). Only after attempt
3 does it throw `TransferUnreachable` (`:448-455`). A `422` (full body, bad
digest) sets `carried = total` and retries with the same token (`:477-482`).
A refused claim (session reaped) re-prepares a single-file session and keeps
the on-disk part resumable (`:483-490`).

**Receiver side (CODE).** `ServerCore.uploadRoute` writes the token sidecar
**before the first body byte** (`markPartDiscoverable`, `ServerCore.kt:547-573`,
`:680-693`) so a `SIGKILL` cannot lose discoverability. The keep rules are:

- short body (`bytes < size`) → `keepPart()` puts the token → part → `.part.token`
  sidecar (`:607-613`, `:668-678`);
- cancellation / throw after some bytes → `keepPartAfterAbort()` keeps only when
  the temp is non-empty, otherwise deletes temp + sidecar (`:628-647`,
  `:695-708`);
- full length but digest fail → **drop** temp, sidecar and registry entry, so a
  corrupt base can never be advertised (`:614-624`);
- successful move consumes the part and deletes the sidecar (`:598-606`).

A restarted server repopulates its in-memory `parts` registry from `.part.token`
sidecars with an **empty `senderIp`** (`repopulateParts`, `:1179-1191`). The
probe (`partialRoute`, `:1019-1034`) and the resume attach both call
`resumableFor`/`partsBase`; an empty `senderIp` is accepted from anyone because
the token binds content identity and the final SHA-256 gates the landing
(`:1045-1059`). A **mismatched non-empty** `senderIp` is refused — that is what
forces a clean resend across carriers (`bluetooth-carrier.md#the-one-suspension-of-disbelief`).

**The 409 rule (CODE + PURE).** If an `X-Flit-Resume` header names a base the
receiver no longer holds, the attach answers `409 Resume base no longer held`
and writes nothing (`ServerCore.kt:491-498`, `:511-515`). The 2026-11-18 walk
caught the old behaviour — a claimed part was deleted before the plain attach
could use it, leaving a 711 MB tail written as a fresh file — see
[transport ladder](transport-bluetooth.md). Pinned by
`ResumeAndTurboTest` (`a resume header with no held base is refused with 409 and
writes nothing`).

**Evidence.** PURE: `ResumeAndTurboTest` (5 tests: both RFC `bytes s-e/total` and
`bytes=s-e/total` syntaxes; restart probe/attach; failed-chunk-then-resume;
409-for-missing-base; a real `multi=true` hash-exact landing) and
`PartialSidecarTest` (`the part token sidecar exists before the first body byte`).
DEVICE: 2026-11-14 400 MB force-stop walk — 127,959,040-byte part + sidecar
survived both deaths, restart re-registered it with empty `senderIp`, resume
landed hash-exact and consumed part/sidecar/row
([milestone C](milestone-c.md#milestone-c-on-hardware-2026-11-14)).
DEVICE: 2026-11-24 300 MiB camera shot killed at 33,980,416 B → `recv-resume … from
33980416 bytes` → hash-exact, no leftover part
([transport ladder](transport-bluetooth.md)).

### 2.2 Mid-body death, turbo (multi-socket)

Each range writes at its known offset through `RandomAccessFile`
(`ServerCore.kt:720-779`). `ChunkTracker.add(start, sentInChunk)` counts only
bytes that actually landed, never the declared range length (`:770-774`) — a
short body must not advance the salvage base past real data. A cancellation or
throw mid-chunk marks the partial range covered and calls `keepChunkPart`
(`:780-793`). The salvage base the probe advertises is the **contiguous base
from zero**, never the temp's on-disk length, because the tail may hold
unorderable pieces (`ServerCore.kt:1015-1017`, `:1045-1047`).

On the sender, if the turbo lane is cut short it re-probes `/partial` and falls
back to the plain single-stream resume of the receiver's salvage base
(`ProtocolClient.kt:319-332`). A failed chunk claim must not delete the kept
part — PURE: `ResumeAndTurboTest` (`a failed chunk claim leaves the kept part
intact for a plain resume`). DEVICE: a late kill ~90 % through an 800 MiB
multi-socket send landed hash-exact but took the **clean full-resend** path — a
sparse prefix near completion is not advertised as a resume base
([transport ladder](transport-bluetooth.md)).

### 2.3 Queue rows and spools — the checkpoint that survives process death

**Invariant:** the queue row is written **before** bytes move; it leaves only
after the far side speaks. `QueuedSend` lives in the app's own SharedPreferences
(`FlitRoster.kt:272-306`); a fresh dispatch owes via `queueTokensFor` +
`enqueue` inside `dispatchTo` (`FlitEngine.kt:2638-2660`).

- **Fresh dispatch death:** `dispatchTo`'s catch keeps the owe row and logs
  `<reason> — kept, sends when <peer> reappears` (`:2727-2748`).
- **Flush death:** `flushQueueFor` dispatches synchronously; `dropSent` runs only
  after a report; a throw leaves the row and tokens exactly as they were and
  logs the same "kept" line (`:2185-2222`). `cleanSpools` runs in `finally`
  (`:2221-2226`) because a row keeps **tokens**, never spool paths; the next
  flush re-spools from source.
- **Unopenable items:** if no token can be opened (full disk, revoked grant,
  mid-write camera file) the row is kept with a log entry, not a "send failed"
  message (`:2174-2183`). If some open, `dropSent` removes **only** the opened
  tokens/names; a batch merged in mid-flight stays owed
  (`QueuedSend.without()`, `FlitRoster.kt:49-62`; `dropSent`, `FlitEngine.kt:2792-2806`).
- **Merging:** a second intake joins the waiting batch — tokens union with
  dedup, names append in merge order, oldest timestamp kept
  (`QueuedSend.mergedWith()`, `FlitRoster.kt:33-47`).
- **Grants:** persistable SAF URIs are taken at queue time and released only
  when their tokens leave the row (`releaseGrants`, `FlitEngine.kt:2758-2783`).
  Mixed spool+URI sources cannot be checkpointed and stay best-effort
  (`queueTokensFor`, `:2816-2828`).
- **Start sweep:** killed sessions' spool copies are reclaimed unless a queue
  row remembers them (`FlitSpool.kt:9-48`, 24 h staging window at `:29`).
- **Cancel:** `cancelQueued` ends the row through `dropQueue` → dequeue + grant
  release (`FlitEngine.kt:2779-2783`, `:2832`).

**Evidence.** PURE: `FlitRosterTest` (`a second intake joins the waiting batch`,
`a sent batch leaves its tokens — a batch merged in mid-flight stays owed`,
`dropping the last tokens ends the row`, `display twins leave by first
occurrence`, `the mirror duty rides a merge`) and `FlitSpoolTest`
(`killed sessions' copies die …`, `the send-later queue's whitelist wins
unconditionally`). DEVICE: 2026-10-30 queue walk — serve killed → "kept,
sends when it reappears" → second file merged into one row → serve restarted →
`sent 2/2`, both landed; cancel walked too
([bluetooth carrier](bluetooth-carrier.md)).
The grant-release leg is **code-verified only**: that walk used cache-path
tokens, so no SAF grant was in play (see [README](../README.md#current-capabilities-verified-on-device)).

### 2.4 Hunt, carrier migration and the relay-last rule

The hunter is a 2 s worker over owed fingerprints (`FlitEngine.kt:1612-1641`).
It skips a fingerprint already in `dispatching`, so an announce mid-send cannot
double-fly a batch (`:1637`; the claim itself is in `dispatchTo`, `:2610-2618`).
Candidates are the live row, the remembered route, then typed addresses
(`FlitRoute.candidates`, `FlitRoute.kt:40-41`), deduped. An answer is accepted
**only** when its register fingerprint equals the owed one
(`FlitRoute.accepts`, `:73-74`; engine gate at `FlitEngine.kt:1671-1674`) — a
reassigned address can never inherit a batch. The first accepted answer goes
through the ordinary `touchPeer` door; the flush's first-attempt probe then
resumes from the receiver's disk (`:1682-1687`). Relay is tried **only after**
every direct candidate fails (`:1689-1699`).

**Recovery recipe — carrier dies mid-transfer:** keep the owe (automatic);
wait for the hunter's next beat or any announce/keeper/sweep touch; the hunter
probes candidates in priority order; on a fingerprint match the row auto-flushes;
`/partial` re-learns the prefix; only the tail is sent; SHA-256 gates the landing.
A Wi‑Fi↔Bluetooth switch has no matching origin, so `partsBase` refuses the old
prefix and the file takes a clean full resend — hash-exact either way.

**Evidence.** CODE as cited; PURE: `FlitRouteTest` (`candidates come in priority
order`, `a route listed twice is probed once`, `the hunt stays calm`,
`the fingerprint is the whole accept rule`). DEVICE: 2026-11-15 hunt walk caught
the C-era defect and its redo showed hunt → remembered route → flush → resume
([milestone A](milestone-a.md#as-first-hardware-walk-caught-a-c-era-defect-2026-11-15));
2026-11-24 relay-kill walk below.

### 2.5 Relay death and blind-pairer refusal

The relay is a blind pairer: `RelayCore` matches `req <fp> [token]` with
`sub <fp> [token]`, gates with a constant-time token compare, never pairs a
request with a request, and retires a dead ticket with `withdraw`
(`protocol/.../relay/RelayCore.kt:15-20`, `:81-91`, `:109-145`). The receiver
holds a long-lived subscription, hands each paired pipe to the same
`ProtocolServer.serve` door, and re-subscribes with the keeper's calm backoff
(`FlitEngine.kt:1709-1721`). Within the pipe the protocol is unchanged — TLS,
register, prepare, upload, `/partial` all run end to end
([milestone E](milestone-e.md)).

Failure outcomes:

- **Relay killed mid-transfer** → the dial throws `TransferUnreachable`; the
  sender keeps its row; both ends re-subscribe; the next hunt re-pairs and
  resumes from the receiver's prefix. DEVICE: 2026-11-24 — 300 MiB shot cut by
  `kill -9` on the relay, `recv-resume … from 31866880 bytes`, exact killed
  prefix, hash-exact landing, no leftover part
  ([transport ladder](transport-bluetooth.md)).
- **Unpaired subscription** times out cleanly; **wrong token** is refused on
  the wire; **dead relay dial** surfaces `TransferUnreachable`, never a report.
  SIM/HARN: `RelayServerTest` (`a pair that never comes times out cleanly …`,
  `a wrong token is refused on the wire …`, `a relay dial through ProtocolClient
  reports unreachable, not a send report`, plus a real 3 MB TLS send and a
  carrier-death/resume through the pairer).
- **No store-and-forward** is a deliberate limit: an offline receiver's bytes
  wait on the sender's queue, and a certificate cannot be forged by a malicious
  relay (it only pairs and copies bytes).

---

## 3. Circle failures

### 3.1 File delivery statuses — the local-only conclusion table

A file drop is two separate things: a signed `{name, size, sha256}` announcement
in the event log and a real per-member `sendFiles` delivery from the sender's
private spool — **not** the send-later queue
([Circle](circle.md#file-delivery-as-built)). Status is a local record on the
sender's device; it is never gossiped.

| Outcome of `sendFiles` call | Stored status | Retry? | Spool |
| --- | --- | --- | --- |
| no route (`circleDial` returns null) / thrown carrier | `PENDING` | yes (~30 s worker, per-sha backoff) | kept |
| returned report with `declined` | `REFUSED` | no — terminal | kept until all current recipients terminal |
| returned report whose `failed` contains the name | `FAILED` | no — terminal in that pass | kept until all current recipients terminal |
| returned report whose `sent` contains the name | `SENT` | no — terminal | landing hash-gated |
| spool file no longer exists | record dropped | no | nothing |
| all current recipients terminal | — | no | spool deleted; backoff entry removed |

Source: `FlitEngine.kt:507-511` (terminal set = `SENT`, `REFUSED`, `FAILED`),
`:575-596` (status mapping), `:599-606` (spool delete + backoff), `:612-629`
(worker). The loop sends **only to current members** — a kicked or departed
fingerprint is skipped (`FlitCircleStore` removes it from `members`), and the
worker retries pending/failed rows only after their backoff expires.

**Precision note.** The doc text says "a calm ~30 s worker retries rows with a
pending or failed recipient" ([Circle](circle.md)).
In code the worker tick is 30 s, while the *per-delivery* backoff is
`minOf(60_000, 10_000 shl attempt)` → 20/40/60 s (`FlitEngine.kt:603-605`), and
`deliverCirclePending` skips already-terminal recipients. An all-terminal row
therefore gets one cleanup pass that deletes the spool, not an endless resend.

**Later joiners / no backfill.** Delivery targets are captured at post time. A
device that joins later folds the signed announcement and sees the card but
receives no old bytes; its card shows the neutral "file drop · open to view if it
arrived" line. Status is sender-local, so a recipient's card cannot claim bytes
are missing.

**Open file states** ([open-file doc](open-file-and-sharing-restore.md#circle-card--three-states)):
`Opening…` (disabled), `Landed here` + `Open file` (only when a local SHA-256
match exists), or no button (`Not here yet · no local copy to open`). A failed
open ends in a toast, not a crash. A `FileProvider` root for `Download/Flit/` and
a lifecycle-bound chooser launcher close the original crash path.

**Evidence.** PURE: `CircleHardeningTest` (`file event references only name size
and sha256 — never bytes token or local path`, `file body gate accepts only name
size sha256 and refuses any token or path field`). SIM/HARN:
`CircleHarnessTest` (`circle file lands hash-exact bytes and walks pending to
sent delivery status`, `circle delivery outcome maps a returned report but never
a throw` — the latter uses a deliberately dead port and checks the recipient
stays `PENDING`). DEVICE: 2026-11-25 — a fresh **35 B** drop (`open-check.txt`)
landed hash-exact on the phone (`c421969b…`), card showed "Landed here", tap
opened `ChooserActivity` with the process alive, back returned to the feed,
`am force-stop` + relaunch restored sharing from the persisted flag
([open-file doc](open-file-and-sharing-restore.md#device-evidence-2026-11-25-final-build)).
**One device drop, plus in-process harness evidence:** the only documented
on-device drop is the fresh **35 B** drop (`open-check.txt`, `c421969b…`) in
the final Open-file walk, which exercised the chooser path. The hash-exact
Circle file delivery is shown in-process by the harness with an **8192 B**
payload (`CircleHarnessTest.kt:409-467`), which checks the sha256 and the
`sent` status transition. The earlier `2034fa6` commit record claims an
**8 MiB** drop with matching sha256 and `sent=2`, but no 8 MiB drop is verified
on device here — `8 MiB` is the value of `TURBO_CHUNK_BYTES` — and §8 treats
that claim as "not verified".

### 3.2 Event log, replay, governance — what is dropped and what is kept

- **Order and dedup:** Lamport per author, deterministic total order
  `(lamport, authorFp, id)`; bounded seen-id set (4096) plus a 6 h replay window
  and 5 min clock skew (`CircleCore.kt:23-29`). The production order is
  `validShape → verify → evaluate → store`, so a forgery cannot reserve a
  legitimate id (`:327-359`).
- **Host gate:** wrong circle, unknown type, oversized body, wrong cert binding,
  a JOIN injected through SYNC, or a REKEY whose author is not OWNER/ADMIN on the
  pre-batch roster are skipped (`FlitCircleHost.kt:146-185`); the authority
  decision is `CircleAuthority.foldable`, applied before signature verification
  and id reservation. Every event is signature-verified and the requester's
  cert must bind to `memberFp`. A departed fingerprint is refused at the roster
  gate (`:147-151`) and a later SYNC cannot fetch new events. A signer who also
  submits a `leave` in the same batch is vetoed as a REKEY author in either fold
  order.
- **Full-log repair:** every SYNC/post/tick carries the bounded log; a lost
  one-shot is repaired by the next post or tick. Posts use per-peer watermarks
  and deltas; the calm tick deliberately ignores watermarks and re-offers the
  bounded full log (`FlitCircleSync.kt:103-126`, `:455-507`). A refused delta
  does not advance the watermark, so it is offered again.
- **Leave / kick / rekey:** `depart()` removes the roster entry and saturates the
  generation (`FlitCircleStore.kt:479-488`); the host mints one fresh random
  key and signs a `rekey` event (`:213-242`). A departure always forces that
  rotation, even when the batch carried an admitted REKEY, and the forced
  generation is placed above the greatest generation the batch was allowed to
  install. `applyRekey` no longer accepts a merely "known" signer: authority is
  `CircleAuthority.foldable` against the pre-batch roster, so membership, log
  authorship and a departed signer carry no key power, and a same-batch leaver
  is vetoed. The generation must still be non-negative and no older than the
  local one (`:386-398`). Earlier events already stored on a departed device
  **stay plaintext** — there is no content cipher to erase
  ([Circle](circle.md#threat-model-and-safety-rails)).
- **Vote-kick:** one latest vote per current member; a changed vote can block a
  kick before it lands; strict majority of current members decides
  (`:490-524`). Ties are displayed as ties.

**Evidence.** PURE: `CircleCoreTest`, `CircleHardeningTest`,
`FlitCircleHostTest` (`wrong circle … refusals`, `join requires the
invite`, `sync refuses outsiders`, `a signed certificate cannot claim another
member fingerprint`, `wrong circle unknown type oversized and replayed events
are skipped`, `leave removes the member bumps the generation and host rekeys`,
`admin kick rekeys but the owner cannot be kicked`, `member supplied rekey is
rejected`, `departed fingerprint cannot later sync`), `FlitCircleSyncTest`
(`a refused delta does not advance the watermark`, `calm sync re-offers the full
log after a delta ack`, `sync skips backed-off peers and repairs them on a later
tick`, `fan-out caps concurrent peer dials at four`). SIM/HARN:
`CircleHarnessTest` (`two nodes prove owner role appointment, admin kick, poll
re-vote, file drop and rekey`). DEVICE: join, inbound render, full leave
discarding the key
([Circle](circle.md#build-and-verification-record-2026-11-24)); tap-to-join with
the box's poll and two bot messages (`:302-308`).

### 3.3 Known Circle gaps

- **Outbound phone→host fan-out is test-evidenced only.** The 2026-11-24 device
  walk could not produce a clean peer-side confirmation because the demo bots'
  CLI state and their `serve` process shared identities. The behavioural
  fan-out tests pass with an injected carrier; the device re-walk is the final
  verification item. See
  [Circle](circle.md#known-limitations) and the 2026-11-25
  close (`:357-361`).
- Multi-member mesh, one Circle at a time, no content encryption, bearer invite,
  blind relay requiring a manual Known-device entry with `relayFor` — all listed
  in the same section.

### 3.4 Courier parcels — the store-and-forward conclusion table

A carrier holds opaque `parcel` events in a bounded `CarryState`. The bag and its
reducers are JVM-pure (`CourierCarryCore.kt`); the signed, recipient-encrypted
blob is `CourierEnvelope.kt`. The caller persists the encoded bag — `courierBag`
in the app; the CLI keeps `<id>.parcel` files in `courier-bag/` with local-only
rows in `courier.state` — so process death leaves the signed events on disk and
only the in-memory `seen` set is lost. Every refusal below is logged
by the caller; none is a silent fallback.

| Condition | Retries? | Concludes? | Keeps bytes? | Drops? | Evidence |
| --- | --- | --- | --- | --- | --- |
| `send --relay host:port --token T` to a receiver fingerprint | the pairer re-subscribes; the shell does not retry without a new command | a hash-exact landing on the paired receiver, HTTP 200 means accepted | the receiver's landing directory | nothing | CODE `SendTarget.relayFor`; PURE `RelaySendTargetTest`, `ShellSendFlowTest`; SIM-HARN two-process relay walk |
| `host --dir ...`, `host status`, `host stop` | no | a bounded child helper; stop destroys the child but sockets may stay bound | the shared directory | nothing | CODE `ShellDownloadFlow`, `HostRuntime`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| `ticket <code> [--all]` | no | a one-shot `list` or `get --all` behind explicit consent | downloaded files in the one-shot landing directory | the bearer token is never echoed | CODE `ShellDownloadFlow`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| Recipient certificate absent from log and roster | yes — a later roster answer | no — `seal` refuses and logs | events stay in the sender's own log | nothing | CODE `CourierEnvelope.seal`; PURE `CourierEnvelopeCryptoTest` |
| Extra parcel body key, blank `toFp`, or `envelope` over `MAX_ENVELOPE_CHARS` | no | `Invalid`; no id reserved | existing bag unchanged | incoming event | CODE `CourierCarryCore.validParcelBody`; PURE `CourierCarryCodecTest` |
| `decode` sees truncated, oversized or unknown-field envelope bytes | no | `decode` returns null | existing bag unchanged | malformed body | CODE `CourierEnvelope.decode`; PURE `CourierEnvelopeCodecTest` |
| Tampered `cipherB64`, `ivB64`, `keyWrapB64`, `alg`, `circleId`, `toFp` or `createdMs` | no | `verify` false | held bytes until explicit `ack` / `expire` | envelope on removal | CODE `CourierEnvelope.verify`; PURE `CourierEnvelopeCryptoTest` |
| `cert` digest is not `fromFp`, or cert differs from the `parcel` signer | no | `verify` false; no pin written | existing pin cache unchanged | envelope | CODE `CourierEnvelope.verify`; PURE `CourierEnvelopeCryptoTest` |
| `createdMs` older than the 24 h parcel TTL (`MAX_PARCEL_TTL_MS`) or more than 5 min ahead | no | `OutsideWindow` / `open` refused | existing bag unchanged | incoming event | CODE `CourierCarryCore.evaluate`, `CourierEnvelope.open`; PURE `CourierCarryDecisionTest`, `CourierEnvelopeCryptoTest` |
| `nowMs >= expiresMs` | no | `Expired`; `expire` removes and logs | existing bag unchanged | incoming or held parcel | CODE `CourierCarryCore.expire`; PURE `CourierCarryDecisionTest` |
| Envelope id already reserved by `evaluate` | no | `Duplicate` | first copy | incoming copy | CODE `CourierCarryCore.evaluate`; PURE `CourierCarryDecisionTest` |
| Bag at `MAX_PARCELS` | yes — Full reserves nothing, so a later offer can succeed | `Full` | all 256 held parcels | incoming offer | CODE `CourierCarryCore.evaluate`; PURE `CourierCarryDecisionTest` |
| Corrupt wrapped key or undecodable plaintext after decrypt | no — any re-offer is a carrier concern | `open` returns null and logs | envelope bytes remain for retry or explicit removal | parsed array only | CODE `CourierEnvelope.open`; PURE `CourierEnvelopeCryptoTest` |
| Event signature invalid after decrypt | no | event skipped by `CircleCore.verify` at fold time | envelope and the rest of the array | that event | CODE `CircleCore.verify`; PURE `CourierIntegrationTest` |
| Parcel pending until the addressee is met | yes — next encounter / handoff | no — Pending | parcel in bag until TTL | nothing | CODE `CourierCarryCore.select`, `CourierCarryCore.expire`; PURE `CourierCarryDecisionTest` |
| Addressee accepted the offer | no | Peer accepted the offer at `ack`; no remote proof of opening | nothing for those parcels | acknowledged parcels | CODE `CourierCarryCore.ack`; PURE `CourierCarryDecisionTest` |
| Carrier restarts before an ack | yes — persisted bag is re-offered | no — addressee dedups by id | persisted `CarryState` | in-memory-only state | CODE `CourierCarryCore.encode`/`decode`; PURE `CourierCarryCodecTest` |
| Corrupt `courier-bag/` or `courierBag` row | no | empty bounded state at decode | unrelated Circle state | corrupt row | CODE `CourierCarryCore.decode`; PURE `CourierCarryCodecTest` |

The rows above are CODE and PURE only.

### 3.5 Courier CLI carrier — the one-shot conclusion table

The 2026-11-30 CLI layer adds a `courier` command with five one-shot
subcommands: `drop`, `carry`, `receive`, `status` and `sweep`. Each invocation
loads `courier.state`, does one operation and saves it. `courier-bag/` is a
portable directory copied between machines by the operator; the CLI adds no
transport, route or header. Envelope bytes and parcel encoding are the
2026-11-27 layers, unchanged.

The conditions below come from the CLI carrier roadmap. Evidence labels are
CODE from `CourierCli.kt`, PURE from `CourierCliTest` and SIM-HARN from
`CourierCarrierHarnessTest`. No row claims DEVICE: the bag moved between
directories on one box, and the three-node courier walk is 2026-12-02. Here
`delivered` is a local `courier.state` row state reached after `open` and a
fold; it is not the app handoff outcome and asserts no remote end-to-end
landing.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| `--bag` path missing or unreadable | exit `2`, no state change | nothing moved | nothing | CODE `CourierCli.run` |
| Recipient cert fingerprint differs from `--to` | drop refused before seal | nothing written | nothing | CODE / PURE `CourierCliTest` |
| Bag at the courier-carry.md quota | drop refused, row not added | existing parcels kept | nothing | CODE `CourierCli.hasRoom`; PURE `CourierCarryDecisionTest` |
| Parcel past TTL at `sweep` | row `expired` | opened records in `courier-received/` | envelope and row on the next sweep | PURE `CourierCliTest`; SIM-HARN `CourierCarrierHarnessTest` |
| Parcel addressed to another fingerprint | stays `pending`, re-exported | envelope kept in `courier-bag/` | nothing | CODE / SIM-HARN `CourierCarrierHarnessTest` |
| `open` returns a refusal (forged or tampered envelope) | row `refused` | nothing in Circle state | envelope moved to `courier-rejected/`, payload dropped | SIM-HARN `CourierCarrierHarnessTest` |
| `open` throws (carrier / IO fault) | stays `pending`, retried | envelope kept | nothing | CODE / SIM-HARN `CourierCarrierHarnessTest` |
| Duplicate envelope id on `receive` | row `delivered`, no second fold | first folded event | duplicate event | SIM-HARN `CourierCarrierHarnessTest` |
| `courier.state` corrupt or short | decode as empty, report the count | bag files untouched | stale local rows only | CODE `CourierCli.decodeRows` |
| Envelope file vanished between `status` and `receive` | silently skipped, row stays `pending` | remaining envelopes | nothing | CODE `CourierCli.run` |

### 3.6 Courier app layer — sync worker and file-card states

The 2026-12-01 app layer drives the unchanged envelope and carry primitives
from `FlitEngine` and `FlitCircleSync`, and projects the local outcome onto the
existing file card. It adds no route, header or DTO field. `circleCourierDrop`
seals events for an absent member and posts one `PARCEL` event;
`FlitCircleSync.fresh()` gates the body and signature, then `courierReceive`
persists the accepted events and `foldParcel` calls `CourierCarryCore.evaluate`
for the window/TTL/quota/duplicate decisions; the folded state is persisted on
the path `FlitCircleSync.fresh() → persistEvents() → FlitCircleStore.upsert` —
there is no `merge` step. `fanout`/`sync` re-offer `select`ed events and `ack`
only on an OK answer. The encoded bag
lives in the additive `FlitCircleStore.CircleState.courierBag` field (blank on
older rows), written only under the `FlitCircleStore.update` lock.
`FlitEngine.courierHandoffs` is a process-local map keyed by file SHA-256 with
`waiting`, `handed` and `failed`; it is never signed, persisted or put in a
`CircleRequest`. `CourierCardUi.kt` is Android-free and renders one carry line
per SHA from that map; it never parses a `parcel` body or holds envelope text.
An OK answer to `fanout`/`sync` proves only that the peer accepted the offer:
`handed` is that local outcome, never a claim that the addressee opened the
parcel. No remote proof of an end-to-end landing is available at this layer.

| Condition | Retries? | Concludes? | Keeps bytes? | Drops? | Evidence |
| --- | --- | --- | --- | --- | --- |
| `send --relay host:port --token T` to a receiver fingerprint | the pairer re-subscribes; the shell does not retry without a new command | a hash-exact landing on the paired receiver, HTTP 200 means accepted | the receiver's landing directory | nothing | CODE `SendTarget.relayFor`; PURE `RelaySendTargetTest`, `ShellSendFlowTest`; SIM-HARN two-process relay walk |
| `host --dir ...`, `host status`, `host stop` | no | a bounded child helper; stop destroys the child but sockets may stay bound | the shared directory | nothing | CODE `ShellDownloadFlow`, `HostRuntime`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| `ticket <code> [--all]` | no | a one-shot `list` or `get --all` behind explicit consent | downloaded files in the one-shot landing directory | the bearer token is never echoed | CODE `ShellDownloadFlow`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| Recipient cert absent from the signed log and the host roster | yes — a later roster answer | no — drop refused, no `parcel` posted | source events stay in the sender's own log | nothing | CODE `FlitEngine.circleCourierDrop` |
| `parcel` body with extra keys, blank/oversized `toFp`, or `envelope` over `MAX_ENVELOPE_CHARS` | no | rejected by `circleBodyValid` before `evaluate` | bag unchanged | incoming event | CODE `FlitCircleSync.circleBodyValid/fresh`; PURE `FlitCircleSyncTest` |
| Parcel signature or cert binding fails in `fresh()` | no | refused by `CircleCore.verify` before `evaluate` | bag unchanged | incoming event | CODE `FlitCircleSync.fresh`; PURE `CourierEnvelopeCryptoTest`, `CourierIntegrationTest` |
| Parcel outside the replay window or past TTL | no | `OutsideWindow` / `Expired`; no bag fold | bag unchanged until the `COURIER_TICK_MS` sweep runs `CourierCarryCore.expire` | incoming or expired parcel | CODE `FlitCircleSync.foldParcel` via `CourierCarryCore.evaluate`, `FlitEngine` sweep; PURE `CourierCarryDecisionTest`, `CourierEnvelopeCryptoTest` |
| Duplicate envelope id | no | `Duplicate`; no second fold | held copy stays | repeat copy | CODE `FlitCircleSync.foldParcel` via `CourierCarryCore.evaluate`; PURE `CourierCarryDecisionTest`, `CourierIntegrationTest` |
| Bag at `MAX_PARCELS` | yes — `Full` reserves nothing, a later offer can succeed | `Full`; no id reserved | all 256 held parcels | incoming offer | CODE `FlitCircleSync.foldParcel` via `CourierCarryCore.evaluate`; PURE `CourierCarryDecisionTest` |
| Addressee not met on a fanout/sync pass | yes — next encounter re-offers via `CourierCarryCore.select` | no — held | bag and signed event stay | nothing | CODE `FlitCircleSync.fanout/sync`; PURE `CourierCarryDecisionTest` |
| Handoff answered OK — peer accepted the offer | no | `CourierCarryCore.ack` removes offered ids; outcome `handed` means accepted, not opened | recipient's copy is local and unobserved here | acknowledged bag rows | CODE `FlitCircleSync` OK path, `FlitEngine.courierHandoffs`; PURE `CourierCarryDecisionTest`, `CourierIntegrationTest` |
| Handoff refused or carrier throws | yes — the parcel is re-offered on a later pass | outcome `failed`; no `ack` | bag stays with the courier | nothing | CODE `FlitCircleSync`, `FlitEngine.courierHandoffs` |
| `CourierEnvelope.open` fails at the addressee (expired, wrong `toFp`, bad wrapped key) | yes — held until the core sweep | no events folded; no handoff entry or carry line | bag row stays for expiry | parsed parcel only | CODE `FlitEngine` open path; PURE `CourierEnvelopeCryptoTest`, `CourierIntegrationTest` |
| `courierBag` row corrupt, or absent on an older row | no | decodes as an empty bag with a log line | unrelated Circle state stays | corrupt row | CODE `FlitCircleStore.decode`; PURE `FlitCircleStoreTest` |
| Bag write interleaved with a sync `upsert` | no | atomic decode → fold → encode → persist under `ioLock` | events, roster and deliveries intact | nothing | CODE `FlitCircleStore.update`; PURE `FlitCircleStoreTest` |
| New outcome with no log change | no | `refreshCircle()` includes `courierHandoffs` in the content-diff signature | local map only — never persisted or signed | nothing | CODE `FlitEngine.refreshCircle/courierHandoffs` |
| `parcel` event reaches the feed | no | `computeFeedData` filters it before body parse and tally | signed event stays in the log | feed row only — no `parcel` card or raw Base64 | CODE `CircleUi.computeFeedData` |
| Handoff with blank SHA-256, or blank/unknown outcome | no | `courierLine` returns null; `carryOutcome` reads `WAITING` | map entry ignored; bytes untouched | nothing | CODE `CourierCardUi.courierLine/carryOutcome`; PURE `CourierCardUiTest` |
| `handed` outcome read on a non-courier device | no | third-member line, never `Handed off to …` | bytes untouched | nothing | CODE `CourierCardUi.courierLine`; PURE `CourierCardUiTest` |
| Alias over `MAX_ALIAS_CHARS`, or envelope-like text in a handoff | no | bounded alias / `fp.take(8)`; no `name`, `size`, `fromFp` or envelope text in the line | bytes untouched | nothing | CODE `CourierCardUi.aliasOf/courierLine`; PURE `CourierCardUiTest` |
| Open affordance alongside a carry line | no | `openAffordance` from the landed set and `openingSha256`; a matching non-blank `openingSha256` (`RESOLVING`) wins over a landed hash; blank/unmatched SHA → `ABSENT` | landed copy stays available | nothing | CODE `CourierCardUi.openAffordance`, `CircleUi.FileCard`; PURE `CourierCardUiTest` |
| Two handoff entries for one SHA-256 | no | map keyed by SHA keeps one entry; one carry line | no bytes change | duplicate projection entry | CODE `FlitEngine.courierHandoffs`; PURE `CourierCardUiTest` |
| `courierHandoffs` absent (old caller or flow not yet published) | no | empty-map default; no carry lines | parcel bytes untouched | nothing | CODE `CircleUi.CircleScreen`, `MainActivity`; PURE `CourierCardUiTest` |
| Circle left | no | log and local handoff map cleared | own sealed copies deleted; History files stay | local carry state | CODE `FlitEngine` leave path; PURE (state reset) |

The rows above are CODE and PURE only. No app courier row claims DEVICE or
SIM-HARN evidence; the 2026-12-02 three-node walk is not part of this layer.

### 3.7 QR parcel frames — the air-gap conclusion table

The 2026-12-03 Protocol layer carries one signed, recipient-addressed payload
as an ordered list of opaque UTF-8 QR frame strings. `ParcelCodec` in
`protocol/.../parcel/` is JVM-pure: no camera, Android, socket, clock or file
write, and no second crypto path — it calls `CourierEnvelope.seal` / `open`.
Frozen constants: `FRAME_MAGIC = "FLITPARCEL1"`, `MAX_FRAMES = 64`,
`MAX_CHUNK_BYTES = 512`, `MAX_AIR_GAP_PARCEL_BYTES = 131072`, CRC32 per frame.
The app renders at EC `M` with margin `2`; that is a display choice and changes
no frame field, CRC or digest.

The exact API is:

```
object ParcelCodec {
  data class FrameDescriptor(val parcelId: String, val seq: Int, val count: Int,
                             val totalBytes: Int, val crc: Long)
  fun parse(frame: String): FrameDescriptor?
  fun encodeParcel(payload: ByteArray, parcelId: String, recipientFp: String,
                   recipientCert: X509Certificate, signerFp: String,
                   identity: TlsIdentity): List<String>
  fun complete(frames: List<String>, recipientFp: String,
               identity: TlsIdentity): ParcelPayload?
  data class ParcelPayload(val parcelId: String, val recipientFp: String,
                           val signerFp: String, val sha256: String,
                           val bytes: ByteArray)
}
```

`parse` rebuilds the canonical bytes from the parsed fields and compares the
CRC, so a changed byte in any field is caught, not just the chunk. `complete`
checks frames, CRC, sequence, count, digest and recipient before it decrypts
through `CourierEnvelope.open`, and returns `ParcelPayload` only for a complete,
verified, correctly addressed set. `MAX_AIR_GAP_PARCEL_BYTES` is the frame-layer
cap, named apart from `CourierEnvelope.MAX_ENVELOPE_CHARS`; the app display cap
and the wire `MAX_FRAMES` are both 64.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| One frame of a sequence never captured | `complete` returns `null`: every `seq` in `1..count` is required | accepted frames held by caller; no bytes released | nothing | CODE `ParcelCodec.complete` (sequence/count gate); PURE missing-`seq` case |
| Count disagrees with `total`/`sz`, or `seq`/`count` outside `1..MAX_FRAMES` | `parse` returns `null`; nothing routed | nothing added | the offending frame | CODE `ParcelCodec.parse`; PURE cap cases |
| Single-bit change in any canonical field | CRC mismatch, `parse` returns `null` | frames already accepted for that `parcelId` | the corrupted frame | CODE `ParcelCodec.parse` (CRC32 over canonical bytes with `crc` excluded); PURE bit-flip-per-field case |
| Truncated or skewed string decodes to junk | `parse` returns `null`; nothing routed | nothing added | the bad string | CODE `ParcelCodec.parse` (length/base64/shape gates); PURE mutated-string case |
| Same frame captured twice | duplicate ignored; first copy wins | first copy of the chunk | the repeat | CODE `ParcelCodec.complete` (one frame per `(parcelId, seq)`); PURE duplicate case |
| Same `parcelId` with conflicting `count`/`total`/`crc` or bytes at one `seq` | conflict refused; first descriptor stays authoritative | first-seen frames | the conflicting frame | CODE `ParcelCodec.complete`; PURE conflict case |
| All `seq` present but whole-parcel digest differs | `complete` returns `null`; no bytes released | complete chunk set held by caller | nothing | CODE `ParcelCodec.complete` (digest gate); PURE re-CRC'd bad chunk |
| Envelope signature fails or cert no longer binds to the signer | `complete` returns `null`; no `ParcelPayload` | frames held by caller | opened bytes | CODE `CourierEnvelope.verify:215-225`; PURE forged-sig case |
| Opened parcel names another `recipientFp` | `complete` returns `null`; no output written | frames held by caller | opened bytes | CODE `ParcelCodec.complete` (recipient gate before `CourierEnvelope.open`), `CourierEnvelope.open:237`; PURE wrong-identity case |

The rows above are CODE and PURE only. No row claims DEVICE, SIM-HARN or a
camera walk: rendering, capture and the end-to-end air-gap walk are later layers
and are recorded as not verified here.

### 3.8 QR parcel CLI — the one-shot conclusion table

The 2026-12-04 CLI layer adds `parcel encode` and `parcel decode` at the harness
seam. Both commands are one-shot and offline: no socket, route, `Link`, pin
lookup or self-addressed fallback. `--cert PATH` holds the recipient's Base64
DER certificate for one encode invocation; the object is parsed with
`CertificateFactory`, bound to `--to` by `TlsIdentity.fingerprintOf`
(normalised), and handed to `ParcelCodec` directly. Decode keeps the frame
strings opaque and calls `ParcelCodec.complete` with the local fingerprint and
identity, then writes `ParcelPayload.bytes` to `--out` only on success. No file
name travels in a frame; the operator names the output
and the CLI reports signer, recipient, SHA-256 and byte count. Encode refuses a
payload above `ParcelCodec.MAX_AIR_GAP_PAYLOAD_BYTES` (5120 bytes) before
rendering; the larger 128 KiB `MAX_AIR_GAP_PARCEL_BYTES` is a defensive wire
cap, not the payload limit. Every frame is decoded back to a string before any
PNG is staged, with whole-set escalation through 768, 1024 and 1536 px. Exit
codes are `2` for bad arguments, an oversized payload, an unreadable
certificate or a missing dir/out, `3` for a verification failure, and `0` for
success.

The exact CLI API is:

```
object ParcelCli {
  data class EncodeResult(val dir: Path, val frames: Int, val sealedChars: Int,
                          val sha256: String)
  data class DecodeResult(val out: Path, val bytes: Int, val sha256: String,
                          val signerFp: String, val recipientFp: String)
  internal fun parcelEncode(args: ParsedArgs): EncodeResult
  internal fun parcelDecode(args: ParsedArgs): DecodeResult
  fun usage(): String
  fun run(args: ParsedArgs): Int
}
```

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| `--cert` missing or unreadable, not Base64 DER, or its `TlsIdentity.fingerprintOf` differs from `--to` | exit `2`; refuse before any PNG is rendered — no pin lookup and no self-addressed fallback | source file; any pre-existing frames in `--dir` | nothing; the certificate is held in memory for this invocation | CODE `ParcelCli.parcelEncode` cert gate; PURE `ParcelCliTest` (cert gate) |
| A `frame-*.png` is absent, or its QR does not decode | `complete` requires every `seq` in `1..count`; verification failure, exit `3`, no output file | all remaining frames on disk | assembled bytes in memory | CODE `ParcelCli.parcelDecode` + `ParcelCodec.complete` sequence gate; PURE missing-`seq` codec case; SIM-HARN `ParcelCliHarnessTest` (one frame removed) |
| Decode with an identity other than the addressed recipient: `complete(frames, identity.fingerprint, identity)` returns null, or the returned `ParcelPayload.recipientFp` is not the local fingerprint | exit `3`; no output file; signer and recipient fingerprints printed | frames unchanged | opened bytes | CODE `ParcelCli.parcelDecode` recipient gate + `ParcelCodec.complete`; PURE wrong-identity codec case; SIM-HARN `ParcelCliHarnessTest` (two temp homes, wrong recipient) |
| `--out` missing, already present, or its parent cannot be written | exit `2`; refuse before writing; frames untouched | existing output file and every frame in `--dir` | nothing | CODE `ParcelCli.run` / `parcelDecode` argument gate; PURE `ParcelCliTest` (flag cases) |
| Payload empty or above `ParcelCodec.MAX_AIR_GAP_PAYLOAD_BYTES` (5120) | exit `2` before any rendering; no PNG staged | source file untouched | nothing | CODE `ParcelCli.parcelEncode` cap gate; PURE `ParcelCliTest` (one byte over the cap) |
| A dense frame fails its own QR round-trip | whole frame set escalated 768 → 1024 → 1536 px; frame strings stay byte-identical | source file and accepted frames in memory | nothing staged until every frame round-trips | CODE `ParcelCli.renderFrames` |
| A frame still fails at 1536 px | exit `2`; nothing further written | source file untouched | no PNG written | CODE `ParcelCli.renderFrames` final refusal |

The rows above are CODE from the frozen CLI API and the adapter at the harness
seam, PURE from the inherited codec tests and the flag/cert-gate tests, and
SIM-HARN from the two harness test classes named in the roadmap. No row claims
DEVICE: rendering, capture and the air-gap walk are a later layer dated
2026-12-08 and are not verified here. Test totals are recorded in TESTING.md,
not in this table.

### 3.9 QR parcel app — camera, decode and out-of-cap states

The 2026-12-07 app layer wraps the 2026-12-03 frame codec and the 2026-12-04
CLI in two surfaces: `ParcelShowCard` renders the opaque frame strings returned
by `ParcelCodec.encodeParcel`, and `ParcelScanCard` folds camera or pasted
frames into `ParcelScanState` and hands the verified `ParcelPayload.bytes` to
the existing inbound path. It adds no frame grammar, no crypto path and no
route. `ParcelScanState` is Android-free: it holds opaque frame strings, parses
them with `ParcelCodec.parse`, dedups by `(parcelId, seq)` and closes through
`ParcelCodec.complete(frames, recipientFp, identity)`. The receiving identity's
fingerprint is the recipient gate and the identity supplies the private key for
the codec's `CourierEnvelope.open` call. Frame text is opaque to the UI: it
reads only `parcelId`, `seq` and `count` from the descriptor for gating and
progress, never the payload bytes, CRC or magic. No file name travels in a
frame; the save name is chosen locally.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| Camera permission denied or still in flight | Paste path stays available; no analyzer is bound and no frame is captured | nothing kept | no file written | CODE `QrUi.QrScanCard:196-209`, `:211-247` (the CAMERA ask and paste fallback reused by `ParcelUi`); PURE paste-parser case in `ParcelScanStateTest` |
| `Qr.decodeYPlane` returns null on a skewed or noisy camera frame | Ignore that frame; the analyzer stays bound and the next frame is tried | previously accepted frames kept | the undecodable frame | CODE `QrUi.CameraQrView:274-307`, `Qr.decodeGray:219-229`; PURE `FlitQrTest` noise case |
| Impossible Y-plane geometry — row/pixel stride shorter than the row stencil, or a short buffer | `decodeYPlane` rejects before decoding; the analyzer's catch leaves scanning running | previously accepted frames kept | the malformed frame | CODE `Qr.decodeYPlane:195-206`, `QrUi.CameraQrView:303-307` |
| Duplicate `(parcelId, seq)` in one scan | Ignore the repeat; the first copy stays authoritative | first copy of the chunk | the duplicate | CODE `ParcelScanState.add` (dedup), `ParcelCodec.complete:203-209`; PURE `ParcelScanStateTest` duplicate case |
| A frame with another `parcelId` arrives mid-scan | Ignore the foreign frame; the current assembly is not replaced | current assembly kept | the foreign frame | CODE `ParcelScanState.add`; PURE `ParcelScanStateTest` mixed-id case |
| `ParcelCodec.parse` returns null — bad magic, version, field shape, CRC, count/size/total disagreement, or out-of-range `seq`/`count` | Ignore the frame; nothing is routed to the assembly | current assembly kept | the offending frame | CODE `ParcelCodec.parse:111-114`, `ParcelCodec.parseFull:242-281`; PURE `ParcelCodecTest`, `ParcelCodecTamperTest` cap and tamper cases |
| A frame pushes the accepted set past `MAX_PARCEL_FRAMES` (64) | Refuse the frame; progress stays at the cap | the 64 accepted frames | the excess frame | CODE `ParcelScanState.add` (cap), `ParcelCodec.MAX_FRAMES:50`; PURE `ParcelScanStateTest` over-cap case |
| Scan dialog closed before every `seq` in `1..count` is present | Conclude incomplete; in-memory frames are dropped and nothing is durable | nothing durable | all in-memory frames | CODE `ParcelScanState` per-dialog lifetime; PURE `ParcelScanStateTest` missing-`seq` case |
| `ParcelCodec.complete` returns null — CRC, digest, signature, cert binding or recipient mismatch | Conclude not from the claimed signer; log the line; no bytes released | frames held for the dialog only, nothing durable | frames and payload on close | CODE `ParcelCodec.complete:183-239`, `CourierEnvelope.verify:215-225`; PURE `ParcelScanStateTest` complete-null case |
| Complete verified payload | Hand `ParcelPayload.bytes` to the inbound callback exactly once; a second `complete()` returns null | landed file or feed row survives | transient frames | CODE `ParcelScanState.complete` (once), `ParcelCodec.complete:232-238`; PURE `ParcelScanStateTest` in-order and double-complete cases |

The rows above are CODE from the frozen seams (`ParcelUi`, `ParcelScanState`,
`Qr`, `ParcelCodec`) and PURE from the JVM-only app and protocol tests. No row
claims DEVICE: a live-camera capture and the two-phone air-gap walk are dated
2026-12-08 and are not claimed here. Test totals are recorded in TESTING.md,
not in this table.

### 3.10 Per-drop content keys — the pure conclusion table

The 2026-12-09 Protocol layer ([per-drop-keys.md](roadmap/per-drop-keys.md))
adds `DropKeyCore`, a JVM-pure object under `protocol/.../circle/`. It mints one
fresh 32-byte key and 12-byte IV per file drop, wraps the key to current
members' certificates with RSA-OAEP/SHA-256, seals the bytes with AES-256-GCM
emitting `IV || ciphertext || tag`, and publishes one wrapped entry per member
in the signed `file` body. The exact API is:

```
object DropKeyCore {
  const val KEY_BYTES = 32, IV_BYTES = 12, TAG_BYTES = 16
  const val MAX_WRAPS = 32, MAX_WRAPPED_CHARS = 512
  const val DOMAIN = "FLITDROP1"
  data class Key(val bytes: ByteArray, val iv: ByteArray)
  data class KeyedFile(val name: String, val size: Long, val sha256: String,
                       val keyGen: Int, val cipherSha: String, val iv: String,
                       val wraps: Map<String, String>)
  fun mint(): Key
  fun wrap(key: ByteArray, recipients: Map<String, X509Certificate>): Map<String, String>
  fun unwrap(wrapped: Map<String, String>, identity: TlsIdentity): ByteArray?
  fun seal(key: Key, plaintext: ByteArray): ByteArray   // IV || ciphertext || tag
  fun open(key: ByteArray, sealed: ByteArray): ByteArray?
  fun keyedFileBody(v: KeyedFile): String
  fun parseFileKeyBody(body: String): KeyedFile?
  fun keyId(dropId: String, keyGen: Int): String = "$dropId:$keyGen"
}
```

AAD is `field("FLITDROP1")` under the `CircleCore.canonical` 4-byte big-endian
UTF-8 field rule. `CircleCore.validFileBody` accepts exactly the legacy
`{name,size,sha256}` set or the keyed `{name,size,sha256,keyGen,cipherSha,iv,wraps}`
set; every other key set is refused. `TlsIdentity` gains one additive instance
method `decryptOaepSha256(cipher: ByteArray): ByteArray?`, backed by the
existing private key, null on any failure, with no pin writes; `unwrap` calls
it and no other method here reads or writes the pin map. The protocol core
holds no key cache, no sealed bytes and no drop state and persists no plaintext
key.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| No usable certificate for a member at wrap time | That fingerprint gets no `wraps` entry; no group-key fallback and no escrow | Source bytes stay with the caller | That member's wrapped key | CODE `DropKeyCore.wrap`; PURE `DropKeyCryptoTest` (wrap omits the fingerprint with no pinned cert) |
| No wrap for the reader, or `unwrap` under the wrong identity | `unwrap` returns null; no plaintext is released and no pin is written | The caller's sealed bytes stay; the core holds none | No plaintext | CODE `DropKeyCore.unwrap`, `TlsIdentity.decryptOaepSha256`; PURE `DropKeyCryptoTest` (wrong identity and absent fingerprint return null, pin map unchanged) |
| Roster above `MAX_WRAPS = 32` | `wrap` refuses the whole map; it is never silently trimmed and no event is minted | Source bytes stay with the caller | The over-cap map; nothing published | CODE `DropKeyCore.wrap` (`MAX_WRAPS`); PURE `DropKeyCryptoTest` (a map larger than 32 is refused, not trimmed) |
| Wrapped value over `MAX_WRAPPED_CHARS = 512`, or body over `MAX_BODY_CHARS` (16 KiB) | Gate false; `parseFileKeyBody` null; no event minted | The caller keeps the bytes | The over-cap body | CODE `CircleCore.validFileBody`, `DropKeyCore.parseFileKeyBody`; PURE `DropKeyBodyTest` |
| Partial, extra or mistyped keyed body — string `size`, non-positive `keyGen`, `iv` not decoding to 12 bytes, blank or lowercase fingerprint | `validFileBody` false; no event minted or folded | The caller keeps the bytes | The malformed body | CODE `CircleCore.validFileBody`; PURE `DropKeyBodyTest` (exact key sets and value types) |
| Malformed Base64 or bad OAEP padding in a wrap | `decryptOaepSha256` returns null and `unwrap` returns null; no exception reaches the caller and no pin is written | The caller's sealed bytes stay | The malformed wrap; no plaintext | CODE `TlsIdentity.decryptOaepSha256`, `DropKeyCore.unwrap`; PURE `DropKeyCryptoTest` (junk strings return null) |
| Modified `wraps`, `iv` or `cipherSha` on the signed event | `CircleCore.verify` fails before any unwrap; the event is skipped | Event log unchanged | The modified event | CODE `CircleCore.verify`, `CircleCore.canonical`; PURE `DropKeyBodyTest` (signed body then tampered copy) |
| Flipped IV, ciphertext or tag byte, a different key, or a changed `FLITDROP1` AAD | GCM authentication fails; `open` returns null; no plaintext | The caller's sealed bytes stay; the core holds none | The plaintext | CODE `DropKeyCore.open`; PURE `DropKeyCryptoTest` (one-byte flips, wrong key, AAD change) |
| Plaintext digest differs from the announced `sha256` | Drop refused before content is shown; the announced plaintext digest is inside the signed body | The caller's sealed bytes and signed body stay | The substituted plaintext | CODE `CircleCore.canonical` (plaintext `sha256` signed in the body); PURE `DropKeyCryptoTest` (digest gate refuses a rebuilt drop) |
| Duplicate or out-of-window `file` id | `evaluate` returns `Duplicate` / `OutsideWindow`; the drop is not re-accepted | Unchanged | The replayed event | CODE `CircleCore.evaluate`; PURE `DropKeyCoreTest` (injected clock) |
| Departure, group `rekey`, or a `keyGen` bump on another drop | Old drop bodies unchanged; no wrap backfill and no remote revocation | Old drops and wraps stay | Nothing | CODE `CircleCore.canonical`/`verify` (body binding is generation-independent); PURE `DropKeyCoreTest` (fold a `rekey`, old bodies unchanged) |

The rows above are CODE and PURE only. No row claims DEVICE or SIM/HARN: this
layer adds no endpoint, carrier, camera or app state. App and CLI parity,
harness walks and any keyed-drop device observation belong to later layers and
yield no claim here.

### 3.11 Per-drop parity in app and CLI — the four refusal conclusions

The 2026-12-10 Integration layer
([per-drop-parity.md](roadmap/per-drop-parity.md)) binds the 2026-12-09 pure
core to the app's Circle drop path and the CLI's `circle file` path. Both
surfaces mint one fresh `DropKeyCore.Key`, wrap it to the current members'
uppercase fingerprints, seal the cache copy at `<spool>.flitdrop` with AES-GCM,
announce the keyed `file` body through the existing signed `/circle/sync` post,
and push the sealed bytes with `sendFiles`. The receiver unwraps with its own
identity, opens the sealed bytes, checks the plaintext digest announced in the
signed body, and lands the plaintext through the normal received-file path.
Legacy three-key `file` bodies stay plaintext and keep their existing statuses.
The exact keyed body and the seams used below are:

```
{"name":"...","size":N,"sha256":"<plaintext sha>","keyGen":1,
 "cipherSha":"<sha256 of sealed bytes>","iv":"<base64 12 bytes>",
 "wraps":{"<UPPERCASE FP>":"<base64 wrapped key>"}}

CircleCore.KEYED_FILE_BODY_KEYS = {name, size, sha256, keyGen, cipherSha, iv, wraps}
FlitCircleSync.postFile(body: String)             // legacy postFile(name, size, sha) kept
FlitCircleStore.CircleDelivery.NO_KEY = "no-key"  // additive cipherSha, wrappedFor
Harness.circleFileAnnouncement(...)               // keyed overload; legacy builder kept
DropKeyCore.MAX_WRAPS = 32, MAX_WRAPPED_CHARS = 512, DOMAIN = "FLITDROP1"
```

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| No usable recipient cert at post time | Both surfaces refuse before any event or sealed push: the app logs `circle drop: no recipient key material — not posted`, the CLI prints `!! no recipient key material — nothing posted`; no `file` event is minted | Source spool kept | Sealed copy if one was made | CODE `FlitEngine.circlePostFile`, `Harness circle file` cert gate, `DropKeyCore.wrap`; PURE `DropParityTest`, `DropKeyCoreTest` |
| Roster above `MAX_WRAPS = 32`, or a wrapped value above `MAX_WRAPPED_CHARS = 512` | `wrap` refuses the whole map rather than trimming it; the app logs `circle drop: N recipients exceeds key wrap cap`, the CLI prints the cap refusal and posts nothing; `validFileBody` is false so no body is signed | Source spool / caller's bytes kept | Over-cap map or over-cap body | CODE `DropKeyCore.wrap`, `CircleCore.validFileBody`, `FlitCircleSync.circleBodyValid`; PURE `DropParityTest`, `DropKeyBodyTest`, `DropKeyCoreTest` |
| Fingerprint absent from `wraps`, or `unwrap` under the wrong identity | `unwrap` returns null; no plaintext and no ledger entry. The app marks that recipient `NO_KEY` (terminal) and logs `circle drop: cannot open <name> (no wrap)`; the CLI prints `drop-refused <name>: no wrap` | Landed ciphertext until cleanup; caller's source bytes stay | Ciphertext temp; no plaintext | CODE `DropKeyCore.unwrap`, `FlitCircleStore.CircleDelivery.NO_KEY`, `FlitEngine.onUploadFinish`, `ConsoleDelegate.onUploadFinish`; PURE `DropParityTest`, `FlitEngineTest`, `DropKeyCryptoTest` |
| GCM tag failure or plaintext digest mismatch | `open` returns null, or the opened plaintext `sha256` differs from the one signed in the body: the drop is refused with no ledger entry; the app logs `circle drop: cannot open <name> (<reason>)`, the CLI prints `drop-refused <name>: open failed` | Nothing released to the received-file path | Landed ciphertext and its temp | CODE `DropKeyCore.open`, `CircleCore.canonical` (binds `cipherSha`, plaintext `sha256`, `iv` and `wraps`), receive-side plaintext digest gate; PURE `DropParityTest`, `FlitEngineTest`, `DropKeyCryptoTest` |

Two digest gates apply in order: the `sendFiles` landing gate checks the sealed
digest against the announced `cipherSha`; the receive seam then checks the
opened plaintext against the announced `sha256`. A modified `wraps`, `iv` or
`cipherSha` on a signed event is skipped earlier at `CircleCore.verify`
(§3.10), before any unwrap or open. No plaintext content key is persisted:
`FlitCircleStore` holds only `cipherSha` and `wrappedFor`, and a restart rebuilds
the in-memory index from the bounded folded event log.

The rows above are CODE and PURE only. No row claims DEVICE or SIM/HARN: no
harness walk, camera capture or phone observation is attached to this layer,
and the 2026-12-17 full-feature walk is not claimed here.

### 3.12 Delivery receipts — the protocol conclusion table

The 2026-12-11 Protocol layer
([delivery-receipts.md](roadmap/delivery-receipts.md)) adds one signed Circle
verb, one body gate and one pure roll-up. A receipt is an ordinary
`CircleEvent` in which one member acknowledges that a named file drop landed on
that member's device; it proves local landing, not global delivery, and no peer
may read it as a claim about another member's copy. The exact additive API is:

```
CircleEvent.RECEIPT = "receipt"                       // eleventh verb in TYPES
CircleCore.RECEIPT_BODY_KEYS = setOf("dropId","sha256","keyId")
CircleCore.validReceiptBody(body: String): Boolean    // closed keys, non-blank bounded strings
CircleCore.receiptAuthors(events, dropId, sha256, members): Set<String>
```

`validReceiptBody` parses with `WireJson.json`, requires `obj.keys ==
RECEIPT_BODY_KEYS` and three non-blank string values within
`MAX_FIELD_CHARS` (256); `keyId` is provenance only and there is no `landedMs`
field — `createdMs` stays the acknowledgement time. `receiptAuthors` filters by
exact `dropId`/`sha256`, the normalized current-member set and `verify`, and
returns one author per member chosen by `CircleCore.ORDER`. Canonical bytes
(`FLITCIRCLE1`), signature, dedup and the 6 h / 5 min / 4096 replay rules are
unchanged; the protocol module holds no durable receipt state and adds no
route, header or DTO field. A receipt is an event, not a gossiped
`CircleDelivery` status.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| Malformed receipt body — a missing key, an extra key (including `landedMs`), a non-string value, a blank value or a value over `MAX_FIELD_CHARS` | `validReceiptBody` false; `receiptAuthors` ignores the event — never signed, folded or counted | yes — the acknowledged drop bytes are untouched | the malformed body | CODE `CircleCore.validReceiptBody:439-450`, `receiptAuthors:315-334`; PURE `ReceiptBodyTest` |
| Signer is not in the supplied current-member set (departed or outsider fingerprint) | ignored by `receiptAuthors` — the same normalized member gate as `CircleCore.tally`; the author contributes no acknowledgement | yes | the non-member receipt from the tally | CODE `CircleCore.receiptAuthors:321-325`, `normalized:518-519`; PURE `ReceiptTallyTest` |
| Forged signature — bad or blank `sig`, or a cert whose SHA-256 DER fingerprint is not `authorFp` | `verify` false; no pin is written and `receiptAuthors` does not count the receipt | yes | the forged receipt | CODE `CircleCore.verify:180-195`, `receiptAuthors:330`; PURE `ReceiptCanonicalTest` |
| Duplicate acknowledgement — two receipts from one author for the same `(dropId, sha256)`, or the same id seen again | at most one vote per member: the greatest-by-`ORDER` receipt wins (latest wins, independent of arrival order); a repeated id returns `Decision.Duplicate` and does not reserve the id again | yes | the losing or replay copy from the tally | CODE `CircleCore.receiptAuthors:322-333`, `order:203-213`, `evaluate:467-482`; PURE `ReceiptTallyTest`, `ReceiptCanonicalTest` |

The rows above are CODE and PURE only. No row claims DEVICE or SIM/HARN:
receipts add no endpoint, carrier, camera or app state on this date. App
minting, host/SYNC body gating, file-card display, CLI commands and the
two-node receipt walk belong to 2026-12-14 and yield no claim here. A receipt
stays a local-landing acknowledgement; it is never evidence that a drop
reached every member.

### 3.13 Delivery receipts in app and CLI — the four conclusion rows

The 2026-12-14 Integration layer
([receipts-parity.md](roadmap/receipts-parity.md)) puts the 2026-12-11 receipt
verb on the app's keyed-drop landing path and the CLI's Circle commands. The
app mints in `FlitEngine.onUploadFinish` only after a keyed drop lands
hash-exact and the opened plaintext digest matches the signed `file` event,
then publishes through `FlitCircleSync.postReceipt` on the existing `post()`
fan-out. Both app gates accept the verb only through
`CircleCore.validReceiptBody`; `CircleUi.computeFeedData` folds
`CircleCore.receiptAuthors` into the confirmation count with `remember`
memoization, and sender-local delivery statuses stay unchanged. The CLI command
`circle receipt --sha SHA [--drop-id ID] [--host ip[:port]]` requires a joined
circle, resolves the `file` event by plaintext `sha256` or the given
`--drop-id`, derives `keyId` from that event's signed `keyGen`, and posts the
receipt; `circle sync` and `console` print the count from `receiptAuthors`.
The body is exactly `{dropId,sha256,keyId}` with no `landedMs`, path, status or
key material. No route, header, DTO field, QR parameter or v2.2 status is
added. The frozen seams named below are:

```
CircleCore.RECEIPT_BODY_KEYS = setOf("dropId","sha256","keyId")
CircleCore.validReceiptBody(body: String): Boolean
CircleCore.receiptAuthors(events, dropId, sha256, members): Set<String>
FlitEngine.onUploadFinish(...)                 // mint after keyed hash-exact landing + plaintext digest gate
FlitCircleSync.postReceipt(dropId, sha, keyId)  // existing post() fan-out
FlitCircleSync.circleBodyValid: RECEIPT -> CircleCore.validReceiptBody(body)
FlitCircleHost SYNC filter: RECEIPT || validReceiptBody
CircleUi.computeFeedData: CircleCore.receiptAuthors(...) with remember
Harness circle receipt --sha SHA [--drop-id ID] [--host ip[:port]]
```

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| No drop: the `--sha` lookup finds no `file` event, and `--drop-id` is absent or names no event; on the read side a receipt names an unknown `dropId`/`sha256` | CLI prints `!! no key id for drop — receipts are for keyed drops` and exits without an event; no `dropId` or `keyId` is fabricated. `receiptAuthors` ignores the unmatched receipt, so no status changes | landed file bytes and the sealed spool follow the existing delivery rules; the bounded signed log is unchanged | the unmatched lookup or the mismatched receipt from the confirm set | CODE `Harness circle receipt` sha/`--drop-id` lookup, `CircleCore.receiptAuthors`; PURE `ReceiptCliTest`, `ReceiptTallyTest` |
| No key: the matched `file` body has no `keyGen`/`wraps` (legacy plaintext drop), or the reader has no wrap for its fingerprint (`NO_KEY`/wrong identity) | CLI exits before minting; the app mints nothing and leaves the sender-local send-report status; a `NO_KEY` receiver contributes no acknowledgement. No key id is invented | sealed spool until the existing terminal logic concludes it; landed ciphertext until cleanup | nothing — no receipt event is minted | CODE `Harness circle receipt` keyed-body gate, `FlitEngine.onUploadFinish`, `FlitCircleStore.CircleDelivery.NO_KEY`, `DropKeyCore.unwrap`; PURE `ReceiptCliTest`, `FlitEngineTest`, `DropParityTest` |
| Digest mismatch: `DropKeyCore.open` fails, the opened plaintext `sha256` differs from the one signed in the `file` event, `UploadResult.Mismatch`/`Error` is returned, or the carrier throws | No receipt minted; the card stays on its local status and no author is promoted to `SENT`. The plaintext `sha256` is inside the signed body, so a substituted drop cannot be renamed as the announced one | landed ciphertext and its temp, or the sealed spool, follow the per-drop key layer's rules | the substituted plaintext and the failed mint | CODE `FlitEngine.onUploadFinish` mint gate, `DropKeyCore.open`, `CircleCore.canonical` (binds the plaintext `sha256`); PURE `FlitEngineTest`, `DropKeyCryptoTest`, `DropParityTest` |
| Malformed body: a receipt body with a missing key, an extra key (including `landedMs`), a non-string or blank value, or a value over `MAX_FIELD_CHARS` (256) | `validReceiptBody` is false at both app gates: `FlitCircleSync.circleBodyValid` refuses the RECEIPT body and the `FlitCircleHost` SYNC filter refuses the event before fold. It is never minted, folded or counted | acknowledged drop bytes untouched; the bounded signed log unchanged | the malformed body or the incoming event | CODE `CircleCore.validReceiptBody`, `FlitCircleSync.circleBodyValid`, `FlitCircleHost` SYNC filter; PURE `FlitCircleSyncTest`, `ReceiptBodyTest` |

The rows above are CODE, PURE and SIM-HARN from the in-process two-bot
`ReceiptCliTest` walk. No row claims DEVICE: a receipt proves
a local landing by one member, not delivery to the whole Circle. Test counts
are recorded in TESTING.md, not in this table.

### 3.14 Circle pad — the pure conclusion table

The 2026-12-15 Protocol layer ([circle-pad.md](roadmap/circle-pad.md)) adds one
signed verb, `CircleEvent.PAD = "pad"`, and a JVM-pure fold in
`protocol/src/main/kotlin/app/flit/share/protocol/circle/PadCore.kt`. `PadCore`
is an `object` with no mutable state: `MAX_LINES = 256`, `MAX_KEY_CHARS = 128`,
`MAX_TEXT_CHARS = 4096`, `PAD_PUT_KEYS = setOf("op","key","text")` and
`PAD_DEL_KEYS = setOf("op","key")`; its values are
`PadLine(key, text, lamport = 0L, authorFp = "", id = "", deleted = false)` — a
line carrying the order key of its winning operation — and
`PadView(lines, winners = emptyMap())` — `lines` are the live keys lexicographic
by key, while `winners` is a `Map<String, PadLine>` that also holds tombstones
and their order keys so `merge` can re-run the per-key rule after the events are
gone — and its functions are `padPutBody(key, text)`, `padDelBody(key)`,
`validPadBody(body)`, `view(events, circleId)` and `merge(views)`. A body is
exactly one of `{"op":"put","key":"...","text":"..."}` or
`{"op":"del","key":"..."}`. `view` keeps only in-circle `pad` events with a body
the gate accepts, applies `CircleCore.dedup`, resolves per key by the greatest
`(lamport, authorFp, id)` order key, caps the derived `lines` at `MAX_LINES` and
keeps every key's decision in `winners`; it does **not** call `CircleCore.verify`,
because verification and the replay guard stay at the receiving route
(`FlitCircleSync.fresh`, then `CircleCore.accept`) and a pure fold owns no pin
store. `merge` applies the same per-key rule so
`view(a + b) == merge(view(a), view(b))`. Canonical bytes (`FLITCIRCLE1`),
`create`/`sign`/`verify`, `order`, `dedup` and `accept` are unchanged. The signed
events in `FlitCircleStore.CircleState.events` are the only durable pad state;
this layer adds no route, header, DTO field, store field or v2.2 change.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| Malformed pad body — a missing or extra key, a wrong JSON type, an unknown `op`, a blank or over-cap field, or malformed JSON | `validPadBody` false; `view` ignores the event, so it is never folded into a line | previous view unchanged; signed log otherwise unchanged | the malformed body and its event | CODE `PadCore.validPadBody`, `PadCore.view`; PURE `PadBodyTest`, `PadViewTest` |
| Wrong circle — the event `circleId` differs from the one passed to `view` | `view(events, circleId)` ignores the foreign event; no line from it is applied | current view unchanged | the foreign event | CODE `PadCore.view`; PURE `PadViewTest` |
| Replayed id — the same event id arrives twice, in one snapshot or across two | `CircleCore.dedup` keeps one copy (winner by `ORDER`) so a re-fold is byte-identical; at the route `CircleCore.accept` returns `Decision.Duplicate` and reserves no id again, so there is no second delivery | one surviving copy (the dedup winner by `ORDER`) and the seen set unchanged | the repeat | CODE `PadCore.view` (dedup), `CircleCore.dedup:220-227`, `CircleCore.evaluate:467-482` / `accept:492-495`; PURE `PadViewTest`, `PadCanonicalTest` |
| Over-cap — `key` over `MAX_KEY_CHARS` (128), `text` over `MAX_TEXT_CHARS` (4096) or a body over `CircleCore.MAX_BODY_CHARS` (16 KiB); or a pad set whose live keys would exceed `MAX_LINES` (256) | The gate refuses an oversized body before signing or folding; `view`/`merge` never emit more than `MAX_LINES` live keys, so entries past the cap stay out of the derived view while the signed events remain in the bounded log | previous view and the rest of the log unchanged | the oversized body/event and, in the view only, the keys past 256 — no backfill | CODE `PadCore.validPadBody` / `view` / `merge`, `CircleCore.MAX_BODY_CHARS:32`, `FlitCircleStore.EVENT_CAP:73`; PURE `PadBodyTest`, `PadViewTest`, `PadMergeTest` |
| Torn snapshot — a truncated or partially replicated event list is passed to `view`, or the same snapshot is folded twice | A total pure fold over exactly the events supplied: a torn snapshot yields a well-formed `PadView` of those events, never a half-applied line and never a thrown exception; `merge` is idempotent, so an overlapping re-fold does not apply a line twice; no partial view is persisted and no pin is written. Any derived app view is rebuilt on the next full fold | signed events already in the log and any previously derived view until the next fold | the unmatched or missing events of the torn snapshot; no backfill | CODE `PadCore.view` / `merge` (no stored state), `CircleCore.dedup:220-227`; PURE `PadViewTest`, `PadMergeTest` (malformed JSON never throws, re-fold byte-identical, merge idempotent) |

The rows above are CODE and PURE only. No row claims DEVICE or SIM/HARN: the
2026-12-17 full-feature walk is not part of this layer, and there is no harness
walk, camera capture or phone observation here. A `del` older than the winning
`put` is inert by the same per-key rule, and a `createdMs` outside the replay
window or a cert that does not bind to `authorFp` is refused at the receiving
route before the fold (`CircleCore.verify:180-195`, `evaluate:467-482`) — neither
conclusion is a device claim. Test counts are recorded in TESTING.md, not in
this table.

### 3.15 Circle pad in app and CLI — the integration conclusion table

The 2026-12-16 Integration layer ([circle-pad.md](roadmap/circle-pad.md)) puts
the 2026-12-15 fold on both surfaces without a new route, header, DTO field,
store field or v2.2 shape. In the app `FlitEngine.padView: StateFlow<PadView>`
is rebuilt from `FlitCircleStore` events through `PadCore.view(events,
circleId)` on every store fold; `refreshCircle()` includes a pad digest in its
content-diff signature, so a pad edit publishes even when the signed log is
unchanged. `FlitEngine.circlePadPut(key, text)` and `circlePadDel(key)` build
their bodies with `PadCore.padPutBody` / `padDelBody` and publish signed `pad`
events through `FlitCircleSync.postPadPut` / `postPadDel` on the existing
`/circle/sync` fan-out. `PadUi.kt` is Android-free: `rows(view)` projects the
already lexicographic `view.lines` and `keyError` / `textError` mirror the
`PadCore` bounds; the Compose `PadCard` holds no key. The CLI's `circle pad`
commands (`put`, `del`, `show`) use the same builders and print the derived live
lines. No surface keeps a second pad store, a pin or a plaintext key.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| Malformed key or text — a blank or whitespace-only key/text at the UI or CLI entry, or a non-string value in a hand-built body | `PadUi.keyError` / `textError` refuse before the callback; `PadCore.padPutBody` / `padDelBody` refuse and `FlitCircleSync.postPadPut` / `postPadDel` return before `emit`, so no `pad` event is signed, stored or fanned out; `circleBodyValid` and `validPadBody` would refuse the same body at their gates | previous view and signed log unchanged | the rejected input; no event is minted | CODE `PadUi.kt` bounds, `PadCore.padPutBody` / `padDelBody` / `validPadBody`, `FlitCircleSync.postPadPut` / `postPadDel` / `circleBodyValid`; PURE `PadUiTest`, `FlitEngineTest` (`pad publish refuses blank and oversized fields before signing or fanning out`), `PadBodyTest` |
| Over-cap — `key` past `MAX_KEY_CHARS` (128), `text` past `MAX_TEXT_CHARS` (4096), a body past `CircleCore.MAX_BODY_CHARS` (16 KiB), or more than `MAX_LINES` (256) live keys | Builders refuse before signing and the gate refuses before folding; a view never emits more than 256 live `lines`, so keys past the cap stay out of the derived view while the signed events remain in the bounded log | previous view and the rest of the log unchanged | the oversized body/event and, in `lines` only, the keys past 256 — no backfill | CODE `PadCore.validPadBody` / `view` / `merge`, `CircleCore.MAX_BODY_CHARS`, `FlitCircleStore.EVENT_CAP`, `PadUi.keyError` / `textError`; PURE `PadUiTest`, `PadBodyTest`, `PadViewTest`, `PadMergeTest` |
| Failed post — a builder or gate refusal, or a fan-out with no route or a thrown carrier after the local emit | A refusal ends before `emit`: no signature, no persist and no delivery. A carrier failure after `emit` leaves the signed event in the local bounded log; peers catch it on the next SYNC or the calm repair pass. There is no second local "pad failed" state and no unsent copy to retry by hand | the signed local event and the last derived view stay; peer views stay as last folded until repair | nothing on a refusal; on a fan-out failure, no event is dropped locally | CODE `FlitCircleSync.post` / `emit` / `fanout`, `PadCore.view`, `FlitEngine.padView`; PURE `FlitEngineTest` (exact body fanned out; blank and oversized fields refuse before signing) |
| Stale view — a peer edit not yet folded, a torn snapshot, or an unrelated fold that leaves the pad unchanged | The app holds no second pad copy: `padView` is rebuilt from the events supplied on every store fold, so a missing event leaves the last folded view until the next full fold and a torn snapshot yields a well-formed view of exactly those events. The pad digest in `refreshCircle()` compares derived content, so an unchanged pad publishes no new `padView`; a put or del that moves a winning line publishes once | the last derived view until the next fold; signed log untouched | the unmatched snapshot events; no partial view is persisted | CODE `FlitEngine.refreshCircle` / `padView`, `PadCore.view` / `merge`, `CircleUi.CircleScreen`, `MainActivity`; PURE `PadViewTest`, `PadMergeTest`, `PadUiTest` |

The rows above use CODE from the frozen app, CLI and `PadCore` seams and PURE
from the JVM-only app and protocol tests. No row claims DEVICE: no phone walk,
radio exchange or hardware pad observation is attached to this Integration
layer, and the 2026-12-17 full-feature walk is not claimed here. A CLI put/del
posts an ordinary signed event on `/circle/sync` and `pad show` prints the
derived live lines; neither adds a route nor asserts that a remote device has
folded the line. Test counts are recorded in TESTING.md, not in this table.

### 3.16 JOIN proof and fold-time authority — the refusal conclusions

The 2026-12-22 Protocol and 2026-12-23 Integration layers add a stateless JOIN
proof and the shared `CircleAuthority.foldable` gate (CONTRACTS.md §7.8–§7.9).
The route checks shape, then the certificate digest against `memberFp`, then
the JOIN proof, then the delegate; a failed proof is answered with a host-signed
`200` refusal before the delegate sees it. The fold sites keep JOIN out of the
log and reserve REKEY for OWNER/ADMIN authors on the pre-batch roster, with a
veto on same-batch leavers. No route, header, DTO field or status code is
added. Evidence is CODE plus JVM PURE and in-process SIM/HARN only; no device
walk is attached to these layers.

| Condition | Conclusion | Keeps bytes | Drops | Evidence |
| --- | --- | --- | --- | --- |
| JOIN with no JOIN event, or only a legacy `{"alias":"..."}` JOIN event | `join proof required` in a host-signed `200`; no key, roster unchanged | signed log and roster unchanged | the bare request | CODE `CircleCore.joinProofFailure`, `ServerCore.circleRoute`; PURE `JoinProofTest` |
| Proof body with an extra key, padding, the standard `+`/`/` alphabet, a non-string value or an over-cap value | `invalid join proof`; no id reserved | existing log and pin cache unchanged | the malformed event | CODE `CircleCore.validJoinProofBody`; PURE `JoinProofTest` |
| Proof with a changed host, circle, invite or member, a tampered body, a bad signature or a swapped certificate | `invalid join proof`; a failed certificate is not pinned | no key handed out | the forged event | CODE `CircleCore.joinProofFailure` / `verify`; PURE `JoinProofTest` |
| Proof from a stale or future bucket, the same proof twice in one request, or an id already reserved | `join proof replay`; a captured proof cannot cross buckets | no key handed out | the captured or repeated proof | CODE `CircleCore.joinProofFailure` / `fresh`; PURE `JoinProofTest` |
| Claimed `memberFp` differs from the signing identity's certificate fingerprint | app and CLI refuse before dialing; no proof sent | local identity unchanged | nothing | CODE `FlitCircleSync.join`, `Harness circle join`; PURE `FlitCircleSyncTest` |
| REKEY from a MEMBER, an outsider, a log-only author or a previously departed officer | inert history: appended but installs no key and never raises `rekeyGen` | live key and roster unchanged | the unauthorised rekey | CODE `CircleAuthority.foldable`, `FlitCircleStore.applyRekey`, `FlitCircleSync.fresh`; PURE `CircleAuthorityTest`, `FlitCircleSyncTest`, `FlitCircleStoreTest` |
| Same-batch leave and officer REKEY, in either fold order | officer's rekey refused; host mints a fresh key above the batch generation | old key material dropped on rotation | the officer's hand-off key | CODE app host, store reducer and CLI host; PURE `FlitCircleHostTest`, `FlitCircleStoreTest`; SIM/HARN `CircleHarnessTest` |
| Departure with a staying officer's REKEY admitted in the same batch | host rotation still forced above that generation, so peers land on the fresh key | old key material dropped on rotation | the superseded key | CODE `FlitCircleHost`, `Harness.CircleHostState`; PURE `FlitCircleHostTest`; SIM/HARN `CircleHarnessTest` |
| Answer not signed by the fingerprint pinned with `--host-fp` | refused before any merge; reported as a host-answer failure | local Circle state unchanged | the unsigned answer | CODE `CircleResponse.verify`, CLI `circleAnswerSigned`; SIM/HARN `CircleHarnessTest` |
| A sealed JOIN or REKEY opened from a courier parcel, even from an OWNER | rejected by the empty-role authority gate; only ordinary events fold | parcel itself still held in the bag | the privileged inner events | CODE `FlitCircleSync.courierReceive`, `CourierCli`; PURE `FlitCircleSyncTest` |

The signature is checked before any replay id is reserved in the app `fresh`
pipeline, so a forgery cannot burn a valid event's id; the pipeline then runs
`order`/`dedup`, the local-log id filter, the `EVENT_CAP` and `CircleCore.accept`.
Every conclusion above is source- and test-evidenced only: none is a device
observation.

### 3.17 Security closeout wave — refusal conclusions (2026-11-28)

The patches across protocol, core, app and harness add the refusals below. Each
row states what retries, what concludes and what is kept. Evidence is CODE plus
JVM PURE or in-process SIM/HARN; no row claims DEVICE, and none is a security
proof. The 1,539-test inventory (`docs/TESTING.md` §1) is a test count, not a
device observation.

| Condition | Retries? | Concludes? | Keeps bytes? | Drops? | Evidence |
| --- | --- | --- | --- | --- | --- |
| `send --relay host:port --token T` to a receiver fingerprint | the pairer re-subscribes; the shell does not retry without a new command | a hash-exact landing on the paired receiver, HTTP 200 means accepted | the receiver's landing directory | nothing | CODE `SendTarget.relayFor`; PURE `RelaySendTargetTest`, `ShellSendFlowTest`; SIM-HARN two-process relay walk |
| `host --dir ...`, `host status`, `host stop` | no | a bounded child helper; stop destroys the child but sockets may stay bound | the shared directory | nothing | CODE `ShellDownloadFlow`, `HostRuntime`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| `ticket <code> [--all]` | no | a one-shot `list` or `get --all` behind explicit consent | downloaded files in the one-shot landing directory | the bearer token is never echoed | CODE `ShellDownloadFlow`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| Prepare gate on and no `X-Flit-Prepare-Cert` / `X-Flit-Prepare-Sig`, or a header over 8 KiB / 2 KiB | no | `403` + refusal marker before the delegate | nothing moved | the offer | CODE `ServerCore.verifyPrepareBinding`, `:369-384`; PURE `ProtocolRefusalTest`, `TrustGateTest` |
| Replayed certificate without a body signature, a signature by another key, or a changed body byte | no | `403` before the delegate; no pin tier written | nothing moved | the offer | CODE `TlsIdentity.verifyWithCertificate`, `ServerCore.kt:472-493`; PURE `PeerIdentityPinTest`, `ProtocolRefusalTest` |
| Declared `info.fingerprint` differs from the certificate's own SHA-256 DER | no | `CertMismatch` before any list check; 12-hex code logged | nothing moved | the offer | CODE `TrustGate.kt:90-103`; PURE `TrustGateTest`, `ProtocolRefusalTest` |
| A gate on but the peer is not in the caller's pinned or known store | no | `NotTrusted` / `QrUnknown`; a throwing store fails closed | nothing moved | the offer | CODE `TrustGate.kt:96-109`; PURE `TrustGateTest` |
| Both gates off, including a v2.2 sender with no headers | not a refusal | accepted without consulting a store | n/a | nothing | CODE `TrustGate.kt:90`; PURE `TrustGateTest` |
| Configured `expectServerFp` on a plain HTTP route | no | `IOException` before a socket is opened | owe row and spool kept | nothing | CODE `Link.kt:98`; PURE `PeerIdentityPinTest` |
| Configured `expectServerFp` mismatches the TLS leaf, or the carrier ignores the pin | no | `IOException` before a request byte; no HTTP body written | owe row and spool kept | nothing | CODE `TlsLink`, `PeerHttpClient.kt:80-92`; PURE `PeerIdentityPinTest` |
| Panic alert with a named `originFp` but no valid `originSig`/`originCert` over the hop-0 canonical | no | `403 Forged panic alert`; no pin tier and no dedup id written | nothing | the alert | CODE `PanicCore.verifyOrigin`, `ServerCore.kt:1049-1124`; PURE `PanicTest`, `ProtocolRefusalTest` |
| Panic alert whose `originFp` certificate digest differs from the claim | no | `403`; the origin cert is never pinned | nothing | the alert | CODE `PanicCore.verifyOrigin:179-200`; PURE `PanicTest` |
| `ROLE` from a non-OWNER, `REKEY` from a non-officer, admin `KICK` from a non-officer, or any privileged verb with an empty role map | no | inert history; key, roster and generation unchanged | live key and roster unchanged | the unauthorised event | CODE `CircleAuthority.kt:34-89`; PURE `CircleAuthorityTest`, `FlitCircleSyncTest` |
| Captured JOIN proof re-signed under a fresh id with the same digest | no | `join proof replay`; single-use is keyed on the domain-tagged digest | no key | the re-signed proof | CODE `CircleCore.kt:674-683`; PURE `ReplayBoundaryTest` |
| Replay set full of live ids (`MAX_SEEN` 4096) | yes — a later retry can succeed once a slot expires | `Full` for a Circle event, false from `fresh`, `join proof replay` for a proof; no id reserved | log and seen set unchanged | the newcomer | CODE `CircleCore.kt:136-147`, `:730-743`; PURE `ReplayBoundaryTest` |
| Relay hunt probe or dispatch leg with no Known row, `relayFor = false`, or WIFI_ONLY / BLUETOOTH_ONLY policy | no | no `register` and no bytes on the relay; null fails closed | owe row kept | nothing | CODE `FlitEngine.kt:2618-2647`; PURE `FlitEngineTest` |
| Non-loopback relay bind with a missing or weak token, or more than three wrong tokens from one IP | bind refused at startup / hello refused `throttled` | no listener / no pair | parked tickets bounded at 1024 | the hello | CODE `RelayCore.kt:104-155`, `RelayServer.kt:78-95`; PURE `RelayCoreTest` |
| Announce with a bad fingerprint, `manual@` stub, self identity, bad port, alias over 64, off-link source, 1 s repeat or a full 256-entry map | no | no callback and no register job | registry, routes and pins unchanged | the datagram | CODE `AnnounceAdmission`, `UdpDiscovery.AnnounceAdmission`; PURE `AnnounceAdmissionTest`, `UdpDiscoveryTest` |
| Keyed drop whose announced `name` fails `safeLandingName`, or whose landing target is a symlink | no | refused at the body gate and again at write; no ledger row | sealed bytes until cleanup | ciphertext and the bad name | CODE `DropKeyCore.kt:47-101`, `FlitEngine.kt:1137-1168`; PURE `FlitEngineTest` |
| Gzip wire decoding past 512 MiB, a traversal name, or a symlinked output | no | unpack throws; partial output deleted; name refused | wire bytes untouched | partial output | CODE `FlitCrush.kt:28-123`; PURE `FlitCrushTest` |

The replay reservation is retained for `REPLAY_WINDOW_MS + CLOCK_SKEW_MS` and
only expired entries are purged, so a flood cannot evict a still-in-window
record. This bounds memory; it does not prove the absence of replay after the
retention window. The JOIN proof reservation and the seen sets remain
process-local, and no durable replay store or durable pin source landed.
Persisted rows hold fingerprints, not DER, so a restart still forgets bare
pins. Prepare and receive gates stay off by default; relay routing stays behind
the explicit per-device opt-in. No device walk is attached to this wave.

### 3.18 Interactive shell — local conclusion table

The installed `flit` shell is a local-only companion: `install-cli.sh` adds its
launcher alongside `flit-cli`, the one-shot surface is unchanged, and no v2.2
route, header, DTO field, status or byte changes. Each row below states what
concludes locally and what is kept. Evidence is CODE from shell source
reachability, PURE from in-memory seams under
`harness/src/test/kotlin/app/flit/share/harness/shell`, and SIM-HARN from a piped
launcher smoke or a PTY smoke. A PTY smoke is recorded only when a PTY is
available. No row claims DEVICE, a second phone, a radio walk or a security
proof; the counts for these classes are in the fresh four-module XML in
`docs/TESTING.md` §1.

| Condition | Retries? | Concludes? | Keeps bytes? | Drops? | Evidence |
| --- | --- | --- | --- | --- | --- |
| `send --relay host:port --token T` to a receiver fingerprint | the pairer re-subscribes; the shell does not retry without a new command | a hash-exact landing on the paired receiver, HTTP 200 means accepted | the receiver's landing directory | nothing | CODE `SendTarget.relayFor`; PURE `RelaySendTargetTest`, `ShellSendFlowTest`; SIM-HARN two-process relay walk |
| `host --dir ...`, `host status`, `host stop` | no | a bounded child helper; stop destroys the child but sockets may stay bound | the shared directory | nothing | CODE `ShellDownloadFlow`, `HostRuntime`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| `ticket <code> [--all]` | no | a one-shot `list` or `get --all` behind explicit consent | downloaded files in the one-shot landing directory | the bearer token is never echoed | CODE `ShellDownloadFlow`; PURE `ShellDownloadFlowTest`; SIM-HARN piped shell |
| Unknown command or unknown first token | no | no dispatch; a bounded unknown-command answer points to `help` | nothing moved | nothing | CODE `CommandRegistry.resolve`; PURE `CommandRegistryTest` |
| Confirmation cancelled at any consent tier | no | the action ends before the injected one-shot seam; nothing is sent | unchanged local state | nothing | CODE `ShellActionGuard`; PURE `ShellSocialGateGuardTest`, `ShellTransferIntegrationTest` |
| Privileged/destructive action in non-TTY (`panic --yes` typed, `courier sweep` not) | no | refused before dispatch; a TTY answer is mandatory where the tier requires it | unchanged local state | nothing | CODE `ShellSocialGateGuard`, `ShellPanicCommands`; PURE `ShellSocialGateGuardTest`, `ShellPanicCommandsTest` |
| `FLIT_TTY` unset and the `/proc/self/fd/1` probe unavailable; `NO_COLOR`, `TERM=dumb` or unknown `TERM` | no | plain output with no `0x1B` byte; no version or tag printed | unchanged | nothing | CODE `Theme`; PURE `ThemeTest`; SIM-HARN piped launcher smoke |
| EOF or Ctrl-C at a prompt | no | the current action is cancelled; the exception propagates with no silent fallback | no partial send; local state unchanged | nothing | CODE `Repl`; PURE `ReplTest` |
| `exit` | no | stops the discovery daemon and background jobs before returning; a bounded `find` does not stop the daemon | nothing moved | in-memory jobs only | CODE `Repl`, `DiscoveryCollector`; PURE `DiscoveryCollectorTest`, `ShellHostSessionTest`; SIM-HARN `ShellIntegrationTest` |
| Tokens, ticket URIs, 64-hex pins, invites or group keys in any output | no | one `ShellRedact` choke point masks them before any sink; plain output carries no ESC byte | nothing moved | the secret text at the sink | CODE `ShellRedact`; PURE `ShellRedactTest` |
| Download ticket at `host` start | no | shown in full exactly once to the TTY handoff sink; later displays use the redacted form and nothing is persisted | the shared files stay | no secret retained | CODE `ShellHostSession`, `DownloadTable`; PURE `DownloadTableTest`; SIM-HARN `ShellHostSessionTest` |
| `gates` on with `DownloadCli.host` | no | setting is recorded as shell-local display state and prints that boundary; the host prepare gates remain off; both gates on need one shared fingerprint in both rosters | local roster files unchanged | nothing | CODE `ShellTrustCommands`; PURE `ShellTrustCommandsTest` |
| `relay setup` / `relay status` | no | instruction-only and last; no listener, subscription or dial starts here | nothing moved | nothing | CODE `ShellRelayCommands`; PURE `ShellRelayCommandsTest` |
| `send --relay host:port` to a receiver fingerprint | the pairer re-subscribes; the shell does not retry without a new command | a hash-exact landing through the unchanged `SendTarget.relayFor` seam | the receiver landing directory | nothing | CODE `relaySendTarget`; PURE `RelaySendTargetTest`, `ShellSendFlowTest`; SIM-HARN box-only relay walk |
| `serve` from the shell | no | one bounded child helper announces this box; `serve status`/`serve stop` observe and end it | nothing outside the receive directory | nothing | CODE `ShellSendFlow`, `HostRuntime`; PURE `ShellSendFlowTest` |
| `circle rekey` | no | not a command: no dispatch branch, usage line or `CircleRequest` action; rotation stays host-side on departure | live key and roster unchanged | nothing | CODE `ShellCircleCommands`, `ShellSocialGateGuard`; PURE `ShellCircleCommandsTest`, `ShellSocialGateGuardTest` |
| Remote resume inventory requested by the shell | no | none exposed; `ServerCore` holds a token-keyed `PartRegistry`, but the shell offers no remote part list and `get` is non-resumable | local `.part` on interruption is deleted and retried from start | the interrupted part | CODE `ResumeStatusView`, `ShellGetFlow`; PURE `ResumeStatusViewTest`, `ShellGetFlowTest` |
| `host` stop via `stop`/`close` | no | only interrupts the helper thread and marks the session abandoned; it cannot close the `ProtocolServer` or `UdpDiscovery` owned by `DownloadCli.host` | sockets stay bound until JVM exit; a later start on the same ports can fail to rebind | no graceful teardown | CODE `ShellHostSession`; PURE `ShellHostSessionTest` |
| Slash-menu arrow navigation | TTY only | available on an interactive TTY; selection submits a bare command name and closes the menu, with no synthesized flag or action | nothing moved until the submitted line is dispatched | nothing | CODE `PosixLineEditor`, `KeyDecoder`, `LineEditor`; PURE `KeyDecoderTest`, `LineEditorTest`, `SlashMenuProjectionTest`; SIM-HARN PTY smoke |
| HTTP 200 / listen-only discovery wording | no | `200` is "accepted", never "delivered"; listen-only is "no announce, no register", never "zero egress" because `joinGroup` emits IGMP membership traffic | nothing moved | nothing | CODE `ShellPanicCommands`, `DiscoveryCollector`; PURE `ShellPanicCommandsTest`, `ShellDiscoveryCommandsTest` |

No row above claims DEVICE, a peer-side confirmation beyond the in-process
seams, or a security proof. Test counts for these classes belong to the closeout
XML in `docs/TESTING.md` §1, not to this table.

---

## 4. Panic fan-out — conclusion and hop accounting

Panic is informational: nothing is wiped or changed remotely
([QR-only / panic](qr-only-and-panic.md)). The flow:

- **Send:** `PanicCore.create` signs canonical bytes that include `hops` and
  `originFp` (`PanicCore.kt:54-65`, `:90-115`). `fanOutPanic` iterates QR-known
  devices, tries their allowed carrier in route-policy order (Bluetooth for
  AUTO/BLUETOOTH_ONLY, relay last and only with `relayFor`, Wi‑Fi for
  AUTO/WIFI_ONLY), and counts a device only when the peer answered `200`
  (`FlitEngine.kt:454-505`). It logs `panic: reached/N known device(s) confirmed
  the alert` — never a claim of more.
- **Receive:** the server verifies the self-signed cert pins to `senderFp` and
  `PanicCore.verify` passes, then `PanicCore.accept` dedups (`ServerCore.kt:925-944`).
  The app additionally gates on `originFp` being QR-known and de-dups the banner
  by id (`FlitEngine.kt:403-423`). A banner is kept in memory (max 20) and the
  user chooses Acknowledge / Dismiss / Forward; **all three are local actions**.
- **Forward:** explicit tap only. `PanicCore.forward` re-signs the original
  alert with the forwarder's identity, preserves `id`, `note` and `originFp`,
  and refuses the next hop when `hops + 1 >= 3` (with `DEFAULT_MAX_HOPS = 3`),
  returning `null` at `hops = 2`; the UI toasts the hop limit
  (`PanicCore.kt:168-186`; `FlitEngine.kt:434-452`). Because `hops` is
  inside the signed bytes, a bumped count cannot be forged. Looped alerts are
  deduplicated by `id`, not re-shown as new.
- **Replay / invalid:** `evaluate` returns `Invalid`, `HopLimit`,
  `OutsideWindow`, `Duplicate`, or `Accept` in that precedence
  (`PanicCore.kt:118-131`); only `Accept` marks the id seen (`:137-146`).

**Evidence.** PURE: `PanicTest` (`PanicCore` canonical/verify/forward/hop/replay
cases). DEVICE: one phone + CLI box — QR v2 paste pinned the box, phone-sent
alert logged with fingerprint/text on the box, box-sent alert produced the
phone banner with alias/note/safety copy
([QR-only / panic](qr-only-and-panic.md)).
**Not verified:** two-phone mesh hops — listed limitation.

---

## 5. Process death, foreground service and sharing restoration

### 5.1 What dies and what survives

`FlitEngine.state.running` is in-memory; a killed process forgets it. The
durable fact is `FlitRoster.SharingDesired` — a few bytes in the app's own
SharedPreferences (`FlitRoster.kt:65-117`):

- **write `true`** on every deliberate start (share sheet, invite link, silent
  restore) and on a live FGS promotion (`FlitService.kt:71-80`;
  `MainActivity.kt:448`);
- **clear only on explicit Stop** (`MainActivity.kt:461-467`;
  `FlitService.onDestroy` for an instance that actually owned a live,
  non-timed-out FGS, `:175-184`);
- **read** on cold `onCreate`/`onResume` via `shouldRestoreSharing`, restoring
  silently when desired and neither `running` nor `starting`
  (`MainActivity.kt:344`; `SharingDesired.shouldRestore`, `FlitRoster.kt:108-115`).

The codec tolerates bare `true/1/yes` and `false/0/no` old rows, absent, blank,
corrupt and forward-newer rows — all decode to "not desired" without throwing
(`FlitRoster.kt:95-106`). Internal rebinds (rename, hidden, carrier change) use
`stopForRebind()`, which never clears the flag (`MainActivity.kt:472-499`,
`:2005`).

### 5.2 FGS failure ladder (CODE)

`FlitService.onStartCommand` promotes **first**, inside Android's start window
(`:67-81`). On API 34+ it requests `dataSync` always and adds `connectedDevice`
only when **both** the Bluetooth carrier option is on and its runtime grant
exists (`:121-153`). A `SecurityException` from an over-broad type is retried
with `dataSync` alone — losing a label is better than losing the FGS. If the
start request itself is refused, the service stays engine-only, toasts the
limitation, stops only that `startId`, and returns `START_NOT_STICKY`
(`:83-97`). A live FGS returns `START_STICKY`.

`onTimeout` (Android 15 `dataSync` ~6 h/day cap) removes the notification with
`STOP_FOREGROUND_REMOVE` to avoid a fatal `RemoteServiceException`, stops that
start, and leaves the engine alive while a Flit surface is foreground
(`:161-173`). `onDestroy` calls `FlitEngine.stop()` **only** for an instance that
owned the engine through a live, non-timed-out FGS (`:175-184`).

### 5.3 MIUI and OS limits

- MIUI can still kill the process (battery saver, autostart rules, memory
  pressure). The persisted flag means sharing returns **the next time the user
  opens Flit**, not that MIUI restarts us. A force-stop or revoked autostart
  leaves sharing off until the app is opened or started explicitly.
- An explicit Stop is honoured; the row is false and nothing silently re-enables.
- At the `dataSync` cap there is no background guarantee for the rest of that
  day's budget; the next cold open restores from the row.
- A viewer is an external app: its MIME support and any MIUI restrictions on it
  are not Flit's to promise. Flit guarantees a valid URI with a read grant and a
  clean return.

Full root-cause stack of the original "share → Circle → Open file → app closes,
sharing off" report — share-sheet auto-finish, ambiguous back/dialog ownership,
missing `FileProvider` root plus stale ledger digest, and the in-memory
`running` flag with over-broad FGS type — is in
[open-file-and-sharing-restore.md](open-file-and-sharing-restore.md#root-cause-as-traced).

**Evidence.** PURE: `SharingRestoreTest` and the codec cases in `FlitRosterTest`
(`sharing desired survives an encode-decode round trip`, `an absent or old
sharing-desired row decodes safely`, `a corrupt or forward-newer
sharing-desired row never throws`, `restore only when desired and neither
running nor already starting`).
DEVICE: 2026-11-25 final build — 35 B drop landed, chooser opened with pid alive
and no `FATAL`/`am_crash`/`Force finishing`, back returned to the feed,
`am force-stop` → relaunch logged `egress pinned…` and
`serving https://0.0.0.0:53317…` automatically with the Home card showing Stop
([open-file doc](open-file-and-sharing-restore.md#device-evidence-2026-11-25-final-build)).
Earlier capture: 8-minute screen-off idle soak with an empty crash buffer
([bluetooth carrier](bluetooth-carrier.md)).

---

## 6. Recovery recipes (operator-facing)

Each recipe states what is automatic and the manual step. None needs an
account, a server, or a settings change beyond the opt-ins already documented.

1. **A send is killed mid-body (sender or receiver).** Automatic: owe row stays
   on disk (queue IS the checkpoint); the receiver's `.part` + `.part.token`
   survive; a restart repopulates the parts registry. Do not delete the `.part`.
   The next announce, keeper touch, sweep find, hunt beat, or manual "retry now"
   flushes the row; `/partial` re-learns the prefix; the tail is sent; SHA-256
   gates the landing. If the carrier changed (Wi‑Fi ↔ Bluetooth), expect a clean
   full resend — the old part's origin no longer matches.
2. **Prepare declined.** Nothing to retry: the batch is concluded with
   `declined = true`. Fix the cause at the receiver (QR pairing / trusted-senders
   gate), then send again.
3. **Receiver answers `409 Resume base no longer held`.** The kept base was
   trimmed or consumed. The sender falls back to a clean send with the same
   session/token rules; the corrupt tail is not trusted.
4. **Wi‑Fi multicast blocked but peers are on the same LAN.** Automatic: an empty
   roster starts a throttled subnet sweep (≤24 knocks, ≥120 s between rounds,
   one round per silent roster, hidden mode stands down). A dial-only peer is
   kept fresh by a ~15 s re-register keeper; three misses retire it.
5. **No route at all (NATs / cellular).** Configure the self-hosted relay once in
   Options and give the peer a Known-device entry with its relay address/token
   and `relayFor` on. Both peers must be live; the relay is last in priority so a
   direct answer always wins. If the relay dies mid-send, wait for re-subscribe
   and resume — no manual cleanup.
6. **Circle drop shows `pending`/`failed`.** The spool is kept; the ~30 s worker
   retries with per-sha backoff (20/40/60 s) to **current** members only. A
   returned report concludes it; a thrown carrier does not. A later joiner gets
   the card but no old bytes — no backfill by design.
7. **Circle file card has no Open button.** No local copy with that SHA-256 is
   present (or the hash is still resolving). Wait for the landed file, or open it
   from the receiver's own History. A failed open ends in a toast, never a crash.
8. **App was force-stopped / killed by MIUI and sharing is off.** Just open Flit:
   a cold `onCreate`/`onResume` restores silently from `sharingDesired`. If the
   user had pressed Stop, it stays off — that is intended. A strict ROM may leave
   the service engine-only; then sharing works only while Flit is foreground.
9. **At the Android 15 `dataSync` cap.** The notification disappears promptly;
   the engine keeps serving while the app is open. The next cold open restores
   sharing. No background guarantee remains for the rest of that day's budget.
10. **Panic alert loops or hits the hop limit.** Forward is explicit; at
    `hops >= 3` the toast says so and nothing is sent. The `id` is deduped, so a
    looped alert is not re-shown. Acknowledge/Dismiss/Forward change only local
    state.
11. **A courier parcel has no route to its addressee.** Automatic: the parcel
    stays in the bounded bag until `nowMs >= createdMs + MAX_PARCEL_TTL_MS`;
    `select` offers it on a later encounter and `ack` removes acknowledged ids.
    A Full refusal reserves nothing, so the same offer can succeed after space
    frees. A malformed body is Invalid and an `open` refusal leaves the envelope
    in the bag. The encoded `CarryState` survives a carrier restart at the
    app/CLI layer, so the signed event is re-offered and the addressee dedups by
    id. A corrupt bag row decodes to an empty bounded state. The CLI carrier's
    one-shot `drop`/`carry`/`receive`/`status`/`sweep` conclusions are in §3.5;
    that handoff is harness-evidenced at 2026-11-30 and has no DEVICE row. The
    three-node courier walk is 2026-12-02.

---

## 7. Evidence map by flow

| Flow | CODE | PURE | SIM/HARN | DEVICE |
| --- | --- | --- | --- | --- |
| Prepare decline vs carrier death | `ProtocolClient.kt:254-290`, `Protocol.kt:74-75` | `ProtocolRefusalTest` | `bt-sim` parity | declined gate walked via QR/trust policy |
| Mid-body death / resume | `ServerCore.kt:491-647`, `:1019-1059`, `:1179-1191` | `ResumeAndTurboTest`, `PartialSidecarTest` | `deathRun` in sim suite | 400 MB (C) and 300 MiB (A) kill/resume, hash-exact |
| Turbo chunk salvage | `ServerCore.kt:720-793` | `ResumeAndTurboTest` | multi-socket hash-exact test | late ~90 % kill → clean full resend |
| Queue rows / spools | `FlitEngine.kt:2163-2233`, `:2582-2806`; `FlitRoster.kt:23-62`, `:272-306` | `FlitRosterTest`, `FlitSpoolTest` | — | kept → merged → 2/2 → cancel walk |
| Hunt / route policy | `FlitRoute.kt:40-74`, `FlitEngine.kt:1612-1700` | `FlitRouteTest` | — | 2026-11-15 hunt walk |
| Relay death | `RelayCore.kt`, `FlitEngine.kt:1709-1721` | `RelayCoreTest` | `RelayServerTest` (6 tests) | 2026-11-24 relay kill/resume, hash-exact |
| Circle file statuses | `FlitEngine.kt:507-608` | `CircleHardeningTest` | `CircleHarnessTest` | 35 B drop landed + Open-file walk |
| Circle governance / repair | `FlitCircleHost.kt`, `FlitCircleStore.kt:283-524`, `FlitCircleSync.kt` | `CircleCoreTest`, `CircleHardeningTest`, `FlitCircleHostTest`, `FlitCircleSyncTest` | `CircleHarnessTest` | join/post/poll-vote/file/kick/rekey walks; 3-identity Circle at 2026-11-26 |
| Panic fan-out | `FlitEngine.kt:403-505`, `ServerCore.kt:925-944` | `PanicTest` | — | one phone + CLI box banner/hops |
| FGS / sharing restore | `FlitService.kt`, `FlitRoster.kt:65-117`, `MainActivity.kt` | `SharingRestoreTest`, `FlitRosterTest` | — | force-stop → relaunch restore walk |
| MIUI / dataSync cap | `FlitService.kt:161-184` | — | — | idle soak; cap behaviour is **not device-walked** |
| Courier envelope / carry bag | `CourierEnvelope.kt`, `CourierCarryCore.kt` | `CourierEnvelopeCodecTest`, `CourierEnvelopeCryptoTest`, `CourierCarryCodecTest`, `CourierCarryDecisionTest`, `CourierIntegrationTest` | — | — |
| Courier CLI carrier | `CourierCli.kt` | `CourierCliTest` | `CourierCarrierHarnessTest` | — |
| Courier app worker / card projection | `FlitEngine.circleCourierDrop/courierHandoffs`, `FlitCircleSync.postParcel/fresh/fanout/sync`, `FlitCircleStore.update/decode`, `CourierCardUi.kt`, `CircleUi.computeFeedData`, `MainActivity` | `FlitCircleSyncTest`, `FlitCircleStoreTest`, `CourierCardUiTest` | — | — |
| QR parcel frame codec | `ParcelCodec.kt` (`parse`/`encodeParcel`/`complete`, CRC and caps) | `ParcelCodecTest`, `ParcelCodecTamperTest` | — | — |
| QR parcel CLI | `ParcelCli.kt` (`parcelEncode`/`parcelDecode`, cert gate, `--out` gate, exit codes) | `ParcelCodecTest`, `ParcelCodecTamperTest`, `ParcelCliTest` | `ParcelCliHarnessTest` | — |
| QR parcel app camera / decode / caps | `ParcelUi` camera-and-paste seam, `ParcelScanState`, `Qr.decodeYPlane:187-216`, `ParcelCodec.parse/complete` | `ParcelScanStateTest`, `FlitQrTest`, `ParcelCodecTest`, `ParcelCodecTamperTest` | — | — |
| Per-drop content keys (pure core) | `DropKeyCore.wrap/unwrap/seal/open`, `keyedFileBody`, `parseFileKeyBody`; `CircleCore.validFileBody/verify`; `TlsIdentity.decryptOaepSha256` | `DropKeyCoreTest`, `DropKeyBodyTest`, `DropKeyCryptoTest` | — | — |
| Per-drop parity (app + CLI) | `FlitEngine.circlePostFile`, `FlitCircleSync.circleBodyValid/postFile`, `FlitCircleStore.CircleDelivery.NO_KEY`, `Harness.circleFileAnnouncement`, `ConsoleDelegate.onUploadFinish`, `DropKeyCore.wrap/unwrap/open` | `DropParityTest`, `FlitCircleSyncTest`, `FlitEngineTest`, `DropKeyCoreTest`, `DropKeyBodyTest`, `DropKeyCryptoTest` | — | — |
| Delivery receipts (protocol, local landing) | `CircleEvent.RECEIPT`, `CircleCore.RECEIPT_BODY_KEYS` / `validReceiptBody` / `receiptAuthors` / `verify` | `ReceiptBodyTest`, `ReceiptTallyTest`, `ReceiptCanonicalTest` | — | no device walk; one member's landing is not global delivery |
| Delivery receipts (app + CLI, four conclusions) | `FlitEngine.onUploadFinish` / `postReceipt`, `FlitCircleSync.circleBodyValid`, `FlitCircleHost` SYNC filter, `CircleUi.computeFeedData`, `Harness circle receipt`, `DropKeyCore.open`, `FlitCircleStore.CircleDelivery.NO_KEY` | `FlitCircleSyncTest`, `FlitEngineTest`, `ReceiptCliTest`, `ReceiptBodyTest`, `ReceiptTallyTest`, `DropKeyCryptoTest`, `DropParityTest` | — | no device walk; one member's landing is not global delivery |
| Circle pad (signed verb, pure fold) | `CircleEvent.PAD`, `PadCore.validPadBody` / `view` / `merge`, `CircleCore.dedup` / `evaluate` | `PadBodyTest`, `PadViewTest`, `PadMergeTest`, `PadCanonicalTest` | not added on this date | no device walk; no harness, camera or phone observation |
| Circle pad app + CLI integration | `FlitEngine.padView` / `circlePadPut` / `circlePadDel` / `refreshCircle`, `FlitCircleSync.postPadPut` / `postPadDel` / `circleBodyValid`, `PadUi.kt` / `PadCard`, `CircleUi`, `MainActivity`, `Harness circle pad` | `PadUiTest`, `FlitEngineTest`, `PadBodyTest`, `PadViewTest`, `PadMergeTest` | — | no device walk; no phone, radio or hardware pad observation |
| JOIN proof and route gate | `CircleCore.joinProofFailure` / `joinProofNonce` / `joinProofBody`, `ServerCore.circleRoute` | `JoinProofTest`, `CircleCoreTest`, `ReplayBoundaryTest` | `CircleHarnessTest` | no device walk |
| Replay saturation | `CircleCore.Decision.Full`, `reserveLocked` / `purgeExpiredLocked`, `fresh` | `ReplayBoundaryTest` (5) | — | no device walk |
| Prepare cert + signature binding | `Protocol.kt` headers, `ProtocolClient.prepareHeaders`, `ServerCore.verifyPrepareBinding`, `TrustGate.kt` | `TrustGateTest` (15), `ProtocolRefusalTest` (22), `PeerIdentityPinTest` (12) | `RelayServerTest` prepare-cert cases | no device walk |
| Sender TLS peer pin / pin tiers | `SendTarget.expectServerFp`, `Link.kt`, `PeerHttpClient.kt`, `TlsIdentity.checkPeerPin` / `PinCache` | `PeerIdentityPinTest`, `FlitEngineTest` | piped TLS match/mismatch | no device walk |
| Panic origin signature (hop-0) | `PanicCore.verifyOrigin`, `PanicAlert.originSig/originCert`, `ServerCore.panicRoute` | `PanicTest`, `ProtocolRefusalTest` | — | one phone + box banner only; two-phone hops unverified |
| CircleAuthority role/kick/rekey | `CircleAuthority.authorityOf` / `foldable`, fold sites | `CircleAuthorityTest`, `FlitCircleSyncTest`, `FlitCircleStoreTest` | `CircleHarnessTest` | no device walk |
| Relay policy | `RelayCore` token backoff/caps, `RelayServer.bindTokenProblem`, `FlitEngine.relayDispatchAllowed` | `RelayCoreTest` (20), `FlitEngineTest` | `RelayServerTest` | no device walk |
| Announce gate | `core/AnnounceAdmission.kt`, `UdpDiscovery.AnnounceAdmission`, `FlitEngine.admitAnnounceForIngest` | `AnnounceAdmissionTest` (27), `UdpDiscoveryTest` (15) | — | no camera or radio walk |
| Keyed landing name / intake caps | `DropKeyCore.safeLandingName`, `FlitEngine.writeLandingFile`, `FlitCrush` | `FlitEngineTest`, `DropKeyBodyTest`, `FlitCrushTest` (5) | — | no device walk |
| CircleAuthority fold gate | `CircleAuthority.foldable`, `FlitCircleHost.onRequest`, `FlitCircleStore.merge` / `applyRekey`, `FlitCircleSync.fresh` / `courierReceive`, `CourierCli`, `Harness.CircleHostState` | `CircleAuthorityTest`, `FlitCircleHostTest`, `FlitCircleStoreTest`, `FlitCircleSyncTest` | `CircleHarnessTest` | no device walk |
| CLI host pin / signed answers | `Harness` `circleAnswerSigned` / `mergeCircleAnswer`, `--host-fp`, `circle.state` eighth line | — | `CircleHarnessTest` | no device walk |
| QR payload cap / QR round-trip escalation | `ParcelCli.parcelEncode` cap gate, `renderFrames` 768/1024/1536 px | `ParcelCliTest` (cap) | `ParcelCliHarnessTest` (encode/decode round-trip) | no device walk; no camera capture |
| Interactive `flit` shell (local-only) | `FlitShell.kt`, `CommandRegistry`, `Repl`, `ShellRedact`, `ShellActionGuard`, `ShellHostSession`, `ShellTrustCommands`, `ShellRelayCommands`, `DiscoveryCollector` | `CommandRegistryTest`, `ShellLineTest`, `SessionTest`, `ThemeTest`, `ShellRedactTest`, `ShellSocialGateGuardTest`, `ShellHelpTest` + shell adapter tests | piped launcher smoke; PTY smoke gated on availability | no device row |

The CLI carrier handoff has SIM-HARN evidence at 2026-11-30 but no DEVICE
entry: the bag moved between directories on one box. The 2026-12-01 app courier
worker and card projection rows are CODE and PURE only. The three-node courier
walk is dated 2026-12-02 and is not claimed here. The 2026-12-03 QR parcel frame
codec row is CODE and PURE only; camera capture and the air-gap walk are later
layers and are not claimed here. The 2026-12-04 QR parcel CLI row adds CODE,
PURE and SIM-HARN from the one-shot adapter and its two-temp-home harness pair,
with no DEVICE entry; the air-gap walk is 2026-12-08. The 2026-12-07 app camera
row in §3.9 is CODE and PURE only; no live-camera capture or air-gap walk is
claimed for it. The 2026-12-09 per-drop content key row in §3.10 is CODE and
PURE only: the frozen pure protocol seams and their JVM tests. No harness,
camera, CLI or device observation is attached to this layer. The 2026-12-10
per-drop parity row in §3.11 is CODE and PURE only: its four refusal conclusions
carry no harness, camera or device observation, and the 2026-12-17 full-feature
walk is not claimed here. The 2026-12-11 delivery-receipt row in §3.12 is CODE
and PURE only: the four conclusions — malformed body, non-member signer, forged
signature and duplicate acknowledgement — carry no harness, camera or device
observation, and the 2026-12-14 two-node receipt walk is not claimed here. The
2026-12-14 integration row in §3.13 is CODE and PURE only: its four conclusions
— no drop, no key, digest mismatch and malformed body — carry no device claim;
the two-node confirm walk is not claimed here. The 2026-12-15 circle pad row in
§3.14 is CODE and PURE only: its five conclusions — malformed body, wrong
circle, replayed id, over-cap and torn snapshot — carry no DEVICE or SIM/HARN
claim; the app/CLI integration and the 2026-12-17 full-feature walk are not
claimed here. The 2026-12-16 circle pad app + CLI row in §3.15 is CODE and PURE
only: its four conclusions — malformed key/text, over-cap, failed post and stale
view — carry no DEVICE claim; no phone walk, radio exchange or hardware pad
observation is attached to this layer, and the 2026-12-17 full-feature walk is
not claimed here. The 2026-12-22/23 JOIN-proof and authority rows in §3.16 are
CODE plus JVM PURE and in-process SIM/HARN; the QR payload-cap and round-trip
escalation rows are CODE and PURE/SIM-HARN. None of these carries a DEVICE
entry: no phone walk or camera capture is attached to them. The 2026-11-28
security-wave rows in §3.17 are CODE plus PURE and in-process SIM/HARN only; no
phone, radio, camera or second-device observation is attached, and no security
proof is claimed.

---

## 8. Limitations and inconsistencies

None changes a shipped contract.

1. **Two-phone RFCOMM transfer is not verified.** The rig has one phone and the
   bench box has no Bluetooth adapter (`bluetoothctl list` empty). The carrier
   is CODE- and SIM-evidenced; a real phone-to-phone socket path has not
   been walked, and neither have two-phone panic hops. A 3-identity Circle
   (one phone host plus two CLI nodes) **was** walked on device at 2026-11-26 —
   join, post, poll/vote, file landing and kick/rekey
   ([three-node baseline](completions/2026-11-26-three-node-baseline.md)) — so a
   three-member Circle is DEVICE-evidenced here; what is not walked is a live
   mesh of always-on peers or a second physical phone.
2. **Wi‑Fi Aware is absent on the rig phone** (`pm has-feature
   android.software.wifi.aware` → false, 2026-11-21), so that ladder rung was
   parked on hardware grounds.
3. **Outbound phone→host Circle fan-out remains test-evidenced only** (the
   2026-11-25 close still lists it, and the 2026-11-26 three-node baseline
   records that an app-posted message never reached the one-shot CLI pullers).
   Inbound sync, join, leave and governance are device-evidenced.
4. **The "8 MiB Circle file drop" is not supported by the source docs or
   code.** The documented device drop is 35 B
   (`open-check.txt`), the harness payload is 8192 B, and `8 MiB` is the turbo
   chunk hint. Treated as "not verified" here.
5. **Wording precision, not a contradiction:** [Circle](circle.md)
   calls `failed` terminal and also says the worker retries failed recipients.
   In code (`FlitEngine.kt:507-511`, `:575-596`, `:612-629`) `FAILED` is terminal
   for that recipient in a pass; the worker tick re-enters the row so an
   all-terminal delivery gets one cleanup pass that deletes its spool. Pending
   recipients are the only ones re-sent. The matrix in §3.1 states the code
   reality explicitly.
6. **Two backoff families coexist by design** and are easy to confuse: Circle
   sync uses 5 s base ×2ⁿ cap 120 s (`FlitCircleSync.kt:44-54`); Circle file
   delivery uses 20/40/60 s (`FlitEngine.kt:603-605`); the hunt uses 2/5/15/30/60 s
   (`FlitRoute.kt:49-50`). They govern different loops and are not interchangeable.
7. **Grant-release and `dataSync`-cap behaviour are code-verified, not
   device-walked** where noted in §2.3 and §7. The idle soak shows no crash and
   no restart surprise; it does not exercise the cap itself.
8. **Plain v2.2 peers have no `/partial`** — a probe 404 costs one round trip and
   a resumed base is impossible without the Flit extension. The final SHA-256
   gate verifies every landing regardless. Cross-carrier resume is refused by
   origin binding, producing a clean full resend.
9. **Courier carrier handoff has no DEVICE walk here.** The §3.4 courier rows
   are CODE and PURE; the §3.5 CLI carrier rows add CODE, PURE and SIM-HARN
   from the 2026-11-30 one-shot command and its harness pair. The bag moved
   between directories on the bench box only. The three-node courier walk is
   2026-12-02 and yields no claim here.
10. **The 2026-12-01 app courier layer has no DEVICE walk here.** The §3.6 rows
    are CODE and PURE only: the sync worker, bag persistence, local handoff
    projection and file-card carry line are source- and unit-test-evidenced.
    The three-node courier walk dated 2026-12-02 yields no claim here.
11. **The 2026-12-07 app QR parcel layer has no camera or device walk here.**
    The §3.9 rows are CODE from the frozen seams and PURE from the JVM-only app
    and protocol tests. Live camera capture from a sensor and the two-phone
    air-gap walk are dated 2026-12-08 and yield no claim here.
12. **The 2026-12-09 per-drop content key layer has no device walk here.** The
    §3.10 rows are CODE from the frozen `DropKeyCore`, `CircleCore` and
    `TlsIdentity` seams and PURE from the three JVM-only protocol test classes.
    This layer adds no endpoint, carrier, camera or app state; app and CLI
    parity, harness walks and any keyed-drop device observation belong to later
    layers and yield no claim here.
13. **The 2026-12-10 per-drop parity layer has no device walk here.** The §3.11
    rows are CODE from the frozen app and CLI seams and PURE from the JVM-only
    protocol and app test classes. The four conclusions — no usable cert, over
    cap, no wrap for the reader, and tag or plaintext digest mismatch — carry no
    DEVICE: no harness walk, camera capture or phone observation is attached to
    this layer, and the 2026-12-17 full-feature walk is not claimed here.
14. **The 2026-12-11 delivery-receipt protocol layer has no device walk here.**
    The §3.12 rows are CODE from the frozen `CircleEvent`/`CircleCore` seams and
    PURE from the three JVM-only protocol test classes. The four conclusions —
    malformed body, non-member signer, forged signature and duplicate
    acknowledgement — carry no DEVICE or SIM/HARN: app minting, host/SYNC body
    gating, file-card display, CLI commands and the two-node receipt walk belong
    to 2026-12-14 and yield no claim here. A receipt proves local landing by one
    member, not global delivery.
15. **The 2026-12-14 delivery-receipt integration layer has no device walk
    here.** The §3.13 rows are CODE from the frozen app, CLI and per-drop-key
    seams and PURE from the JVM-only app, harness and protocol test classes.
    The four conclusions — no drop, no key, digest mismatch and malformed body —
    carry no DEVICE or SIM/HARN: the two-node confirm walk in the roadmap is not
    claimed here. A receipt proves local landing by one member, not global
    delivery.
16. **The 2026-12-15 circle pad protocol layer has no device walk here.** The
    §3.14 rows are CODE from the frozen `CircleEvent`, `PadCore` and `CircleCore`
    seams and PURE from the four JVM-only protocol test classes. The five
    conclusions — malformed body, wrong circle, replayed id, over-cap and torn
    snapshot — carry no DEVICE or SIM/HARN: no route, app surface, CLI command,
    harness walk, camera capture or phone observation is attached to this layer,
    and the 2026-12-17 full-feature walk is not claimed here.
17. **The 2026-12-16 circle pad app + CLI layer has no device walk here.** The
    §3.15 rows are CODE from the frozen app, CLI and `PadCore` seams and PURE
    from the JVM-only app and protocol tests. The four conclusions — malformed
    key/text, over-cap, failed post and stale view — carry no DEVICE claim: no
    phone walk, radio exchange or hardware pad observation is attached to this
    layer, and the 2026-12-17 full-feature walk is not claimed here. The §3.14
    summary now states the shipped `PadView(lines, winners)` shape: `winners`
    holds each key's winning `PadLine` with its `(lamport, authorFp, id)` order
    key and tombstone flag so `merge` can re-run the conflict rule; the earlier
    `PadView(lines)` shorthand did not describe that merge input.
18. **The 2026-12-22 through 2026-12-24 JOIN-proof and authority layers add no
    device walk here.** The §3.16 rows are CODE from the frozen protocol, app
    and CLI seams plus JVM PURE and in-process SIM/HARN observations; the QR
    payload-cap and round-trip escalation rows are CODE and PURE/SIM-HARN. A
    signed JOIN proof, the fold-time authority gate, CLI host pinning and QR
    frame escalation are not recorded from a phone or a second physical phone.
    The 769-test inventory is historical; the current count is 1,539 (§ top).
19. **The 2026-11-28 security closeout is evidence-bounded.** The §3.17 refusals
    are CODE plus PURE/SIM/HARN; no device walk or security proof is attached.
    A durable pin source is not implemented — persisted rows hold fingerprints,
    not DER, and the two-tier `PinCache` is memory-only. The restart replay gap
    remains: `CircleCore` / `PanicCore` seen sets and the JOIN proof reservation
    are process-local, with the window and bucket grid as stateless backstops.
    Other process-local state (courier handoff map, announce registry, marker
    ring) dies with the process. All trust gates stay opt-in and off by default,
    and relay routing still needs the explicit per-device `relayFor` opt-in.
    Dependency pins were upgraded; no advisory report or waiver set is recorded.
20. **The interactive shell is local-only and adds no DEVICE walk here.** The
    §3.18 conclusions are CODE from source reachability, PURE from the in-memory
    shell seams and SIM-HARN from a piped launcher smoke or a PTY smoke; the PTY
    gate is recorded beside the result so a skip is not silent. No phone-driven
    shell walk, second phone, Bluetooth radio from the shell or security proof
    is attached. Relay is not advertised: the harness send path has no
    `relayFor` wiring, so `relay setup`/`relay status` are instruction-only and
    last. Bluetooth stays a labelled boundary because the radio lives in `:app`.
    Gate reachability is a boundary: `DownloadCli.host` hardcodes prepare gates
    off and `gates` is shell-local display state. No remote part list is exposed
    (`ServerCore` holds a server-side `PartRegistry`) and `get` is non-resumable.
    `circle rekey` is absent, peer removal is a boundary and `forget` is a
    secret-clear builtin. A slash menu with arrow-key navigation is available on
    an interactive TTY; no auto-action occurs without an explicit command and
    confirmation. Plain mode keeps numbered selection and number-key entry.
    Host `stop`/`close` is
    not graceful teardown: the helper sockets stay bound until JVM exit and a
    restart on the same ports can fail to rebind, so `exit` is the stop path.
    The shell cases are included in the fresh `--rerun-tasks` XML.
