# Security waivers — residual limitations record

This record lists limitations that remain in the tree at the 2027-01-14 release
consolidation point and the in-progress host-download slice. Each entry states
the control present in source, the risk that remains after that control, an
estimate of likelihood and impact, the change that would close the entry, the
role that owns that change, and the condition under which the entry expires.

Recorded: 2027-01-15 for all entries below. The dates attached to evidence in
each entry are the dates of the source and test observations, not the date of
this record.

This document is not a security proof. A passing test asserts the enumerated
inputs supplied to it; it does not show that no other input breaks the path,
that a dependency has no unpublished advisory, or that an out-of-band
fingerprint exchange was not subverted. The evidence labels are those in
`docs/QUALITY-CONFIDENCE.md` §1: CODE is source reading, PURE is a JVM-only test
of a rule or reducer, SIM-HARN is an in-process run over production endpoints,
DEVICE is an observation on physical hardware with an attached log. The
weakest label governing a claim is the one recorded. The last full four-module
XML records 1,458 cases (463 protocol, 187 core, 257 app, 551 harness) with zero
failures, errors and skipped cases; it predates the host-download slice, so no
case count for that slice is asserted here. No absolute security claim is made
for any entry.

## Register

| ID | Limitation | Current evidence | Closes on |
| --- | --- | --- | --- |
| W-01 | No durable pin source | CODE, PURE, SIM-HARN; no DEVICE | Durable DER pin store hydrated at startup |
| W-02 | No restart-safe replay state | CODE, PURE; no DEVICE | Persisted replay store with atomic reservation |
| W-03 | Process-local gate, announce and relay state | CODE, PURE, SIM-HARN; no DEVICE | Bounded durable admission and backoff state |
| W-04 | No DEVICE walk on the current build | CODE, PURE, SIM-HARN | Dated hardware walk on the shipped build |
| W-05 | No advisory report | Pin-set change only | Dated scan artifact with dispositions |
| W-06 | Trust gates opt-in and off by default | CODE, PURE, SIM-HARN | Default-on profile or accepted open-roster model |
| W-07 | Token-only download authorization with client pin | CODE, PURE, SIM-HARN | Expiry plus caller binding, or accepted bearer model |
| W-08 | LAN-only download scope | CODE, PURE | Interface binding or accepted scope boundary |

## W-01 — No durable pin source

**Current control.** `TlsIdentity.PinCache` is a bounded, access-ordered LRU of
512 entries with a protected tier and a `UNVERIFIED_PIN_QUOTA` marker ring
(`protocol/.../tls/TlsIdentity.kt:188-207`, `:297-324`). `pinVerified` and
`verifyWithCertificate` promote an entry; a bare `verify` after eviction or
restart returns false (`docs/SECURITY.md:1739-1742`). Persisted rows carry
fingerprints only — `FlitRoster.Pinned` (`app/.../FlitRoster.kt:11-19`) and
`FlitKnown.Device.fingerprint` (`app/.../FlitKnown.kt:34`) — not certificate
DER. Every production ingress re-pins from a certificate in the event or
header. Evidence: CODE; PURE `TlsIdentityTest`, `PinCacheTest`,
`PeerIdentityPinTest`; SIM-HARN prepare binding over production endpoints. No
DEVICE row. This is Gap 5 and Wave S1 of `docs/roadmap/security-hardening.md`,
recorded there as landed in part.

**Residual risk.** Verified pin state exists only for the life of the process.
After a restart, or after a flood of more than 512 distinct pins evicts an
entry, a bare fingerprint check cannot distinguish a previously verified peer
from a new untrusted one. Paths that fall back to certificate-in-hand still
re-verify; paths that rely on a cached bare pin refuse. The presented
certificate never rotates a pin, so a request cannot promote itself by
supplying its own DER. Absence of an entry after eviction plus a wiped source
is indistinguishable from an untrusted peer. The out-of-band fingerprint
exchange remains the root of trust and is not proved by these tests.

**Likelihood / impact.** Likelihood: medium on a long-running host, on restart,
or under a pin flood. Impact: medium. The protected path fails closed and
refuses, which preserves the gate but costs availability; the unpinned legacy
path stays unauthenticated by design. No remote action follows from cache loss.

**What closes it.** Add a bounded durable pin source that carries certificate
DER bound to its own digest, written only after verification against an
out-of-band fingerprint from QR pairing or an explicit trusted-device action.
Hydrate `PinCache` from that source at startup and consult it on an LRU miss;
remove from both layers on `forgetPin`; allow rotation only on out-of-band
confirmation, never from a presented certificate. Keep gate decisions reading
persisted rows as required by `docs/roadmap/trust-gate-cert-binding.md:32-34`.
Add PURE cases for hydration after clear, eviction resolution, removal from
both layers, rotation refusal and restart reconstruction, plus a SIM-HARN case
that reloads a pin store in-process.

**Owner role.** Protocol/core security owner for the pin-source port and the
cache interaction; app owner for the persisted adapter; integrator for the rig
inventory re-baseline in the same change as the source additions.

**Expiry condition.** Expires when a durable DER pin store is on disk, hydrated
at startup, with the PURE and SIM-HARN cases above recorded and the rig green
against fresh XML. It does not expire by calendar date alone.

## W-02 — No restart-safe replay state

**Current control.** `CircleCore` reserves ids in a bounded in-process set of
`MAX_SEEN = 4096`, with a reserved-until deadline so a flood of fresh ids cannot
evict a live record; a full set returns `Decision.Full` instead of admitting a
newcomer (`protocol/.../circle/CircleCore.kt:32-37`, `:87-147`). The JOIN proof
digests are domain-tagged and retained for
`REPLAY_WINDOW_MS + CLOCK_SKEW_MS`, so a captured proof re-signed under a new
event id is refused as `join proof replay` while the process keeps its state
(`:649-685`). `PanicCore` uses its own process-local set with FIFO eviction
(`protocol/.../panic/PanicCore.kt:27`, `:156`). The five-minute bucket grid is
a stateless backstop. Evidence: CODE; PURE `ReplayBoundaryTest` (5),
`JoinProofTest`, `CircleHardeningTest`. No DEVICE row. This is Gaps 3 and 4 of
`docs/roadmap/security-hardening.md`, recorded there as landed in part.

**Residual risk.** All reservation state is lost on restart, and two hosts or
two installs do not share a history. A proof or a signed event captured on the
wire can be replayed after a restart inside its time window because the
previous decision no longer exists. A local attacker with filesystem or root
access can edit or wipe any state that is added. Clock manipulation outside
the five-minute tolerance and throughput above the harness campaign are not
covered. Bounded memory is demonstrated; absence of replay after the retention
window is not.

**Likelihood / impact.** Likelihood: medium. Capturing a proof needs on-path
presence, but restarts are routine. Impact: high for Circle membership
integrity, because a replayed JOIN can claim membership under a different
event id; medium for duplicate event handling. The bucket bounds the JOIN
window to roughly five minutes.

**What closes it.** Introduce a replay-store port with an atomic
`checkAndReserve(id, nowMs)` operation and an in-memory default that preserves
current decisions, then wire a persisted adapter keyed by id, pruned by
timestamp and bounded in row count through `ServerCore`. When durable mode is
selected and the store is unavailable, the route refuses rather than silently
reverting to process memory. Add PURE cases for reservation across two
reconstructed gate instances, pruning, concurrent reservation, refusal strings
and precedence; add SIM-HARN cases with two hosts sharing one store and with a
host reconstructed over a persisted store.

**Owner role.** Protocol owner for the port, the reducer and the route wiring;
app owner for the persisted adapter; integrator for the rig inventory update.

**Expiry condition.** Expires when the durable store is wired with pruning and
row bounds, the two-host reconstruction case is green, and the rig inventory
is re-baselined from fresh XML. A design record or a moved test case does not
close it.

## W-03 — Process-local gate, announce and relay state

**Current control.** `TrustGate` is a pure function over caller-supplied stores
and holds no state of its own (`core/.../TrustGate.kt`). `AnnounceAdmission`
refuses malformed, non-64-hex, `manual@` and self announces, out-of-range ports,
aliases over 64 chars, off-link source IPs, a repeat inside one second and a
new peer when the 256-entry caller map is full; a throwing map fails closed
(`core/.../AnnounceAdmission.kt:56-223`). `FlitEngine.decideAnnounce` and
`admitAnnounceForIngest` run it before ingest, while
`UdpDiscovery.AnnounceAdmission` keeps its injected clock and recent-seen map
in process memory (`protocol/.../UdpDiscovery.kt:220-340`).
`RelayCore` keeps wrong-token backoff, the 1024-ticket park cap and the 300 s
park TTL in process memory (`protocol/.../relay/RelayCore.kt:104-155`,
`:182-225`, `:280-298`); the relay has no storage and both peers must be live.
The courier handoff map, announce registry and verification marker ring are
process-local and cleared on restart (`docs/SECURITY.md:1822-1823`, `:1778`).
Evidence: CODE and PURE `AnnounceAdmissionTest` (27), `UdpDiscoveryTest` (15),
`RelayCoreTest` (20), `FlitEngineTest`; SIM-HARN `RelayServerTest`. No camera or
radio walk.

**Residual risk.** Admission replay suppression and relay backoff counters
reset on restart. A hostile LAN peer can repeat an announce or retry tokens
without inheriting previous penalties. Relay pairing history and parked state
are not persisted. Courier `handed` outcomes and verification markers are lost
on restart; these affect reported status and local bookkeeping, not signature
authority, and are documented as local-only rather than signed or gossiped.
The one shared relay token is a per-relay secret, not a per-peer access list.

**Likelihood / impact.** Likelihood: medium to high on a shared LAN where a
peer can restart the host or the relay. Impact: medium. Gate decisions that
use persisted pin and known lists still apply; what weakens is recent-seen
suppression and backoff, plus the accuracy of local status after restart.

**What closes it.** Put announce recent-seen entries and relay backoff counters
behind a bounded durable store with the same fail-closed rule used for the
replay and pin sources, and add PURE and SIM-HARN cases that restart the host
and assert the penalties carry over. Decide explicitly whether courier handoff
status must survive restart; if it stays local-only, keep the boundary stated
in `docs/SECURITY.md` rather than presenting it as durable delivery evidence.

**Owner role.** Core owner for the pure admission definitions; app owner for
the persisted recent-seen store; relay owner for backoff persistence; docs
owner for the courier status boundary.

**Expiry condition.** Expires when announce suppression and relay backoff are
shown to survive a process restart in a bounded durable store with recorded
cases. The courier handoff projection expires only if it is either made
durable with evidence or formally retained as a local-only boundary in the
shipped documentation.

## W-04 — No DEVICE walk on the current build

**Current control.** Evidence for the security closeout and the host-download
slice is CODE, PURE and SIM-HARN only. The on-device rows in `docs/SECURITY.md`
belong to earlier observations: the 2026-11-24 relay kill/resume walk, the
2026-11-26 three-node baseline walk and a QR v2 paste log. The rig has one
phone and no second phone, camera-capture rig or radio measurement path, so no
two-phone mesh, real RFCOMM, Wi-Fi Aware, camera QR or battery row is recorded
for the current build. The 1,458 XML is a JVM and in-process inventory with no
hardware measurement (`docs/SECURITY.md:11`, `:1857`).

**Residual risk.** Phone lifecycle behavior, real Wi-Fi and Bluetooth radio
paths, ARP or DNS redirection on a phone, camera frame capture, thermal and
battery behavior, notification and lock-screen presentation, and two-phone
mesh hops stay unverified on the build being shipped. An in-process TLS pipe
does not reproduce a phone's network stack. Absence of a DEVICE row means the
claim is limited to the label actually held.

**Likelihood / impact.** Likelihood: high that device-specific behavior differs
from the in-process observations. Impact: high for any claim of device
readiness; the impact on shipped behavior is bounded by not making that claim.

**What closes it.** Run the walk planned in `docs/roadmap/device-walk-2027-01.md`
or its equivalent against the exact shipped build, with the second phone,
radio paths and camera capture it requires, attach logs per flow, and add the
resulting DEVICE rows to the evidence-at-a-glance table in `docs/SECURITY.md`.
Rows that need hardware absent from the rig stay marked not verified.

**Owner role.** Device-walk owner and QA lead with the required hardware;
integrator records the dated evidence and updates the status documents.

**Expiry condition.** Expires per flow when a dated DEVICE observation on the
exact shipped build exists with an attached log for that flow. It does not
expire for the whole document at once, and no calendar date substitutes for a
walk.

## W-05 — No advisory report

**Current control.** `gradle/libs.versions.toml:1-16` pins Bouncy Castle 1.87
in place of 1.81.1, Netty 4.2.21.Final with a root resolution strategy forcing
every `io.netty` module to at least 4.2.18.Final, slf4j 2.0.17 and an aligned
`kotlin-reflect`. This is a pin-set change, not an advisory report: no
published scan, dated report, pin-set record or disposition list exists in
`docs/` (`docs/SECURITY.md:1711-1718`). `.github/workflows/rig.yml` runs test
and assembly tasks only. This is Gap 6 and Wave S4 of
`docs/roadmap/security-hardening.md`, recorded there as open.

**Residual risk.** Advisories affecting the resolved runtime dependency set may
be present without a recorded disposition. A clean dependency resolution says
nothing about advisories not yet published, and the absence of a report means
there is no dated snapshot to compare later builds against. The PURE hostile
cases that exist cover enumerated inputs only and do not substitute for a scan.

**Likelihood / impact.** Likelihood: medium, since advisories on these
libraries are published periodically. Impact: high if an advisory applies to a
dependency that is on the shipped runtime path and reachable from an exposed
route.

**What closes it.** Add a scheduled advisory scan of the resolved runtime
dependency set, publish the dated report as an artifact, record the pin set it
was taken against, and review each finding as an upgrade or a written waiver
with a reason. A finding with neither disposition leaves the gate open. The
report is a point-in-time artifact and is not re-labelled as CODE, PURE,
SIM-HARN or DEVICE evidence.

**Owner role.** CI owner for the scan workflow and artifact; security owner for
triage and dispositions; integrator for retention and the rig inventory update.

**Expiry condition.** Expires when a dated advisory report with its resolved
pin set and a disposition for every finding is attached and the rig inventory
is re-baselined. Each new report starts a new snapshot; a clean one does not
carry a property forward to future builds.

## W-06 — Trust gates opt-in and off by default

**Current control.** `TrustGate.Config` defaults `onlyTrusted` and `qrOnly` to
false, and `ServerConfig.requirePrepareCert()` defaults to false
(`core/.../TrustGate.kt:43-47`, `protocol/.../ServerCore.kt:124`). The CLI
`--only-trusted` and `--qr-only` flags are off by default and auto-accept an
incoming offer only while both prepare gates are off (`README.md:214`,
`:237-240`). The download service is off unless `shareDir != null`,
`downloadGate()` is true and a non-blank token supplier value exists, with
`downloadGate()` defaulting to false (`protocol/.../ServerCore.kt:166-172`,
`:1173-1176`). These defaults preserve v2.2 interoperability. Evidence: CODE
and PURE `TrustGateTest` (15), `ProtocolRefusalTest` (22), `DownloadRouteTest`;
SIM-HARN prepare binding over production endpoints.

**Residual risk.** With both prepare gates off, the fingerprint declared in
`PeerInfo` is not checked against a presented certificate, and an unmarked
v2.2 sender passes. The header proves possession of a key pair once enabled;
it does not prove that the certificate was provisioned out of band. The open
roster is the documented default and is not presented as a trusted mode. An
operator who enables one gate on one path still leaves other paths on their
own defaults.

**Likelihood / impact.** Likelihood: high in the default configuration when an
untrusted peer is on the same LAN. Impact: high for the accept decision at a
prepare route, since identity rests on an unverified declared value in that
mode. The exposure is a stated compatibility choice, not a bypass of a control
claimed to be active.

**What closes it.** Enable the gates in a deployment where every peer has an
out-of-band fingerprint, or add an explicit trusted-only profile that turns
them on together while leaving a separate compatibility profile for v2.2
senders. Closing the entry requires the profile to be wired in the app and CLI
and its behavior recorded with PURE and SIM-HARN cases.

**Owner role.** Product owner for the default profile decision; app and CLI
owners for wiring; security owner for the documented boundary.

**Expiry condition.** Expires when a build that no longer needs v2.2
compatibility ships with the gates on by default, or when the open-roster mode
is formally retained as the product trust model with this limitation in the
user-facing documentation. It does not expire because a gate exists in source
but is left off.

## W-07 — Token-only download authorization with client pin requirement

**Current control.** The download routes are Flit-only and add no v2.2 status
or byte shape. The server opens them only when `shareDir`, `downloadGate()` and
a non-blank token supplier all hold (`protocol/.../ServerCore.kt:166-172`,
`:1173-1176`). `DownloadToken` mints 22-character unpadded base64url from 16
random bytes and compares with `MessageDigest.isEqual`
(`core/.../DownloadToken.kt:23-50`); a wrong-token bucket of 10 failures per
60 s is bounded at 4096 entries, and malformed tokens get 400 while bad or
missing ones get 403 (`ServerCore.kt:1191-1224`, `:237`). `DownloadCatalogue`
confines names to `shareDir`, refuses traversal, separators, controls and
symlinks, and caps 20 files at 256 MiB each. `downloadFile` emits bytes only
when status is 200 and the body digest equals both the catalogue row and
`X-Flit-Download-Sha256`, and the client passes `expectServerFp` so the TLS
peer is pinned before any request byte (`protocol/.../ProtocolClient.kt`).
Refusals do not echo the token, body, absolute path or full fingerprint.
Evidence: CODE. `DownloadCatalogueTest`, `DownloadRouteTest`,
`DownloadClientTest`, `DownloadTokenTest`, `DownloadCodeTest` and the two
harness fetch/refusal cases are authored in source, but no fresh XML, rig run,
assembly or DEVICE row is recorded for them here; established level CODE.

**Residual risk.** Authorization is a bearer capability. Whoever holds the
token can list and fetch from the bound folder while it is valid; the token is
handed out of band as text or a scan and can be copied. The catalogue row has
no expiry field, so slice 1 does not enforce a
token lifetime. There is no server-side binding of a token to a caller
fingerprint and no per-peer access list; revocation is a token change. The
client pin authenticates the server to the client, not the caller to the
server. `--http` leaves the legacy unpinned path available when no pin is set.

**Likelihood / impact.** Likelihood: medium, because the token is shared by
design and can leak through a saved message, a scan or a log line. Impact:
medium to high: read access to at most 20 files of 256 MiB each inside the
shared folder, with no remote action beyond reading. Guess resistance is
provided by 128 bits of entropy and the wrong-token backoff.

**What closes it.** Add an enforced token-expiry field and rotation, and
a server-side caller-binding option that requires a pinned peer fingerprint in
addition to the token. Keep the confining catalogue, digest check and
no-echo refusal rules unchanged. If bearer semantics are kept, state them in
`docs/SECURITY.md` together with a rotation procedure and a rule that tokens
are not logged.

**Owner role.** Protocol owner for server-side expiry and caller binding; core
owner for the token and code schema; CLI and app owners for token handling and
log hygiene; docs owner for the bearer-capability statement.

**Expiry condition.** Expires when a non-bearer path with expiry and caller
binding lands with PURE and SIM-HARN cases and a green rig, or when bearer
semantics are explicitly accepted in the shipped documentation with a stated
rotation procedure. A token being hard to guess does not close it.

## W-08 — LAN-only download scope

**Current control.** `DownloadCode.parse` requires a literal LAN address using
the `isLanAddress` rule from `Qr.kt` and rejects off-LAN hosts, bad ports,
wrong fingerprint shapes and invalid tokens (`core/.../DownloadCode.kt:12`,
`:42-101`). The CLI host prints a LAN URL at startup. The host keeps the
folder confined through `DownloadCatalogue` and requires the token and the
optional client pin described in W-07. No account, cloud, relay or host field
exists in the code, and the v2.2 routes are unchanged. Evidence: CODE and PURE
`DownloadCodeTest` off-LAN rejection and `DownloadCatalogueTest` confinement;
no real-LAN or DEVICE observation.

**Residual risk.** An address-range check is a scope limit, not network
isolation. Any device on the same broadcast domain, a rogue access point or a
peer on a misconfigured segment can reach the listener and attempt the token.
The app does not bind to a specific interface or enforce a segment allow-list.
A passive observer on the path can still see IP, timing and byte counts, as in
the existing LAN threat model (`docs/SECURITY.md:42`, `:58`). Relay traffic is
a separate opt-in path and is not part of this scope.

**Likelihood / impact.** Likelihood: medium on shared or guest LANs. Impact:
medium, bounded by the folder caps, the token gate and the read-only nature of
the routes. The residual is exposure surface, not arbitrary file access.

**What closes it.** Bind the listener to loopback or an explicitly selected
interface where the carrier allows it, add a per-interface allow-list, and
retain the token and pin requirements on the remaining path. Where binding is
not available, keep LAN-only as a documented scope boundary and state the
exposure it does not remove. A real-LAN observation with an attached log would
raise the evidence label above PURE.

**Owner role.** CLI and app owners for listener binding and interface
selection; docs owner for the scope statement; security owner for the boundary
review.

**Expiry condition.** Expires when interface binding or an allow-list is
implemented with tests and a real-LAN observation is recorded, or when
LAN-only is formally retained as a scope boundary with the residual stated in
`docs/SECURITY.md`. It does not expire because an address parser rejects
off-LAN values.
