# Current state

Remote `master` is `efa24dc`, the last pushed commit before this wave. This state record and the failure analysis are
new additions to the tree. The latest tag is `v0.3.1`; source still declares
`0.3.1` with code `4`, and `v0.3.2` is planned in the docs but not tagged or
released.

The full rig is green: 463 protocol, 187 core, 257 app and 572 harness tests,
1,479 total, with zero failures, errors and skipped cases. The zero-skipped value is an observation with
`FLIT_HARNESS_HOME` unset; one harness gate also depends on POSIX file
attribute availability. Debug APK, release APK,
CLI install tree and CLI zip all build successfully. That result is the last
recorded four-module XML and predates the planned host-side download slice; no
rig run, assembly or artifact exists for the slice at this record. Earlier
totals (778 and below) are historical.

### Interactive shell — W4 status

The interactive shell's W4 slice (circle, courier, parcel, relay, QR and gates) is
in source as `:harness` seams under `app.flit.share.harness.shell`, with an installed
`flit` launcher beside `flit-cli` and one shared JDK 21 gate. The one-shot `flit-cli`
command surface is unchanged. Launcher and registry shapes are source facts (CODE);
the shell seam tests are in-memory (PURE). The fresh four-module `--rerun-tasks`
XML recorded in `docs/TESTING.md` includes the shell cases.

The installed main registers the builtins, discovery, `list`/`get`, `send`/`serve`,
`host`/`ticket` and every W4 group token; group routing is covered by in-memory
dispatch tests. Bare `trust` and `receive` are routed. `send --relay host:port --token T`
now sends through a self-hosted blind pairer to a receiver named by its 64-hex
fingerprint; the CLI has the same relay send route. A PTY smoke is recorded in
`docs/TESTING.md` §4.12 (SIM-HARN); no DEVICE row is produced by this wave. Shell
output makes no version or tag claim.

The boundaries that remain are recorded rather than advertised: prepare gates are
hardcoded off in `DownloadCli.host`, Bluetooth onboarding stays in `:app`, no remote
part list is exposed, `circle rekey` has no command, peer removal is a boundary, and
no send, download, listen, trust or relay action is automatic. Cancellation sends no
bytes. A stopped host child may hold its sockets until JVM exit. The registry exposes
`resolve`, `all`, `available` and `completions` but no `stopAll` seam: teardown is the
discovery collector's `stop()` and the host runtime's `stop()` at shell exit. Relay
send is proven only in an in-process/harness pairer and a box-only two-process walk;
no phone-to-phone relay walk is recorded. No security proof and no new trust
guarantee is claimed; this status is not a completion or release record.

## Shipped capability

The phone app and `flit-cli` cover direct LAN transfer, BLE policy and carrier
decisions, discovery, resumable upload, per-drop content keys, delivery receipts,
Circle messages, polls, votes, roles, kicks, keyed file drops, the shared line
pad, courier handoff and QR air-gap parcels. The protocol module is JVM-pure and
holds the canonical bytes, body gates, authority rules, replay primitives,
envelope codecs and relay core.

The security wave landed prepare certificate and signature binding, sender-side
TLS peer pins, panic origin signatures, shared Circle authority, digest-keyed
JOIN proof single-use, expiry-aware replay retention, register admission gates,
relay policy, UDP announce admission, keyed-drop landing confinement, intake
caps and dependency upgrades. The 2027-01-12/13/14 source review found no P0 or P1 in the areas it
covered; the closeout stays open pending the device walk and the durable-state
decision.

## Evidence boundary

Evidence is CODE, PURE and SIM-HARN. No DEVICE evidence exists for the security
wave. The last on-device walk covered install, launch and render, plus a partial
feature walk over one phone and one CLI peer: join, messages, file landing,
pad search, poll and vote. The phone currently installed holds an earlier
`v0.3.1` build from before the security wave.

No security proof is claimed. Trust gates remain opt-in and off by default for
v2.2 compatibility. Pin and replay state are process-local; there is no durable
pin store or durable replay ledger. No desktop GUI exists. No compile, test,
assembly or device evidence exists for the planned host-side download slice.

## Known gaps under analysis

A host-side download service is in its first implementation slice (PC host),
planned and in progress, not shipped. The slice specifies two Flit-only GET
routes (`/api/flit/v1/download/list`, `/api/flit/v1/download/file`), the headers
`X-Flit-Download-Token` and `X-Flit-Download-Sha256`, a default-off gate and a
'bounded catalogue. `downloadApiEnabled` stays false and keeps meaning only the
v2.2 browser API capability. The two routes, the protocol client methods, the
`host`/`list`/`get` CLI commands and their test classes are in source; no fresh
XML, assembly or device result exists for them at this record. Phone hosting
is a later slice. Contract: `docs/CONTRACTS.md` §27; CLI syntax and exit codes:
`docs/OPERATIONS.md` §2.5; planned test classes: `docs/TESTING.md` §4.11.

The earlier state is historical: the app could serve an active sharing session,
but no stable PC- or phone-hosted download surface let another device fetch
files without an accompanying send flow, and the existing download API was
disabled by default and was not a product feature. No shipped build yet carries
a download surface.

Other open items are recorded in `docs/QUALITY-CONFIDENCE.md` and
`docs/roadmap/security-hardening.md`: durable trust anchors, restart-safe replay
memory, adversarial campaign and advisory scan, and a device walk for the
security wave.

Desktop work remains parked behind Gate 0. The planned pin set is Kotlin
`2.4.21`, Compose Multiplatform `1.12.2` and Android Compose BOM `2026.09.00`,
subject to a configuration run and a single resolved Compose set. `flit-cli`
remains the Linux companion.

## Next sequence

1. Finish and verify the first host-side download slice against
   `docs/CONTRACTS.md` §27; it is in implementation, not shipped.
2. Decide which failures are product gaps, which are evidence gaps and which are
   deliberate scope boundaries.
3. Implement only changes with bounded surface and clear tests.
4. Install the current release APK on the phone and walk the security-sensitive
   flows with a CLI peer.
5. Decide whether durable pin and replay state is required before calling the
   security closeout complete.
6. Publish `v0.3.2` only after the rig and device evidence agree.
