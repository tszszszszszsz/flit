# Capability inventory

This is an inventory of **advertised flags, fields and DTO capabilities** and the
product flows that reach them. It is not a verification report and it does not
close a gap. Statements below are scoped to the recorded working-tree state and
to the evidence already written in `docs/STATUS.md`,
`docs/roadmap/failure-analysis.md`, `docs/CONTRACTS.md` §27,
`docs/SECURITY-WAIVERS.md`, `docs/QUALITY-CONFIDENCE.md` and `docs/TESTING.md`.
No Gradle task, test run, assembly, device walk or git operation was performed
for this inventory.

Evidence labels follow `docs/QUALITY-CONFIDENCE.md` §1: **CODE** is source
reading; **PURE** is a JVM-only test; **SIM-HARN** is an in-process run over
production endpoints; **DEVICE** is an observation on physical hardware. Where
several labels apply, the weakest one governs what may be asserted. Written but
unrun test sources are recorded as *authored, not a recorded result*.

Path shorthand used below:

- `protocol/` = `protocol/src/main/kotlin/app/flit/share/protocol/`
- `core/` = `core/src/main/kotlin/app/flit/share/`
- `app/` = `app/src/main/kotlin/app/flit/share/`
- `harness/` = `harness/src/main/kotlin/app/flit/share/harness/`
- `protocol-test/`, `core-test/`, `harness-test/`, `app-test/` use the same roots with `src/test/`.

## Summary

| Capability | Product flow reachable in source? | Evidence level recorded | Recorded boundary / gap |
| --- | --- | --- | --- |
| `downloadApiEnabled` | No — wire advertisement only | CODE + PURE | v2.2 download verbs out of scope; flag stays false |
| `PeerInfo.download` | No — wire advertisement and DTO parity only | CODE + PURE | Same recorded decision; never read by a route or UI |
| Download host routes | Yes, in source; not integrated or verified at this record | CODE; PURE/SIM-HARN classes authored, no fresh XML | No build, rig run, assembly, DEVICE row or release; doc/source drift |
| Relay flags | Yes | CODE + PURE + SIM-HARN; one DEVICE relay kill/resume row | Per-device opt-in, process-local state, no multi-hop |
| Trust gates | Yes | CODE + PURE | Opt-in/off by default; no DEVICE toggle walk; CLI flags absent from `usage()` |
| Panic | Yes | CODE + PURE | Informational only, never auto-acts; no phone-banner DEVICE row |
| Courier | Yes | CODE + PURE + SIM-HARN | No DEVICE bag handoff or camera; buried entry; `handed` ≠ landed |
| Parcel | Yes | CODE + PURE + SIM-HARN | No phone camera walk; identity-gated entry; manual paste cleanup |
| Pad | Yes | CODE + PURE + SIM-HARN; partial DEVICE observation | Feed renders the pad event as unsupported; convergence stays PURE |
| Receipts | Yes | CODE + PURE + SIM-HARN | No on-device receipt minting observed; `keyId` is provenance only |
| Circle | Yes | CODE + PURE + SIM-HARN + DEVICE for the exact three-identity case | No mesh >3, no general DEVICE fan-out claim, process-local replay |

---

## 1. `downloadApiEnabled`

- **Where advertised**
  - `protocol/server/ServerCore.kt:135` — `ServerConfig.downloadApiEnabled: Boolean = false`.
  - `protocol/server/ServerCore.kt:396` — copied into `selfInfo()` as `PeerInfo.download`.
  - `docs/CONTRACTS.md:322` and `docs/CONTRACTS.md:2833`; `docs/STATUS.md:52`;
    `docs/roadmap/failure-analysis.md:93,165,208,212,248,281,485`;
    `README.md:32`.
- **Reachable product flow (file:line)**
  - Wire advertisement chain only: `ServerCore.kt:135` → `ServerCore.kt:396`
    (`selfInfo()` → `PeerInfo.download`) → `protocol/discovery/UdpDiscovery.kt:119`
    (announce payload) and `protocol/model/Model.kt:22,39,128` (DTO fields).
  - No route, client method, CLI command or UI toggle reads this flag. The
    download slice reads `shareDir`, `downloadGate()` and `downloadToken()`
    instead (`ServerCore.kt:156-182`, `:1174-1176`).
  - The only consumer of the resulting field is a parity assertion:
    `protocol-test/DtoParityTest.kt:34,60`.
- **Evidence level**: CODE for the field and wire path; PURE for the DTO shape
  (`DtoParityTest`). No SIM-HARN or DEVICE row that uses the flag as a capability.
- **Boundary / gap**: `docs/roadmap/failure-analysis.md:93,248` records the
  decision: the field names the LocalSend v2.2 browser-API capability, the
  `/prepare-download` and `/download` verbs are deliberately not implemented,
  and the flag stays false. `docs/CONTRACTS.md:2833` repeats that the v2.2 wire
  is unchanged. This is a decided out-of-scope boundary, not an undiscovered
  defect — but no product flow consumes the advertised value.

## 2. `PeerInfo.download`

- **Where advertised**
  - `protocol/model/Model.kt:22` (`PeerInfo.download = false`), `:39`
    (`announcePayload`), `:128` (`AnnounceMessage.download = false`).
  - `protocol/server/ServerCore.kt:396` (info/register self-info).
  - `protocol-test/DtoParityTest.kt:34,60` pins the `"download":true` bytes.
- **Reachable product flow (file:line)**
  - `ServerCore.selfInfo()` at `:396` → register/info response; `Model.kt:31-40`
    → `AnnounceMessage` → `UdpDiscovery.kt:114-121` (multicast + unicast
    fallback announce). The value terminates in wire bytes and a DTO test.
  - `DownloadCatalogue`, `DownloadCli`, `ProtocolClient.downloadList/downloadFile`
    and every route in `ServerCore.kt:421-422,1160-1352` are independent of this
    field. No app or CLI surface changes behavior from it.
- **Evidence level**: CODE + PURE (byte parity only). No DEVICE observation of a
  peer acting on the download bit.
- **Boundary / gap**: same recorded decision as §1
  (`docs/roadmap/failure-analysis.md:93,248`); interop coverage exercises the
  DTO field rather than a flow (`docs/roadmap/failure-analysis.md:485`).
  Advertised with no consumer; the decision is recorded.

## 3. Download host routes (`/api/flit/v1/download/list`, `/download/file`)

- **Where advertised**
  - Route/header constants: `protocol/Protocol.kt:45-57`
    (`PATH_DOWNLOAD_LIST`, `PATH_DOWNLOAD_FILE`, `HEADER_DOWNLOAD_TOKEN`,
    `HEADER_DOWNLOAD_SHA256`).
  - DTOs: `protocol/model/Model.kt:88-113` (`DownloadFile`,
    `DownloadListResponse`).
  - CLI surface: `harness/DownloadCli.kt:63-68` (`usage()`), `harness/Harness.kt:170-180`
    (dispatch), `:91-97` (`--id` in `VALUE_FLAGS`).
  - Contract/operator docs: `docs/CONTRACTS.md` §27 (`:2801-2973`),
    `docs/OPERATIONS.md` §2.5, `docs/TESTING.md` §4.11, `README.md:28-36,235-243`,
    `docs/STATUS.md:48-58`, `docs/roadmap/failure-analysis.md:274-295`,
    `docs/SECURITY-WAIVERS.md` W-07/W-08.
- **Reachable product flow (file:line)**
  - Host: `harness/Harness.kt:170` → `harness/DownloadCli.kt:240 host()` →
    `:253-265` (`ServerConfig(shareDir, downloadGate, downloadToken,
    downloadGrantByDefault = true)`) → `:266-269` (`ProtocolServer.start()`) →
    `:293-298` prints LAN URL and the one-time token.
  - Server routes: `ProtocolServer.kt:146-147` register GET routes →
    `ServerCore.kt:421-422` dispatch → `:1174-1243 downloadAuthorize()` (gate,
    LAN origin, token shape, bounded wrong-token counter, constant-time compare,
    tri-state `DownloadGrantResult` from `protocol/server/DownloadGrant.kt:28-32`)
    → `:1245-1253 downloadListRoute()` and `:1266-1331 downloadFileGuarded()`
    → `protocol/server/DownloadCatalogue.kt:73-98 list()` / `:105-109 open()` →
    `ServerCore.kt:1333-1350 readDownload()` (re-verify digest) →
    `HttpExchange.respondBytes` implemented at `ProtocolServer.kt:80-83` (ktor)
    and `LinkServer.kt:199-205` (pipe/Bluetooth, 8 MiB body cap at `:161`).
  - Client: `harness/Harness.kt:172-179` → `DownloadCli.kt:309 list()` / `:358 get()`
    → `:330 fetchList()` / `:405 fetchFiles()` → `:448 landOne()` →
    `protocol/client/ProtocolClient.kt:128 downloadList()` and `:153 downloadFile()`
    (pin via `expectServerFp`, sha compared to both the row and
    `X-Flit-Download-Sha256` at `:172-184`) → `DownloadCli.kt:480-507`
    (staged write, `CREATE_NEW`, promote). Startup URL and token prints:
    `DownloadCli.kt:301-302`.
  - Token/code support: `core/DownloadToken.kt:36,46,56`; `core/DownloadCode.kt:54`.
- **Evidence level**: CODE for the source path. Seven test classes are authored
  (`protocol-test/DownloadCatalogueTest.kt` 5 cases, `DownloadRouteTest.kt` 11,
  `DownloadClientTest.kt` 4; `core-test/DownloadTokenTest.kt` 6,
  `DownloadCodeTest.kt` 11; `harness-test/DownloadCliTest.kt` 7,
  `DownloadHarnessTest.kt` 2), with intended tiers PURE/SIM-HARN in
  `docs/TESTING.md` §4.11. **No fresh JUnit XML, rig run, assembly or DEVICE
  result is recorded for them** (`docs/STATUS.md:56-58`, `CONTRACTS.md §27.7`,
  `SECURITY-WAIVERS.md` W-07/W-08). Do not promote authored tests to a green
  result.
- **Boundary / gap**
  - No shipped build carries the surface; no operator result, exit code or
    token print has been observed (`docs/OPERATIONS.md` §2.5).
  - Bearer token, no expiry or caller binding, `--http` path: waivers W-07/W-08;
    LAN-only is a scope boundary, not isolation.
  - Process-local token, gate and wrong-token counter; a restart without
    `--token` is expected to mint a different token
    (`docs/roadmap/failure-analysis.md:288-291`).
  - **Doc/source drift**: `docs/CONTRACTS.md:2850-2860` and
    `docs/SECURITY-WAIVERS.md:326` still describe `expiresAtMs` fields, while
    `protocol/model/Model.kt:95-113` omits them and
    `protocol-test/DownloadClientTest.kt:108` asserts they are absent.
    `CONTRACTS.md §27.2` describes `downloadGrant` returning null; source uses
    `DownloadGrantResult.Unset/Deny/Allow` (`DownloadGrant.kt:21-32`) to fail
    closed. `docs/OPERATIONS.md` §2.5 and §27.5 say `host/list/get` are absent
    from `usage()`/`VALUE_FLAGS`, but `Harness.kt:170-180,91-99` and
    `DownloadCli.kt:63-68` now contain them. These are recorded statements about
    an earlier state, not current verification.
  - `downloadApiEnabled` remains false; the slice does not implement the v2.2
    verbs (`CONTRACTS.md:2833`, `Protocol.kt:45-48`).

## 4. Relay flags (`--relay`, `--token`, `relayFor`, `downloadViaRelay`)

- **Where advertised**
  - CLI: `harness/Harness.kt:97,213,219` (`--relay`, `--token`, `relay` command),
    `harness/Harness.kt:806-820` (serve subscribes via relay),
    `:953-962` (relay bind and strong-token rule).
  - Persisted/app: `app/FlitKnown.kt:41-49` (`relay`, `token`, `routePolicy`,
    `relayFor`, `panicForward`), `app/MainActivity.kt:2994-3006` (per-device
    switch), `app/FlitEngine.kt:723-737,1494-1509,2627-2647` (hunt/dispatch
    gates), `:2223` (subscription log).
  - Wire/protocol: `protocol/client/Link.kt:34-45` (`relayFor`),
    `protocol/relay/RelayCore.kt`, `RelayServer.kt`, `RelayEndpoints.kt`;
    `ServerCore.kt:182` (`downloadViaRelay`).
  - Docs: `docs/CONTRACTS.md:231-300,458,2790,2802`;
    `docs/OPERATIONS.md:88,123,156-159,512,576-578,834-843,1021`;
    `README.md:220,267`.
- **Reachable product flow (file:line)**
  - `harness/Harness.kt:806-820` → `RelaySubscriber.subscribe()` →
    `server.serve(TlsLink(...))` → `protocol/server/ServerCore.kt:416-425`
    routes inside the pipe; `RelayCore` pairs subscribe/request tickets.
  - App: `app/MainActivity.kt:3003` switch → `FlitEngine.setRelayFor()`
    (`FlitEngine.kt:3248`, `FlitKnown.replace`) → `FlitEngine.kt:2642` gate →
    `FlitEngine.kt:723-737,1494-1509` produce `SendTarget(relayFor = ...)` →
    `Link.kt:34-45` dials the relay.
  - `downloadViaRelay`: only read at `ServerCore.kt:1185-1192` to skip the LAN
    origin check. See §12 for its flow status.
- **Evidence level**: CODE; PURE `RelayCoreTest` (20) and `RelayServerTest`
  (17); SIM-HARN wire proof through the same server with TLS inside the pipe;
  one DEVICE relay kill/resume observation in `docs/TESTING.md` §6
  (`QUALITY-CONFIDENCE.md` §2).
- **Boundary / gap**: no store-and-forward, no mesh larger than three;
  non-loopback bind requires a strong token; announce/park/backoff state is
  process-local (`failure-analysis.md` "Security residuals"); relay routing in
  the app needs explicit `relayFor` plus AUTO/RELAY_ONLY
  (`CONTRACTS.md:2790`). `docs/QUALITY-CONFIDENCE.md` §4 marks two-phone RFCOMM
  and larger meshes as not established.

## 5. Trust gates (`onlyTrusted`, `qrOnly`, `requirePrepareCert`, `--pinned`, `--known`)

- **Where advertised**
  - Core: `core/TrustGate.kt` (`TrustGate.Config`, `Result`, `Stores`).
  - Server: `protocol/server/ServerCore.kt:143` (`requirePrepareCert`),
    `:487-498` (cert-derived fingerprint bound before delegate).
  - App: `app/MainActivity.kt:2353-2361` ("Only trusted devices…"),
    `:2378-2384` ("QR-only mode"), `app/FlitEngine.kt:1642-1653`
    (`evaluatePrepareOffer`), `:1837-1843` (prepared verdict wired into
    `onPrepare`), `:2122-2123` (runtime cert gate), `:3213-3217` (QR-only store).
  - CLI: `harness/Harness.kt:99,772-775` (`--only-trusted`, `--qr-only`,
    `--pinned`, `--known`) and `:779-788` (config/delegate wiring).
  - Headers: `protocol/Protocol.kt:74-88` (`HEADER_PREPARE_CERT`,
    `HEADER_PREPARE_SIG`).
  - Docs: `docs/roadmap/trust-gate-cert-binding.md`, `docs/SECURITY.md`,
    `docs/QUALITY-CONFIDENCE.md` §3, `docs/OPERATIONS.md` §2.1 (flags exist but
    are not printed in help), `docs/SECURITY-WAIVERS.md` W-01/W-06.
- **Reachable product flow (file:line)**
  - `MainActivity.kt:2356` / `:2381` → prefs / `FlitEngine.setQrOnly` →
    `FlitEngine.kt:1840-1841` → `FlitEngine.kt:1642-1653` →
    `core/TrustGate.kt evaluate()` → `FlitEngine.kt:1845-1855` (decline with
    reason + 12-char code, or accept with the bound fingerprint) →
    `ServerCore.kt:487-498` cert gate and `onPrepare` at `:498`.
  - CLI: `Harness.kt:772-788` → `TrustGate.Config` + `requirePrepareCert` →
    same `ServerCore` gate.
- **Evidence level**: CODE; PURE `TrustGateTest` and `FlitEngineTest`
  (gates-off, mismatch, unpinned, QR-unknown, both-gates, throwing store),
  `FlitKnownTest` for `qrOnly` persistence. No DEVICE row toggling either gate
  and capturing trusted/untrusted prepare answers.
- **Boundary / gap**: opt-in and off by default for v2.2 compatibility
  (`QUALITY-CONFIDENCE.md` §3, waiver W-06); with both gates off a declared
  fingerprint is accepted; pins and replay memory are process-local (W-01/W-02);
  no onboarding path — a gate on with an empty roster silently declines
  (`failure-analysis.md`, "Trust gates have no onboarding path"); CLI flags are
  accepted but absent from `usage()` (`Harness.kt:207-231` vs `:99`).

## 6. Panic

- **Where advertised**
  - Route/header: `protocol/Protocol.kt:38-39,59-65` (`PATH_PANIC`,
    `HEADER_PANIC_CERT`).
  - DTO/core: `protocol/model/PanicAlert.kt:24`; `protocol/panic/PanicCore.kt`
    (`create`, `verify`, `verifyOrigin`, `forward`, `accept`).
  - App: `app/MainActivity.kt:1335-1339` ("Panic" action), `:1894-1924`
    (compose dialog → `FlitEngine.sendPanic`), `:2885-2925` (banner with
    acknowledge/dismiss/forward), `app/FlitEngine.kt:679-681` (`sendPanic`),
    `:625-647` (`onPanicReceived`), `:659-675` (`forwardPanic`),
    `:686-737` (`fanOutPanic`), `app/FlitNotify.kt:32-41` (notification).
  - CLI: `harness/Harness.kt:187,220,321-331` (`panic <ip> [--text NOTE]`);
    `harness/Harness.kt:665-666` prints received alerts.
  - Route registration: `ServerCore.kt:421`, `ProtocolServer.kt:151`.
  - Docs: `docs/qr-only-and-panic.md`, `docs/SECURITY.md` (panic origin
    signature and hop-0 rule), `docs/QUALITY-CONFIDENCE.md` §2.
- **Reachable product flow (file:line)**
  - Send: `MainActivity.kt:1920` → `FlitEngine.kt:679-681` → `PanicCore.create`
    → `FlitEngine.kt:686-737` → `ProtocolClient.sendPanic`
    (`protocol/client/ProtocolClient.kt:189-211`) → `PATH_PANIC` →
    `ServerCore.kt:1359-1420 panicRoute` (shape, cert pin under own DER,
    origin signature, replay/accept gate) → delegate `onPanic`
    (`FlitEngine.kt:1815-1816`) → `FlitEngine.kt:625-647` (known-origin check,
    dedup, 20-event tail) → `FlitProgress.panic` / `FlitNotify.kt:32-41`.
  - CLI send: `Harness.kt:322-331` → `ProtocolClient.kt:197-211 sendPanic` → same route.
  - Forward: `MainActivity.kt:2925` → `FlitEngine.kt:659-675` →
    `PanicCore.forward` → `fanOutPanic`.
- **Evidence level**: CODE; PURE `PanicTest`, `FlitEngineTest:1141`,
  `ProtocolRefusalTest` (refused panic leaves pin tiers unchanged). No DEVICE
  row of a phone panic banner or a real multi-device forward in the cited runs.
- **Boundary / gap**: alerts are informational and never auto-act
  (`FlitEngine.kt:375`, `docs/transport-bluetooth.md`); origin is trusted only
  after `verifyOrigin` binds the declared string to the hop-0 certificate
  (`FlitEngine.kt:600-620`); forwarding is explicit and hop-limited. Notification
  bodies carry text and sender prefix with no lock-screen visibility policy
  (`failure-analysis.md`, "Notification content has no lock-screen privacy
  policy"); multi-hop forwarding on real devices is not established
  (`CONTRACTS.md:882`).

## 7. Courier

- **Where advertised**
  - App: `app/CircleUi.kt:1115-1122` ("Courier drop" in the members sheet),
    `:160-172,219-220,358,479,561-594,650-797` (handoff projection and carry
    line), `app/CourierCardUi.kt:16-135` (`courierLine`, `openAffordance`),
    `app/FlitEngine.kt:485-535` (handoff state/hooks), `:906-951` (bag sweep),
    `:1274-1284` (`circleCourierDrop`).
  - CLI: `harness/Harness.kt:190`, `harness/CourierCli.kt:134` (`courier
    <drop|carry|receive|status|sweep>`).
  - Protocol: `protocol/courier/CourierCarryCore.kt`, `CourierEnvelope.kt`;
    signed `parcel` events via `FlitCircleSync.postParcel` at `:702`.
  - Docs: `docs/roadmap/courier-carry.md`, `docs/bluetooth-carrier.md`,
    `docs/OPERATIONS.md` §2.4, `docs/QUALITY-CONFIDENCE.md` §4,
    `docs/completions/2026-11-27-courier-core.md`.
- **Reachable product flow (file:line)**
  - `CircleUi.kt:1119` → `FlitEngine.kt:1274 circleCourierDrop` →
    `FlitCircleSync.kt:702 postParcel` (signed envelope event) →
    `FlitCircleSync.kt:1096 fanout` / `PATH_CIRCLE_SYNC`
    (`Protocol.kt:43`, `ServerCore.kt:425`) → receiving member's `fresh`
    (`FlitCircleSync.kt:1054`) → `CourierCarryCore` bag → later handoff →
    `FlitCircleSync.kt:910-915` hooks → `FlitEngine.kt:508-528` handoff state →
    `CourierCardUi.courierLine` / `CircleUi.kt:594`.
  - CLI: `Harness.kt:190` → `CourierCli.kt:145 run()` → `drop` `:185`,
    `carry` `:314`, `receive` `:360`, `status` `:542`, `sweep` `:555`.
- **Evidence level**: CODE; PURE (`CourierCarryDecisionTest`,
  `CourierAuthorizationTest`, `CourierEnvelopeCodecTest`,
  `CourierEnvelopeCryptoTest`); SIM-HARN bag transitions from `CourierCliTest`
  and `CourierCarrierHarnessTest` with the bag moved between directories on one
  box. No DEVICE bag exchange or phone-camera observation
  (`QUALITY-CONFIDENCE.md` §4).
- **Boundary / gap**: courier carries signed announcements for recent files,
  not file bytes; `handed` means the offer was accepted, not that bytes landed
  (`failure-analysis.md`, "Courier is buried and misleading"); entry is three
  taps deep in the members sheet; no persisted handoff status; reservation sets
  are process-local (waiver W-02). CLI `courier` is in `usage()` but missing from
  the README canonical block (`failure-analysis.md`, "CLI discoverability").

## 8. Parcel (QR air-gap)

- **Where advertised**
  - App: `app/MainActivity.kt:1271` (entry card, gated by
    `FlitEngine.parcelIdentity()` at `:1266-1272`), `:1618-1775` (parcel dialog),
    `app/ParcelUi.kt:66-85,216-347` (camera/paste frames, `ParcelScanState`),
    `app/FlitEngine.kt` intent/deep-link intake.
  - Core: `core/ParcelScanState.kt:27-106` (`add`, `complete`).
  - Protocol: `protocol/parcel/ParcelCodec.kt:27-47` (`encodeParcel`, `parse`,
    `complete`) → `CourierEnvelope`.
  - CLI: `harness/Harness.kt:194`, `harness/ParcelCli.kt:87` (`parcel
    <encode|decode>`), `:132 encode`, `:247 decode`.
  - Docs: `docs/roadmap/qr-parcel-*.md`, `docs/OPERATIONS.md` §11,
    `docs/QUALITY-CONFIDENCE.md` §4.
- **Reachable product flow (file:line)**
  - Encode: `ParcelUi.kt` frame string → `MainActivity.kt:2715` →
    `ParcelCodec.encodeParcel` (`ParcelCodec.kt:47`) → PNG frames.
    CLI: `ParcelCli.kt:132,192` → same codec → PNG files.
  - Decode: `ParcelUi.kt:241` `ParcelScanState(...)` → `:267-276` add frame →
    `core/ParcelScanState.kt:69-70,98-106` → `ParcelCodec.complete` → recipient
    gate in `CourierEnvelope.decode` → local receipt `ParcelUi.kt:209,276,290`.
    CLI: `ParcelCli.kt:247,282,297`.
- **Evidence level**: CODE; PURE `ParcelCodecTest` (21),
  `ParcelCodecTamperTest` (10), `ParcelScanStateTest` (18); SIM-HARN CLI PNG
  round-trip `ParcelCliHarnessTest` (3). No phone camera walk.
- **Boundary / gap**: encoding happened on the box only; no camera DEVICE row
  (`QUALITY-CONFIDENCE.md` §4). Entry refuses to open without a sharing
  identity (`MainActivity.kt:1268-1270`); camera is a convenience with a paste
  fallback (`ParcelUi.kt:347`). Frame auto-advance overwrites manual Back/Next
  every 400 ms and the pasted `path: text` CLI output needs hand-cleaning;
  no plain-text CLI frame mode (`failure-analysis.md`, "QR parcel entry needs a
  live session"). CLI `parcel` is in `usage()` but missing from the README
  canonical block.

## 9. Pad (shared line pad)

- **Where advertised**
  - CLI: `harness/Harness.kt:222,228` (`circle … pad put|del|show`),
    `:1885-1960` (put/del/show, `PadCore.view`).
  - App: `app/PadUi.kt:54-223` (card, key/text bounds, search),
    `app/CircleUi.kt` pad surface, `app/FlitEngine.kt:1026-1036` (`circlePadPut`,
    `circlePadDel`), `:546` (`PadCore.view` into state).
  - Core law: `protocol/circle/PadCore.kt:21-83` (`view`, `merge`, `padPutBody`,
    `padDelBody`); `protocol/ideas/padsearch/PadSearch.kt` (wired per
    `docs/ideas/PROGRAM.md`).
  - Receiving gate: `app/FlitCircleSync.kt:183-186,645-657`.
  - Docs: `docs/roadmap/circle-pad.md`, `docs/roadmap/pad-search.md`,
    `docs/PERFORMANCE.md` §7.4, `docs/QUALITY-CONFIDENCE.md` §3.
- **Reachable product flow (file:line)**
  - `PadUi.kt:207-223` (validated editor) → `FlitEngine.kt:1026-1036` →
    `FlitCircleSync.kt:650-657` (`padPutBody` / `padDelBody`) → `:637 post()`
    → signed event → `PATH_CIRCLE_SYNC` → `FlitCircleSync.kt:183-186` body gate
    → `PadCore.view` (`FlitEngine.kt:546`) → `PadUi.kt:196 rows()`.
  - CLI: `Harness.kt:1889-1906` → `PadCore.padPutBody`/`padDelBody` →
    `circle sync` route → `Harness.kt:1954-1960` fold.
- **Evidence level**: CODE; PURE `PadBodyTest` (16), `PadViewTest` (9),
  `PadMergeTest` (11), `PadCanonicalTest` (7) plus the parity layer
  (`QUALITY-CONFIDENCE.md` §2); partial DEVICE observation in the 2026-11-27
  walk (CLI pad line `1 line`, search `1 hit`; a phone vote in the CLI tally).
- **Boundary / gap**: the Circle feed rendered the pad event as
  `Unsupported circle event / pad` while the pad sheet showed the line — a
  display inconsistency, not data loss (`QUALITY-CONFIDENCE.md` §3,
  `failure-analysis.md` rank 9). Convergence/merge stay PURE. No secrets in a
  pad line; the event body is plaintext JSON at rest (`docs/SECURITY.md`).
  `PadCore.view` does not verify signatures; verification stays at the receiving
  route (`FlitCircleSync.kt:183-186`).

## 10. Receipts (keyed-drop delivery receipts)

- **Where advertised**
  - CLI: `harness/Harness.kt:222,227,237,254,1861-1877` (`circle receipt --sha
    SHA [--drop-id ID] [--host …]`).
  - App: `app/FlitEngine.kt:447-452` (`receiptBody`), `:1197-1211`
    (`postReceipt`), `:1257-1258` (mint only after a valid keyed landing);
    `app/CircleUi.kt:646-661,727,1349-1383` (verified receipt count),
    `app/FlitCircleSync.kt:177-182` (body gate), `app/FlitCircleHost.kt:174-178`.
  - Core: `protocol/circle/CircleCore.kt:368-394` (`receiptAuthors`),
    `validReceiptBody`; `protocol/circle/DropKeyCore.kt`.
  - Docs: `docs/roadmap/delivery-receipts.md`, `docs/roadmap/receipts-parity.md`,
    `docs/TESTING.md` §5, `docs/QUALITY-CONFIDENCE.md` §2/§3.
- **Reachable product flow (file:line)**
  - Valid keyed landing → `FlitEngine.kt:1257-1258` → `postReceipt` `:1205-1211`
    → closed `{dropId,sha256,keyId}` body `:447-452` → `FlitCircleSync.post()`
    `:637` → signed event → sync route → `FlitCircleSync.kt:177-182` gate →
    `CircleCore.receiptAuthors` `CircleCore.kt:383-394` →
    `CircleUi.kt:1383` count on the file card.
  - CLI: `Harness.kt:1869-1877` → `circleReceiptBody` `:1316` →
    `circleReceiptTarget` `:1340` (`keyId` from the signed drop event's
    `keyGen`) → sync route → `circleReceiptAuthors` `:1370`.
- **Evidence level**: CODE; PURE `ReceiptBodyTest` (12),
  `ReceiptTallyTest` (6), `ReceiptCanonicalTest` (6) plus parity layers;
  SIM-HARN `ReceiptCliTest` and app/CLI parity. No DEVICE receipt minting.
- **Boundary / gap**: in the partial walk only a direct peer send was made, so
  `circle receipt` refused with `no key id for drop`; no on-device receipt body
  or confirmation count was captured (`QUALITY-CONFIDENCE.md` §4). `keyId` is
  provenance only — a later rekey does not invalidate an earlier receipt
  (`CircleCore.kt:378-379`). There is no `landedMs` field and no new route
  (`docs/TESTING.md` §5).

## 11. Circle (join, sync, events, governance)

- **Where advertised**
  - Routes: `protocol/Protocol.kt:41-43` (`PATH_CIRCLE_JOIN`, `PATH_CIRCLE_SYNC`),
    `ServerCore.kt:424-425`, `ProtocolServer.kt:152-153`.
  - CLI: `harness/Harness.kt:222-231` (`circle <create|join|post|poll|vote|role|
    kick|leave|sync|file|receipt|pad>`).
  - App: `app/CircleUi.kt` (feed, composer, member sheet),
    `app/FlitCircleSync.kt:288-393` (route adapters), `:1054,1096` (`fresh`,
    `fanout`), `app/FlitCircleHost.kt` (governance), `app/FlitCircleStore.kt`.
  - Core: `protocol/circle/CircleCore.kt`, `CircleAuthority.kt`, `CircleEvent.kt`,
    `DropKeyCore.kt`, `PadCore.kt`; `protocol/model/CircleWire.kt`.
  - Docs: `docs/circle.md`, `docs/roadmap/00-plan.md`, `docs/roadmap/*circle*`,
    `docs/QUALITY-CONFIDENCE.md` §2/§3/§4, `docs/completions/2026-11-26-three-node-baseline.md`.
- **Reachable product flow (file:line)**
  - UI/CLI action → `FlitEngine.kt:1014-1064,1403` or `Harness.kt:1125,1636`
    → `FlitCircleSync.kt:637 post()` / `:1096 fanout()` →
    `ProtocolClient.kt:227 circleJoin()` / `:237,244 circleSync()` →
    `PATH_CIRCLE_JOIN` / `PATH_CIRCLE_SYNC` → `ServerCore.kt:424-425` →
    `FlitCircleHost.kt` admission/fold → `FlitCircleSync.kt:1054 fresh()` →
    `FlitCircleStore.kt` → `CircleUi.kt` render.
  - JOIN proof gate: `Protocol.kt:72` (`HEADER_CIRCLE_CERT`),
    `ServerCore.kt` circle route → `CircleAuthority` fold gate →
    `CircleCore` reservation.
- **Evidence level**: CODE; PURE `CircleCoreTest` (12),
  `CircleHardeningTest` (14), `CircleAuthorityTest` (16), `JoinProofTest` (15),
  `FlitCircleStoreTest`/`FlitCircleSyncTest`/`FlitCircleHostTest`; SIM-HARN
  `CircleHarnessTest` (18) over production routes; DEVICE for **exactly** the
  three-identity 2026-11-26 baseline and a narrower 2026-11-27 partial walk.
- **Boundary / gap**: no mesh larger than three identities and no second
  physical phone; general multi-peer outbound fan-out is test-evidenced only,
  while one-peer phone→CLI fan-out has a narrow DEVICE row at
  `docs/TESTING.md` §6 (`QUALITY-CONFIDENCE.md` §3); replay state is process-local and the JOIN proof
  is single-use in-process only (waiver W-02); no remote revocation of a past
  drop. Pad events in the feed are the recorded UX inconsistency (§9).

---

## 12. Sub-capabilities and drifted advertisements

These are advertised fields/flags that sit inside the capabilities above. They
are listed separately because their flow status differs from the parent.

| Advertised item | Where | Flow status | Decision / gap |
| --- | --- | --- | --- |
| `downloadViaRelay` | `ServerCore.kt:182`; read at `:1185-1192`; set `true` only in `protocol-test/DownloadRouteTest.kt:105` | No production host sets it; no app or CLI flag changes it | **See §13 — no flow and no current-slice decision** |
| `expiresAtMs` on `DownloadGrant`/`DownloadListResponse` | `docs/CONTRACTS.md:2856-2859`; `docs/SECURITY-WAIVERS.md:326,338` | Absent from `protocol/model/Model.kt:95-113`; `protocol-test/DownloadClientTest.kt:108` asserts it is absent | Decided removal: an unenforced expiry was not advertised; docs still describe it — doc drift, not an open design question |
| Delegate `downloadGrant(token)` returning `Allow` | `ServerCore.kt:112-118`; `DownloadGrant.kt:14-32` | No production delegate returns `Allow`; the CLI host uses `downloadGrantByDefault = true` (`DownloadCli.kt:263`) | Contract §27.2 defines the outcome; only the default catalogue path is exercised in the slice |
| `DownloadCode` (`flit://get?…`) | `core/DownloadCode.kt:54`; parsed at `DownloadCli.kt:100-104,114-116` | Consumer exists; slice 1 has no producer/QR output — `host` prints a plain URL (`DownloadCli.kt:296`) | Decision recorded in `CONTRACTS.md §27.3`: token entry is manual, QR changes skipped |
| `onDownloadServed` | `ServerCore.kt:124`, invoked at `:1328` | No production delegate consumes it | Declared as a telemetry hook in source; no product flow or recorded decision found for a consumer |
| CLI trust flags in help | `Harness.kt:99,772-775` vs `usage()` `:207-231` | Flags work in `serve`; help omits all four | Recorded UX gap (`failure-analysis.md`, "Trust gates have no onboarding path") |
| `courier` / `parcel` in README canonical command block | `harness/CourierCli.kt:134`, `ParcelCli.kt:87` vs `README.md:225-233` | CLI commands work, README block omits them | Recorded gap (`failure-analysis.md`, "CLI discoverability") |

## 13. Flagged: advertised with no product flow

No flow **and no recorded decision**:

- **`downloadViaRelay`** (`protocol/server/ServerCore.kt:182`, effect at
  `:1185-1192`). It is a runtime switch that lets download requests arrive over
  a pipe/relay origin instead of a literal LAN IP. No production caller sets it
  (`harness/DownloadCli.kt:253-265` builds `ServerConfig` without it), so it is
  always false outside a unit test (`protocol-test/DownloadRouteTest.kt:105`).
  `docs/CONTRACTS.md` §27 does not define it. The only mention is in the
  **superseded** option analysis at
  `docs/roadmap/failure-analysis.md:195`, and `docs/SECURITY-WAIVERS.md` W-08
  says relay traffic is a separate opt-in not in the LAN-only scope. That is a
  historical option statement, not a current-slice decision about the flag.
  Treat the flag as an unresolved advertisement: either wire it with a caller
  and a contract, or record an explicit out-of-scope decision.

- **`onDownloadServed`** (`ServerCore.kt:124`, invoked at `:1328`) is declared
  as a telemetry hook and no production delegate consumes it. It is not a flag,
  field or DTO, but it is an advertised seam with no flow and no recorded
  consumer decision (§12).

No flow, but a decision is recorded (not flagged as undecided):

- **`downloadApiEnabled`** — §1.
- **`PeerInfo.download` / `AnnounceMessage.download`** — §2.
- **`expiresAtMs`** — removed deliberately; a PURE test pins its absence (§12).
- **`DownloadCode` producer** — manual token entry in slice 1 (§12).

## 14. What this inventory does not establish

- No capability here is verified by a fresh build, test XML, assembly or device
  observation performed for this document.
- The download slice's source path is present, but its evidence statements in
  `docs/STATUS.md`, `CONTRACTS.md §27`, `TESTING.md §4.11` and
  `SECURITY-WAIVERS.md` explicitly withhold counts and a green result.
- A source-level flow is not a shipped flow. A recorded boundary is not a
  closed gap. Where the docs and source disagree, this inventory records the
  disagreement rather than choosing one as current truth.
