# Flit architecture — the engineering map

Module map, transport seam, state ownership, invariants, lifecycle and concurrency. Milestone status and focused evidence are in the [design index](transport-bluetooth.md).

## 1. What Flit is

Flit is a clean-room LocalSend v2.2 file-transfer implementation with a native Android app and a Linux CLI built from the same protocol engine. It has no accounts, no cloud, no ads, no telemetry and no SDK that phones home. Discovery, transfer, resume, relay, group coordination and panic alerts all run between the devices involved.

Three hard boundaries shape every design decision:

1. **The protocol module stays JVM-pure.** No Android imports in `protocol/`. This is what makes the entire wire engine testable on the JVM and reusable by the CLI.
2. **The app owns the Android surface** — UI, permissions, radios, foreground service, storage. It never forks the protocol.
3. **v2.2 is untouched.** Every Flit-only feature is additive: new routes, new headers, new event types. A stock LocalSend v2.2 peer sees the same info/register/prepare/upload/cancel routes it always saw.

## 2. Module map

```
protocol/   JVM-pure wire engine
  client/     PeerHttpClient (raw HTTP/1.1 over Link), ProtocolClient (v2.2 operations),
              Link/LinkProvider/TcpLinkProvider/TlsLink, PathOutgoing, SendReport.
  server/     ServerCore (transport-neutral routes), ProtocolServer (TCP/Netty binder),
              LinkServer (hand-parsed HTTP/1.1 over any Link), HttpExchange, PartRegistry.
  transport/  In-memory pipe pair for parity tests and the bt-sim rig.
  relay/      RelayHello, RelayCore (pure pairing), RelayLinkProvider, RelaySubscriber.
  panic/      PanicCore — signed, replay-windowed alert canonicalisation.
  circle/     CircleCore — signed event log, ordering, dedup, tallies, shape gates.
  tls/        StreamTls (SSLEngine over any two streams), TlsIdentity, bounded pin cache.
  discovery/  UdpDiscovery — multicast/unicast announce and register probing.
  model/      Wire DTOs, WireJson, Relay/Panic/Circle request-response envelopes.

core/       JVM module, present in the build
  FlitBle       BLE announcement codec, arbiter, rank rule, contextual ask book,
                duty-cycle constants.
  FlitCrush     gzip crush/unpack rules for "name.ext.gflit" wire files.
  FlitMirror    album-mirror diff offer and ledger rules.
  FlitRoute     route model, candidate ordering, relay address parsing, hunt backoff.
  FlitSpeed     smoothed bytes-per-second estimator; sampling, not painting.
  FlitSpool     spool reaper sweep, queue whitelist and staging-window rules.
  FlitSubnet    subnet host walk and prefix bounds for the discovery fallback.
  ParcelScanState  Android-free frame-assembly reducer for QR parcels.
  Qr            pairing-code URI round-trips, order/duplicate resolution, frame shapes.
  SheetUi       initials, deterministic hue and count-phrasing helpers.
  These ten Android-free seams were relocated here from app/, each with its
  unit-test class. No android.* import enters core/. They keep the app.flit.share
  package they had in app/, so that same package spans core/ and app/, alongside
  the protocol subpackages. core/ depends on protocol/ and is consumed by both
  app/ and harness/.

app/        Android shell
  FlitEngine      single in-process coordinator: server + clients + queue + hunter +
                  mirror + relay + Circle + panic + sharing-desired restore.
  FlitService     foreground service wrapper; FGS types/timeouts and process liveness.
  MainActivity    Compose UI, intents, file open/chooser, dialog state, permission asks.
  FlitRoster      persistent routing/trust/queue/mirror/Circle-local state.
  FlitBluetooth   RFCOMM dialer + accept loop on the Link seam.
  FlitBleRadio    Android BLE radio adapter; the pure discovery model lives in core/.
  CircleUi        M3 activity feed; FileCard, PollCard, member sheet; tallies memoized.
  FlitNotify      transfer and panic notifications.

harness/    flit-cli: the same protocol engine as a Linux tool and interop rig.
  serve/send/discover/info/relay/panic/parse-qr/circle/bt-sim.
  Depends on protocol/ and core/.

`:core` is present as a JVM module depending on `:protocol` and consumed by
`:app` and `:harness`. The planned modules `:ui-common` (shared Compose
helpers) and `:desktop` (a Compose Multiplatform GUI on top of `:core`) are not
built, and no build files are claimed for them. See
[docs/roadmap/desktop-app.md](roadmap/desktop-app.md) for the design target. The
non-profit constraints apply unchanged.

The ten seams in `core/` arrived as production/test pairs from `app/`; their
unit-test classes moved with them. This map records the relocation and makes no
claim about a test result.

## 3. The transport seam: one brain, many pipes

Every carrier becomes a `Link`: a stable pair of `InputStream`/`OutputStream` plus an optional `origin` label ([`Link.kt`](../protocol/src/main/kotlin/app/flit/share/protocol/client/Link.kt)).

- `TcpLinkProvider` — ordinary TCP, TLS via JDK socket.
- `FlitBluetooth.LinkProvider` — RFCOMM dial; `origin` is the peer MAC.
- `RelayLinkProvider` — dials a blind pairer, writes a one-line hello, then TLS inside the pipe.
- `SimLinkProvider` — in-memory duplex pipe used by the JVM parity suites and `bt-sim`.

`PeerHttpClient` has exactly one dial site. It writes hand-built HTTP/1.1 with `Connection: close`, then parses the response. `ProtocolClient` layers v2.2 operations on top. Nothing above the seam knows whether bytes crossed Wi‑Fi, Bluetooth, a relay or a test pipe.

On the receive side, `ServerCore` owns route semantics. `ProtocolServer` serves it over a TCP listener; `LinkServer` serves the *same* core over any `Link` (one exchange per connection, streams taken once). `ProtocolServer.serve(link)` is the door the BLE/RFCOMM accept loop and the relay subscriber walk through.

**Invariant:** adding a carrier must not add a protocol route. If it does, the design is wrong.

`origin` is deliberately transport-specific: an IP on TCP, a MAC on RFCOMM, empty over a relay. It drives session binding and the interrupted-parts registry. This is why a live Wi‑Fi→Bluetooth switch cannot resume the same part: the receiver's `partsBase()` rejects a different `senderIp` and the sender falls back to a clean full resend. A restarted receiver can still resume its own sidecar-backed part because repopulated entries have an empty `senderIp` ([`FAILURE-MODES.md`](FAILURE-MODES.md)).

## 4. Protocol operations and additive extensions

### v2.2 core
`/info`, `/register`, `/prepare-upload`, `/upload`, `/cancel` — unchanged, with the same response shapes and status behaviour. `localsend-cli` interoperability and the exact-key-set DTO tests guard this.

### Flit extensions
| Extension | Route / seam | Purpose |
|---|---|---|
| Resume | `/partial` + `X-Flit-Resume`, `X-Flit-Base`, `Content-Range` | Salvage a prefix after a carrier death; turbo chunks seed the ledger from the advertised base. |
| Refusal marker | `X-Flit-Refusal: declined` on a 403 | Distinguish a human/peer refusal (concluded) from a carrier death (throw, keep the row). |
| Relay | `/relay/join`, `/relay/sync` | Blind pairing by fingerprint; TLS and protocol inside the pipe. |
| Panic | `/panic` | Signed alert with hop count and original author; never auto-acts on a recipient. |
| Circle | `/circle/join`, `/circle/sync` | Signed group event log, host-signed answers, rekey on departure. |

The exact field sets, canonical byte rules and compatibility contract live in [`CONTRACTS.md`](CONTRACTS.md).

**Invariant:** a Flit-only header or route must be ignorable by a v2.2 peer. If a v2.2 client receives a Flit-only response, it should see a normal 404 or an unknown field, never a broken v2.2 exchange.

## 5. State ownership

State is deliberately split. Confusing these stores is the source of most historical bugs.

| State | Lives in | Persisted? | Owner |
|---|---|---|---|
| Engine `running/starting/error`, port, identity | `FlitEngine._state` | No — process-local | engine |
| "Sharing desired" intent | `FlitRoster` prefs | **Yes** | NAV writes on explicit start/stop; service/engine never clear on internal churn |
| Peers roster, trust, routes, manual addresses, queue rows, mirror ledger | `FlitRoster` prefs | Yes | engine |
| Interrupted parts + `.part.token`/`.pieces` sidecars | receiver filesystem | Yes | `ServerCore` / start sweep |
| Received ledger (last 20) + digest cache | `FlitEngine` + prefs JSON | Ledger yes, digest no (rebuilt at boot) | engine |
| Circle id/key/roster/events/rekey generation | `FlitCircleStore` prefs | Yes | host + members |
| Circle file deliveries (spool path, per-member status) | `CircleState.deliveries` | Yes — local only, never gossiped | sender |
| Panic banner events + signed alerts | `FlitEngine` in-memory | No | engine |
| Circle landed-SHA set | `_circleLandedShas` | No — rebuilt at boot | engine |
| Queue spools / circle spools | app cache | No — checkpointed by row/delivery record | engine |

**Invariant:** a persisted row is a promise. `dropSent` removes exactly the tokens that reached the wire; a partial spool failure leaves the rest owed. A Circle delivery record keeps the spool until every current recipient concludes.

## 6. File send and receive

### Outbound
1. Intake (share sheet, picker, mirror, Circle drop) is spooled into app cache before any selection UI, so persistable grants cannot expire mid-send.
2. A fresh dispatch writes a `QueuedSend` row **before bytes move**. The row *is* the checkpoint.
3. `dispatchTo` claims one-dispatch-per-peer, chooses a carrier from the known-device policy, and calls `sendFiles`.
4. A returned `SendReport` means the receiver spoke: the story is over, the row's concluded tokens leave, spools are cleaned. A throw (`TransferUnreachable`/IO) means the carrier died: row and spools stay.
5. The hunter probes owed fingerprints on a calm backoff and re-attaches; the receiver's `/partial` answer drives the resume base.

### Inbound
1. `ServerCore` claims a session, writes `.part` + `.part.token` **before the first body byte**, then streams into the temp (or a caller-provided `IncomingSink` for direct MediaStore/SAF).
2. A short body is a genuine prefix and is kept; a full-length checksum mismatch is dropped with its sidecars. A cancel/throw keeps a salvageable prefix.
3. On success the temp moves to its final name, the token sidecar is deleted, and the received ledger gains a row.
4. After copying to the public Downloads bucket or a SAF tree, the ledger row is rewritten to the surviving URI; the deleted staging path is never handed to a viewer.

Turbo (`multi = true`) splits the remaining range across up to four sockets, each declaring `X-Flit-Base`; the server seeds its `ChunkTracker` with that base and refuses a view that starts past it. Progress is summed across streams, not four absolute offsets overwriting one slot.

## 7. Circle — group coordination

A Circle is founded from a QR that carries host fingerprint, circle id and invite token, but **no group key**. The joiner receives the key in a host-signed response over TLS; a rogue relay or on-path peer cannot substitute it. Membership changes (leave/admin kick/successful vote-kick) rotate the key and are refused to the departed fingerprint. Status is local-only and never gossiped.

```
founder: startCircle() → QR v3 → onCircleRequest(JOIN) → key + signed answer
member:  join(code) → verify host signature → fold seed events → persist
sync:    full bounded log pushed; receiver verifies cert-in-event + dedups + orders
file:    signed {name,size,sha256} announcement → sender-push sendFiles per member
poll:    signed vote events; latest per member wins; changing answer appends a new vote
kick:    OWNER/ADMIN direct, member opens vote-kick; majority of current members
```

Host authority lives in `FlitCircleHost`; the app host and the box CLI host share the same semantics. Replay protection (`CircleCore.accept`) and log-id dedup are separate layers. Rekey events are host-authority only; a member cannot rotate the group key.

**Courier seam.** Courier mode is store-and-forward within Circle: a member seals events for an absent peer into a `CourierEnvelope` (`courier/CourierEnvelope.kt`) and a carrier holds the opaque bytes in a bounded `CarryState` until a later encounter. The envelope codec is stateless and JVM-pure. `seal` encrypts a bounded `CircleEvent` array with a fresh AES-256-GCM content key, wraps that key to the recipient certificate with RSA-OAEP/SHA-256, and signs canonical bytes tagged `FLITCOURIER1` with 4-byte length-prefixed fields that exclude `sig` and `cert`. `verify` binds the certificate's own SHA-256 DER to `fromFp` before writing a pin; `open` applies `REPLAY_WINDOW_MS` and `CLOCK_SKEW_MS` to `createdMs` and owns no replay set, so id dedup stays with the carry core. The bytes travel as the tenth Circle verb `PARCEL = "parcel"` with an exact `{"toFp","envelope"}` body over the existing `/circle/sync` route — no new route, header or DTO field — and the carrier never decrypts them. `courier/CourierCarryCore.kt` is the decision layer: `evaluate` follows `Invalid → Expired → OutsideWindow → Duplicate → Full → Accept` over a bounded `seen` set, `expiresMs` is derived only as `createdMs + MAX_PARCEL_TTL_MS`, and `fold`/`merge` keep the bag at `MAX_PARCELS` and arrival-order independent while `select`/`ack`/`expire` are deterministic over it. State ownership is split: the sender holds the content key only during `seal`, the envelope codec owns nothing, the carry core owns the in-process `seen` set, and the durable `CarryState` row belongs to the caller (`courierBag` on `CircleState` in the app, `courier-bag/` in the CLI). No carrier loop, dial loop, timer or persistence lives in the protocol module; the app sync worker and the CLI carrier pass the current bag into each reducer and persist the returned state at their own layer. Authorship remains a `CircleCore.verify` check at fold time, and `FLITCARRY1` is a bag-digest tag, not a second envelope signature.

**CLI carrier seam.** The `courier` subcommand of `flit-cli` (`courier/CourierCli.kt` in `harness/`) is a one-shot driver over those same envelope and carry layers: each invocation loads the local rows, does exactly one operation — `drop`, `carry`, `receive`, `status` or `sweep` — and saves whole-file state once, as the `circle` command does. Identity comes from `loadOrCreateIdentity()`, and paths default under `harnessHome()` (an explicit `--bag` may be absolute and overrides the bag path), so two nodes on one box are isolated by distinct `FLIT_HARNESS_HOME` values and share neither rows nor bags by default; local bookkeeping stays in `courier.state` and is never written into a Circle event. The handoff unit is the `courier-bag/` directory of `<envelope-id>.parcel` files, which is portable by plain directory copy to another machine: the carrier stores `CourierCarryCore.encode(CourierCarryCore.parcelOf(...))` byte-for-byte and never parses, re-signs or rewrites the sealed bytes. The CLI implements no transport of its own — no `LinkProvider`, dial loop or timer, and no route, header or DTO field added to the v2.2 wire. Moving the bag between machines is an operator file copy, and `receive` folds an event only after `CourierEnvelope.open` returns it for the local fingerprint; a parcel addressed to another fingerprint stays in the bag for the next carrier.

**App courier worker and UI projection.** At the app layer the same envelope and carry primitives are driven by `FlitEngine` and `FlitCircleSync` with no new route, header or DTO. `FlitEngine.circleCourierDrop(events, toFp)` resolves the recipient certificate from a signed event or the host roster answer, calls `CourierEnvelope.seal` and posts the bytes through `FlitCircleSync.postParcel(toFp, envelopeB64)` as a single `PARCEL` event on `/circle/sync`; without a certificate the drop is refused and the source events stay in the sender's log. The sync worker appends `CourierCarryCore.select(bag, fp, nowMs)` events to each peer's `CircleRequest.events` (deduped by id, capped at `CircleCore.MAX_EVENTS_PER_REQUEST`), gates `fresh()` with `circleBodyReadable` and `CircleCore.verify` before `evaluate`, and folds the bag only on `Accept`; an OK answer runs `CourierCarryCore.ack`, while a refusal or a throw leaves the bag held and reports `failed`. When `toFp` is this device the worker opens the envelope with the local identity and folds each verified inner event through `FlitCircleSync.fresh() → persistEvents() → FlitCircleStore.upsert`; a 30 s tick (`COURIER_TICK_MS = 30_000L`) applies `CourierCarryCore.expire` to the bag and publishes outcomes. The encoded bag lives in the additive `FlitCircleStore.CircleState.courierBag` field (blank on older rows) and every write goes through the atomic `FlitCircleStore.update` lock. `FlitEngine.courierHandoffs: StateFlow<Map<String, CourierCardUi.CourierHandoff>>` is the app's local handoff projection, keyed by file SHA-256 with only `waiting`/`handed`/`failed`; `refreshCircle()` includes it in its content-diff signature and `MainActivity` collects it into the additive `CircleScreen.courierHandoffs` parameter. `CourierCardUi.kt` is Android-free: it renders one carry line per SHA from a typed `CourierHandoff` using `toFp`, `courierFp` and `outcome` only, folds hashes and fingerprints with `trim().lowercase(Locale.ROOT)`, filters `parcel` rows out of the feed and leaves the three-state Open affordance gated by the landed-SHA set. **Local-only:** the handoff map and landed-SHA set are process-local — never signed, persisted or gossiped and never placed in a `CircleRequest`. A carrier holds only opaque envelope bytes, cannot read the events or derive a SHA from them, and publishes no handoff for a parcel it cannot open; no file bytes, content key, spool path or envelope text is written by this layer, and the only persisted courier state is the local bag row.

**Per-drop key seam.** `circle/DropKeyCore.kt` is a JVM-pure object that gives each Circle file drop one fresh content key. Its API is `mint()`, `wrap(key, recipients: Map<String, X509Certificate>)`, `unwrap(wrapped, identity: TlsIdentity)`, `seal(key, plaintext)`, `open(key, sealed)`, the body codec `keyedFileBody(v)` / `parseFileKeyBody(body)` and `keyId(dropId, keyGen) = "$dropId:$keyGen"`, with constants `KEY_BYTES = 32`, `IV_BYTES = 12`, `TAG_BYTES = 16`, `MAX_WRAPS = 32`, `MAX_WRAPPED_CHARS = 512` and `DOMAIN = "FLITDROP1"`, plus the `Key(bytes, iv)` and `KeyedFile(name, size, sha256, keyGen, cipherSha, iv, wraps)` values. `mint()` draws a fresh 32-byte key and 12-byte IV; `seal` emits `IV || ciphertext || tag` under AES-256-GCM with the length-prefixed `FLITDROP1` domain tag as AAD using `CircleCore`'s 4-byte big-endian field rule; `wrap`/`unwrap` use RSA-OAEP/SHA-256 with an explicit `OAEPParameterSpec`, with `TlsIdentity` gaining one additive instance method `decryptOaepSha256(cipher)` that returns null on any failure and writes no pin. `CircleCore.validFileBody` accepts exactly the legacy `{name,size,sha256}` set or the keyed `{name,size,sha256,keyGen,cipherSha,iv,wraps}` set under the bounded field rules, and `parseFileKeyBody` returns null for anything the gate refuses; canonical bytes and signatures of existing verbs are unchanged. State ownership: the protocol core holds no key cache, no sealed bytes and no drop state and persists no plaintext key; the wrapped key lives only in the signed `file` event, while the sealed spool and the in-memory unwrapped key for one decrypt pass belong to the app and CLI. A departure or group `rekey` leaves old drop bodies unchanged, with no wrap backfill and no remote revocation, and the `TlsIdentity` pin map is untouched by mint, wrap, unwrap, seal and open.

**App and CLI keyed drop parity.** The 2026-12-10 integration binds that core into both surfaces so a sealed Circle file drop is announced, delivered, unwrapped and landed by the same rules in the app and in `flit-cli`. On send each surface mints one fresh `DropKeyCore.Key` per file drop, wraps its bare key bytes with `DropKeyCore.wrap` to the current members' certificates (uppercase fingerprints, at most `MAX_WRAPS = 32`, no fallback), seals a cache/temp copy at `<spool>.flitdrop` with `DropKeyCore.seal`, builds the signed keyed `file` body through `DropKeyCore.keyedFileBody` and posts it on the existing `/circle/sync` route; delivery pushes the sealed bytes with the same `sendFiles(..., multi = false)` call and the declared `FileInfo.sha256` is `cipherSha`, so the receiver's landing gate checks the sealed bytes while the announced `sha256` stays the plaintext digest. A legacy three-key `{name,size,sha256}` body stays plaintext and keeps its current `file` behaviour. In the app, `FlitEngine.circlePostFile` gathers current members from `FlitCircleStore.load` and their certs from `TlsIdentity.pinned(fp)` or a member's folded `CircleEvent.cert`, and posts through the new `FlitCircleSync.postFile(body: String)` overload (the legacy `circleFileBody` path is kept); with no usable cert or a roster above the wrap cap it logs `circle drop: no recipient key material — not posted` / `circle drop: N recipients exceeds key wrap cap`, posts nothing and keeps the source spool, while `FlitCircleSync.circleBodyValid`'s `FILE` branch accepts either the exact legacy set or the keyed `KEYED_FILE_BODY_KEYS` through `CircleCore.validFileBody`. Delivery keeps the per-sha `Mutex`, 30 s worker and 20/40/60 s backoff; `FlitCircleStore.CircleDelivery` gains additive `cipherSha` / `wrappedFor` fields and the terminal `NO_KEY = "no-key"` status, and the sealed spool is deleted once every current recipient is terminal. In the CLI, `Harness.circleFileAnnouncement` gains a keyed overload used by `circle file` (which wraps to `CircleCliState` members via `TlsIdentity.pinned(fp)`, seals a `*.flitdrop` copy and calls the existing `deliverCircleFile`), while `circle post --file` keeps the legacy builder; `CircleFileDelivery` gains `cipherSha` / `wrappedFor` with defaults and `circleDeliveryOutcome` is unchanged. On receive both surfaces rebuild an in-memory `cipherSha → key material` index from the bounded folded event log at boot: `FlitEngine.onUploadFinish` and the CLI `ConsoleDelegate.onUploadFinish` match a landed digest to `cipherSha`, unwrap with the local `TlsIdentity` (`DropKeyCore.unwrap` / `TlsIdentity.decryptOaepSha256`), open with `DropKeyCore.open`, and check the plaintext hash against the signed body's `sha256` before landing the plaintext through the normal received-file path and deleting the ciphertext temp; the app records the plaintext digest through `publishReceived` so `_circleLandedShas` matches the card. A missing wrap, wrong identity, GCM tag failure or plaintext sha mismatch adds no ledger entry and logs `circle drop: cannot open <name> (<reason>)` in the app or `drop-refused <name>: no wrap` / `drop-refused <name>: open failed` in the CLI, while a landed file with no `cipherSha` match takes the existing plaintext path unchanged. No plaintext key is persisted in `FlitCircleStore` or `circle.state`: the wrap lives only in the signed event and the unwrapped key exists only for one in-memory decrypt pass, with no new route, header, DTO field, QR parameter or v2.2 status code. The receive side is evidenced by pure and harness tests, with no device observation on this date.

**Receipt seam.** The 2026-12-11 protocol layer makes delivery acknowledgement one additive Circle event: `CircleEvent.RECEIPT = "receipt"` joins `TYPES` as the eleventh verb, carried in `CircleRequest.events` on the existing `/circle/sync` route with no new route, header, DTO field, frame or v2.2 status. Its body is a bounded JSON object gated by `CircleCore.RECEIPT_BODY_KEYS = setOf("dropId","sha256","keyId")`: `validReceiptBody(body)` requires the exact closed key set, each value a non-blank JSON string within `MAX_FIELD_CHARS` (256) and the whole body within `MAX_BODY_CHARS` (16 KiB), refusing a missing key, an extra key, a non-string or an oversized value. `dropId` is the `id` of the acknowledged `file` event and `sha256` its plaintext content digest; `keyId` is provenance from the per-drop key layer and is not a selection key, and there is no `landedMs` or second time field — `createdMs` on the event is the acknowledgement time. The gate is structural: it signs nothing, pins nothing and reads no store. Canonical bytes, the `FLITCIRCLE1` domain tag, `create`/`sign`/`verify` and the `Invalid → OutsideWindow → Duplicate → Accept` replay precedence are unchanged; receipts reuse the same bounded `seen` id set, 6 h window and 5 min clock skew as every other verb. `CircleCore.receiptAuthors(events, dropId, sha256, members)` is the pure tally: it keeps events of type `receipt` whose body passes the gate and whose `dropId` and `sha256` equal the two arguments, verifies the signature, retains only authors in the normalised current-member set (trim, uppercase, as in `CircleCore.tally`) and returns a deduplicated set of author fingerprints with at most one receipt per member, the winner chosen by `CircleCore.ORDER` so two peers compute the same roll-up regardless of arrival order. The protocol module holds no durable receipt state: a folded receipt enters `FlitCircleStore.events` as history without a reducer change, while `CircleDelivery.statuses` stays local-only, and a later rekey that changes `keyId` does not invalidate an earlier receipt for the same `(dropId, sha256)`.

**Receipt parity seam.** The 2026-12-14 integration binds that receipt core into both surfaces so a keyed drop that lands hash-exact is acknowledged by the same signed event in the app and in `flit-cli`, with no new route, header, DTO field, QR parameter or v2.2 status. At both app gates the RECEIPT branch delegates to `CircleCore.validReceiptBody`: `FlitCircleSync.circleBodyValid` adds the `CircleEvent.RECEIPT -> CircleCore.validReceiptBody(body)` branch beside `FILE`, and the `FlitCircleHost` SYNC filter accepts receipt events with a valid body without changing the `authorFp == requester` gate or the host signature checks. On receive `FlitEngine.onUploadFinish` mints a receipt only after the per-drop key layer has opened a keyed drop and the plaintext digest matches the landed `file` event; its body is exactly `{dropId, sha256, keyId}` taken from that event's `id`, its plaintext content digest and its signed `keyGen`-derived key id, with no `landedMs`, path, status string or key material, and the event is published through the existing `post()` path rather than a new fan-out. A digest mismatch, a wrong identity, a `NO_KEY` outcome or a legacy plaintext drop with no `keyGen`/`wraps` mints nothing. The app's confirmation count is a pure fold: `CircleUi.computeFeedData` calls `CircleCore.receiptAuthors` over the bounded log with `remember` memoization, so the roll-up is arrival-order independent and the sender's local delivery statuses are unchanged. In the CLI, `Harness.kt` adds `circle receipt --sha SHA [--drop-id ID] [--host ip[:port]]`: it requires a joined circle, resolves the `file` event by the plaintext `--sha` (or takes `--drop-id`), derives `keyId` from that event's signed `keyGen` and refuses with no event when either lookup is missing, then posts the signed receipt through the existing `pushCircleEvent` helper; the console prints the confirmation count from `CircleCore.receiptAuthors` on `circle sync`. Receipts travel in `CircleRequest.events` on `/circle/sync` or inside an existing courier/QR parcel and enter the bounded `CircleState.events` log as history with no reducer or schema change; the protocol module still owns no durable receipt state.

**Pad seam.** The 2026-12-15 protocol layer makes a shared line-oriented text pad a pure fold over the signed Circle log: `CircleEvent.PAD = "pad"` joins `TYPES` as the twelfth verb, carried in `CircleRequest.events` on the existing `/circle/join` and `/circle/sync` routes with no new route, header, DTO field, store field or v2.2 status. `circle/PadCore.kt` is a JVM-pure object with no mutable state between calls; its API is the bounds `MAX_LINES = 256`, `MAX_KEY_CHARS = 128` and `MAX_TEXT_CHARS = 4096`, the closed key sets `PAD_PUT_KEYS = setOf("op","key","text")` and `PAD_DEL_KEYS = setOf("op","key")`, the values `PadLine(key, text, lamport = 0L, authorFp = "", id = "", deleted = false)` — a live line plus the order-key metadata of its winning operation — and `PadView(lines, winners = emptyMap())` — live lines lexicographic by key plus a `Map<String, PadLine>` that also holds tombstones and their order keys so `merge` can re-run the rule after the events are gone — and the functions `padPutBody(key, text)`, `padDelBody(key)`, `validPadBody(body)`, `view(events, circleId)` and `merge(views)`. A body has one of two closed shapes, `{"op":"put","key":"...","text":"..."}` or `{"op":"del","key":"..."}`; `validPadBody` is a structural gate that accepts exactly `PAD_PUT_KEYS` for `put` and `PAD_DEL_KEYS` for `del` with non-blank string values within those bounds and the whole body within `CircleCore.MAX_BODY_CHARS`, refusing a missing key, an extra key, a wrong JSON type, an unknown `op`, a blank or an oversized field without throwing. Canonical bytes, the `FLITCIRCLE1` domain tag, `create`/`sign`/`verify` and the `Invalid → OutsideWindow → Duplicate → Accept` replay precedence are unchanged; the pad verb and gate merge with the existing verb and body-gate sets rather than replacing them. `view` keeps only `pad` events for the given circle whose body passes the gate, applies `CircleCore.dedup` so a repeated id counts once, resolves conflicts per key by the greatest `(lamport, authorFp, id)` order key — a `put` sets the text, a `del` with a greater order key tombstones the key, a `del` older than the winning `put` is inert — and lists live keys in lexicographic order up to `MAX_LINES`. `view` deliberately does not call `CircleCore.verify`: verification and the replay guard stay at the receiving route (`FlitCircleSync.fresh`, then `CircleCore.accept`) before events reach the fold, because re-verifying here would pin certificates from a pure test or a cached snapshot, and `PadCore` owns no pin store. `merge` re-applies the same per-key greatest-order-key rule over each view's `winners` map (using `lines` only when a view was built without that map), so `view(a + b) == merge(view(a), view(b))` and the result is arrival-order independent; that carried metadata is what lets a tombstone in one view beat an older put in another once the underlying events are no longer supplied. The signed `pad` events in `FlitCircleStore.CircleState.events` are the only durable pad state; `PadCore` persists nothing, and a derived `PadView` held in an app StateFlow would be rebuilt on each store fold, never a second persisted copy. There is no backfill of lines evicted from the bounded event log, and no app surface, CLI command, store adapter or device walk in this layer.

**Pad app/CLI seam.** The 2026-12-16 integration binds that fold into both surfaces with no new route, header, DTO field, store field or v2.2 shape. In the app, `FlitEngine.padView: StateFlow<PadView>` is rebuilt from `FlitCircleStore` events through `PadCore.view(events, circleId)` on every store fold, and `refreshCircle()` includes a pad digest in its content-diff signature so an edit publishes even when the signed log does not change. `FlitEngine.circlePadPut(key: String, text: String)` and `circlePadDel(key: String)` build their bodies with `PadCore.padPutBody`/`padDelBody` and publish signed `pad` events through `FlitCircleSync.postPadPut`/`postPadDel`, which reuse the existing `/circle/sync` fan-out; verification and the replay guard stay at the receiving route as before. `PadUi.kt` is Android-free: `object PadUi` holds `data class PadRow(key, text)`, `fun rows(view: PadView): List<PadRow>` (already lexicographic), and `fun keyError`/`fun textError` bounds taken from `PadCore`. A Compose `PadCard(view, onPut, onDel, onClose)` renders an M3 list with edit and delete controls on 48 dp targets. `CircleUi` gains an additive pad surface entry that passes `padView` plus the put/delete/close callbacks, and `MainActivity` collects `FlitEngine.padView` and supplies those callbacks. In the CLI, `Harness.kt` adds `circle pad put --key K --text T`, `circle pad del --key K` and `circle pad show`; put and del use the same `PadCore` builders and post over the existing `/circle/sync` route, and show prints the `PadView` lines. No pad command adds a route or a v2.2 field.

## 8. Panic, relay and the offline path

**Panic** is an informational signed alert. A forward re-signs the original alert, preserving id, text and `originFp`; the recipient gates trust on the original author and shows "via <forwarder>". There is no remote wipe, no mute, no auto-action.

**Relay** is a blind pairer. It sees a hello (request/subscribe by fingerprint), pairs tickets, and copies bytes. The shipped CLI logs only timestamps and opaque ticket IDs — no fingerprint, no byte counter. Per-device `relayFor` is the explicit switch; the direct route always wins.

**Offline bundle** is not implemented; `.flitpack` is a parked option, not a feature.

**QR parcel seam.** The air-gap QR parcel path is the offline counterpart of the courier bag. `app.flit.share.protocol.parcel` is a JVM-pure package with no camera, Android, socket or persistence dependency: it turns one payload into an ordered `List<String>` of opaque UTF-8 frame strings and folds captured strings back into the same bytes. `ParcelCodec` is the only protocol seam. `encodeParcel(payload, parcelId, recipientFp, signerFp, identity)` seals, signs and frames the payload; `parse(frame)` returns a `FrameDescriptor` (`parcelId`, `seq`, `count`, `totalBytes`, `crc`) without decoding payload bytes; and `complete(frames, recipientFp)` checks frame magic, per-frame CRC32, sequence, count, the whole-parcel digest and the recipient before it opens the envelope and returns a `ParcelPayload` (`parcelId`, `recipientFp`, `signerFp`, `sha256`, `bytes`) or null. The wire caps are `MAX_FRAMES = 64` — the same cap the app uses to display frames — `MAX_CHUNK_BYTES = 512` and `MAX_AIR_GAP_PARCEL_BYTES = 131072`, a defensive frame-layer cap named apart from `CourierEnvelope.MAX_ENVELOPE_CHARS`, with `FRAME_MAGIC = "FLITPARCEL1"`; the CLI and app both render a frame at error-correction level M with a two-module margin so one string renders identically on either side. There is one crypto path: the parcel codec owns no cipher, key or signature of its own — `encodeParcel` goes through `CourierEnvelope.seal` and `complete` through `CourierEnvelope.open`, the same signed, recipient-encrypted envelope codec courier mode uses — so the air-gap layer adds no second crypto implementation. Rendering, camera or screenshot intake, progress and file landing stay in the CLI and app layers; the protocol package deals only in `String` and `ByteArray`.

**CLI parcel seam.** The `parcel` subcommand of `flit-cli` (`ParcelCli.kt` in `harness/`, object `ParcelCli` with `parcelEncode`/`parcelDecode` behind `run(args)`) is a one-shot, offline driver over that same `ParcelCodec`: `Harness.kt` gains a `"parcel"` dispatch, a `parcelUsage()` line and `--out` in `ParsedArgs.VALUE_FLAGS` (`--dir`, `--to` and `--cert` already exist), and no other command changes. `parcel encode <file> --dir DIR --to FP --cert PATH` reads one file, generates a `parcelId` per encode, takes the signer from `loadOrCreateIdentity()` (`signerFp = identity.fingerprint`) and renders the ordered strings from `ParcelCodec.encodeParcel(payload, parcelId, recipientFp, cert, signerFp, identity)` as `frame-%04d.png` files (1-based, so lexicographic order equals codec order) into an empty `--dir`, using zxing `QRCodeWriter` at 768 × 768 px, EC `M`, a two-module margin and UTF-8 — the same image constants `Qr.encode` uses. The recipient certificate is supplied **out of band**: `--cert PATH` holds its Base64 DER, parsed with `CertificateFactory` and bound to `--to` by `TlsIdentity.fingerprintOf` after normalisation, and the X.509 object itself is handed to `encodeParcel`, where `CourierEnvelope.seal` binds it to `recipientFp` by its own SHA-256 DER; there is no pin lookup and no self-addressed fallback, and the certificate lives only for that invocation and is never copied into `--dir`. `parcel decode --dir DIR --out PATH` reads the numbered PNGs back with zxing `MultiFormatReader`, keeps every frame string opaque, calls `ParcelCodec.complete(frames, identity.fingerprint, identity)` with the local identity, and writes `ParcelPayload.bytes` to `--out` only on a verified result, printing signer, recipient, SHA-256 and byte counts; no file name travels in a frame, so the operator names the landed bytes with `--out`. Frame grammar, CRC, sequence, count, digest and crypto stay in `ParcelCodec` and the `CourierEnvelope` it calls — the adapter adds no second crypto path, no socket, `Link`, route, header or v2.2 DTO field — and the only on-disk state is the numbered PNGs and the identity file, so a killed process leaves no output file and no progress record. Exit codes are 2 for bad arguments or a missing cert, dir or out, 3 for a verification failure and 0 on success.

**App QR screen seam.** The Android surface is three additive files with no protocol or wire change: `ParcelScanState.kt` (now in `core/`), `ParcelUi.kt` and `MainActivity.kt`. `ParcelScanState` is Android-free where possible: it holds captured frame strings opaquely, offers each to `ParcelCodec.parse(frame)` for the small `FrameDescriptor` (`parcelId`, `seq`, `count`, `totalBytes`, `crc`), dedups by `(parcelId, seq)`, tracks progress from `seq`/`count`, and completes through `ParcelCodec.complete(frames, recipientFp, identity): ParcelPayload?` with the receiving app's `TlsIdentity`. Its caps are read only from the codec (`MAX_FRAMES = 64`, `MAX_CHUNK_BYTES = 512`, `MAX_AIR_GAP_PARCEL_BYTES = 131072`), and it exposes one small pure reducer so the folding logic is tested without Compose. `ParcelUi` is a Compose screen with two modes. Show renders the ordered strings from `ParcelCodec.encodeParcel(payload, parcelId, recipientFp, recipientCert, signerFp, identity)` as bitmaps through `Qr.encode` at error-correction level M, margin `2`, at the first raster in `PARCEL_FRAME_RASTERS_PX` where every frame round-trips; the 240 value is only the Compose canvas side, advancing one frame every `PARCEL_FRAME_INTERVAL_MS = 400L` with next/back controls; the recipient certificate is supplied out of band as in the CLI, and no frame carries a file name. Scan feeds the camera preview's Y plane through `Qr.decodeYPlane`, offers each decoded string to `ParcelScanState`, shows progress from the descriptor's `seq`/`count`, and on a verified result shows the signer fingerprint, SHA-256 and byte count before writing `ParcelPayload.bytes` through an injected `(ByteArray) -> Unit` callback. `MainActivity` gains an additive entry point to that screen and supplies the injected writer that lands the bytes in the app's received bucket through the existing receive path (`FlitEngine.publishReceived`) under a locally chosen save name; Circle and transfer behavior are untouched. Verification stays in `ParcelCodec` and the `CourierEnvelope` it calls; the app owns only rendering, camera intake, progress and file landing and adds no second crypto or digest path.

## 9. Lifecycle, FGS and sharing restore

`FlitEngine.start()` is asynchronous and seq-guarded: a stop/restart invalidates every worker. `FlitService` wraps it as a foreground service. On API 34+ `connectedDevice` is requested only when the Bluetooth option is on and a nearby-device permission is granted; a `SecurityException` falls back to `dataSync`. A dataSync timeout stops the wrapper but leaves the engine alive. A genuine wrapper stop clears the "sharing desired" flag; internal rebinds (alias/relay/Bluetooth) never do. A cold launch calls `restoreSharingIfDesired()` silently.

MIUI can still kill the process or refuse autostart; that cannot be fixed in code. Sharing is restored on next open, with that state stated in the UI.

## 10. Concurrency model

- Engine scope: `SupervisorJob + Dispatchers.IO`; worker loops are seq-guarded.
- One dispatch per peer via a `dispatching` set, claimed before spooling.
- Circle file delivery serialises per SHA with a `Mutex` map, with capped exponential backoff.
- Relay/Circle dials use shared bounded concurrency (`Semaphore(4)`) in the sync worker.
- Store writes are atomic under one lock (`FlitCircleStore.update`); callers never do load→modify→save outside it.
- Compose state is content-diffed before publication so a no-op worker tick does not invalidate the UI.

## 11. UI and surface contract

The original Phase B contract said the UI would never learn Bluetooth exists. The current surface adds an explicit **Transfer over Bluetooth** option, Known-devices route policies, QR-only mode and a Circle feed. It still never shows protocol mechanics, TLS state, relay tickets or carrier handshakes; it reports observable outcomes: sent, waiting, refused, landed here, not here yet.

Circle is an M3 activity feed with WhatsApp-like structure (chronological rows, member bar, pinned composer) but no emoji, decorative backgrounds or chat-bubble tails. Poll and kick tallies are computed once per snapshot, not per card.

## 12. Evidence and limitations

- Full rig command and counts: [`TESTING.md`](TESTING.md).
- Device walks (resume, relay, Circle file, open-file): [`TESTING.md`](TESTING.md) and the focused docs.
- Threat model and what is *not* guaranteed: [`SECURITY.md`](SECURITY.md).
- Failure/conclusion matrix: [`FAILURE-MODES.md`](FAILURE-MODES.md).
- Measured throughput and energy design: [`PERFORMANCE.md`](PERFORMANCE.md).
- Product choices, scope cuts and postmortems: [`PRODUCT-DECISIONS.md`](PRODUCT-DECISIONS.md).

Two-phone RFCOMM, multi-member mesh, Wi‑Fi Aware (feature absent on the rig) and a GUI desktop app are not verified or not built. They are listed, never implied.
