# Current-build device walk — 2027-01 (plan)

This file is a plan. No walk has been performed under it. No observation,
screenshot, log excerpt, landed hash, exit code or state-file row is recorded
here as a result. Every evidence row in this document is **not verified** until
it is captured in a run on the build described below. A row is not promoted by
the passing of a date, by an earlier completion note, or by a test that only
exercises the seam.

An observation becomes DEVICE evidence only when it is captured in this run's
phone logcat or UI output, or in CLI output/state files tied to the same
phone-centred walk. A CLI-only exercise with no phone observation stays
SIM-HARN. A pure function or a compile-time fact stays CODE or PURE. Where
several labels apply, the weakest governs what may be asserted. These are the
rules in `docs/roadmap/03-quality-gates.md` §Code and tests; the label
definitions used here match `docs/TESTING.md`.

The 2027-01-12/13/14 security-wave notes record CODE, PURE and SIM-HARN only
and explicitly no DEVICE evidence. This plan does not convert those layers into
device results. The prepare-gate, JOIN-proof, pin and Circle-authority lines
named below come from the source in this worktree; the walk must record the
exact text actually emitted and record the timestamped absence of a line that
was expected but did not appear. There are no slogans in this document and no
claim that any flow has passed.

## 1. Rig, build and preconditions

### 1.1 Nodes

| Node | Surface | Identity and state |
| --- | --- | --- |
| A | physical Android phone, Flit app | `flit-identity.p12` in app `filesDir`; `FlitCircleStore` under prefs `flit`; Known devices and pinned roster on the phone |
| B | box, one-shot `flit-cli` | `FLIT_HARNESS_HOME=/tmp/opencode/walk-b`, holding `identity.p12`, `circle.state`, `courier.state`, `courier-bag/` |
| C | box, one-shot `flit-cli` | `FLIT_HARNESS_HOME=/tmp/opencode/walk-c`, a separate home and identity |
| H | box, download `flit-cli host` | `FLIT_HARNESS_HOME=/tmp/opencode/walk-host`, share folder `/tmp/opencode/dl-share` |

B, C and H must never share a harness home, and none may share one with a
`serve` process. A shared home is the failure recorded in `docs/TESTING.md` §8
that made an earlier peer-side confirmation ambiguous; discard any observation
made under that condition and rerun the step. Use one shell per home and export
`FLIT_HARNESS_HOME` explicitly before every CLI command in this plan.

### 1.2 Build and environment capture

Every shell that runs `flit-cli` must first load JDK 21:

```bash
source /home/szszszs/flit/env.sh
```

The ambient `java` on this rig is 1.8 and the launcher exits immediately without
this step. Before Flow 1, reinstall the CLI from the current build with
`./install-cli.sh --zip harness/build/distributions/flit-cli-0.3.1.zip`.
Record `sha256sum ~/.local/lib/flit-cli/lib/harness-*.jar` and the zip digest,
not just the static launcher script. Confirm `--help` lists `host`, `list`,
`get`, `courier`, `parcel`, `circle receipt` and `circle pad`; if any is absent,
Flows 4, 6, 7, 8 and 9 stay not verified.

Record the installed artifact and the environment before the first flow. Do
not quote any value not read in this run. The values printed by the commands
below are the only ones that may enter the evidence note.

```bash
sha256sum <installed-apk>                              # read before adb install
adb install -r <installed-apk>
adb shell dumpsys package app.flit.share | grep versionName
adb shell dumpsys package app.flit.share | grep versionCode
adb getprop ro.product.model
adb getprop ro.product.device
adb getprop ro.build.version.release
adb getprop ro.build.version.sdk
adb devices
adb shell pidof app.flit.share
adb shell settings get global wifi_on
adb shell settings get global bluetooth_on
sha256sum "$(readlink -f "$(command -v flit-cli)")"    # CLI launcher under test
flit-cli | head -40                                    # confirm the command set
date -Ins                                              # host clock and time zone
adb shell date                                         # device clock
```

Current-build reference points only, each to be re-read in the run:
`app/build.gradle.kts` declares `versionName = "0.3.1"`, `versionCode = 4`,
`applicationId = app.flit.share`, minSdk 26, compile/targetSdk 36. The 2026-11-26
install smoke used a Redmi `M2101K7BNY` on Android 17 (SDK 37) with a different
APK digest; that earlier hash is not this run's build hash. `README.md` and
`docs/OPERATIONS.md` §2.5 currently describe the download host/list/get slice
as specified but absent from the shipped binary, while the harness source in
this worktree contains `host`, `list` and `get` in `main()` and `usage()`. The
`flit-cli | head -40` line decides which case applies: if those three commands
are absent, Flow 9 is **not verified** and is not run against this binary.

### 1.3 Log capture

Start the log capture before the first flow and keep it running through the
last one. All engine lines use the `FlitSend` tag (`FlitEngine.logLine`);
`FlitOpen` and `FlitBleRadio` carry open-file and radio warnings.

```bash
adb logcat -v threadtime -s FlitSend:I FlitOpen:W FlitBleRadio:W > walk-logcat.txt
```

### 1.4 Fixtures

Seed fixed files and record their byte counts and digests before they are sent:

```bash
mkdir -p /tmp/opencode/evidence /tmp/opencode/frames
printf 'full-walk-seed-1\n' > /tmp/opencode/walk-seed.txt
head -c 8192 /dev/urandom > /tmp/opencode/walk-8k.bin
sha256sum /tmp/opencode/walk-seed.txt /tmp/opencode/walk-8k.bin
```

Record the digest from `sha256sum` in this run. Do not reuse a digest from an
earlier document. For every refusal branch, record the exact reason line and
exit code; do not turn a refusal into a success by inference.

### 1.5 Precondition evidence rows

| # | Item | Command / surface | Expected observation | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| P1 | Installed artifact | `sha256sum <installed-apk>` then `adb install -r` | Digest read before install; install completes | CODE (artifact) / DEVICE (phone install) | not verified |
| P2 | Version | `dumpsys package app.flit.share \| grep versionName` | `versionName=0.3.1`, `versionCode=4` read on this device | DEVICE | not verified |
| P3 | Model and OS | `adb getprop ro.product.model`, `ro.build.version.release`, `ro.build.version.sdk` | Model, release and SDK read from this device | DEVICE | not verified |
| P4 | ADB state | `adb devices`, `adb shell pidof app.flit.share` | Device listed; app pid present after launch | DEVICE | not verified |
| P5 | Radio state | `settings get global wifi_on` / `bluetooth_on` | Starting values recorded before radio-sensitive flows | DEVICE | not verified |
| P6 | CLI launcher | `sha256sum $(readlink -f $(command -v flit-cli))` | Digest of the binary used for B, C and H | CODE | not verified |
| P7 | CLI command set | `flit-cli \| head -40` | `circle`, `courier`, `parcel`, and, if built, `host`, `list`, `get` appear in usage | CODE | not verified |
| P8 | Log capture | `adb logcat -v threadtime -s FlitSend:I FlitOpen:W FlitBleRadio:W` | `walk-logcat.txt` exists and spans first to last flow | DEVICE | not verified |
| P9 | Fixtures | `sha256sum /tmp/opencode/walk-seed.txt /tmp/opencode/walk-8k.bin` | Both digests and byte counts recorded here | CODE | not verified |
| P10 | Clock | `date -Ins`, `adb shell date` | Host and device clocks and time zone recorded | DEVICE | not verified |

## 2. Flow 1 — prepare gates

Exercise the phone gate and the box-receiver gate separately; they are distinct
prepare-time decisions, and neither is a transfer-phase check.

Phone gate. Keep Wi-Fi on and the phone's sharing surface up. Pin B as a Known
device through the QR-paired Known devices flow and leave C unpinned:

```bash
# phone: Options → "Only trusted devices can send me files" ON
# phone: Known devices → pair B's QR; record the exact scan line
adb exec-out screencap -p > /tmp/opencode/evidence/prepare-toggle.png
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli send <phone-ip>:53317 /tmp/opencode/walk-seed.txt --pin <phone-fp>
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli send <phone-ip>:53317 /tmp/opencode/walk-8k.bin
```

Expected observations: `scan: pinned <alias> (code verified via <kind>)` when B
is trusted; `offer from <alias> (<ip>): N file(s)` for B; `prepare declined:
NotTrusted <code12>` for unpinned C when `onlyTrusted` is on; `prepare declined:
QrUnknown <code12>` when the QR-only variant is on instead. The 12-character
code is a log label, not a certificate or pin. The trusted file lands
hash-exact under `/sdcard/Download/Flit/`; the untrusted file has no landing
row. The decision is by fingerprint at prepare time, not by IP.

Box-receiver gate (separate node, own home). `Harness.kt` `serve` now carries
the same gate flags and prints its configuration at startup:

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli serve --dir /tmp/opencode/walk-c-downs --only-trusted --pinned <B-fp>
# startup line: prepare gate: onlyTrusted=true qrOnly=false pinned=1 known=0
# from B, targeted at the box receiver:
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli send <box-c-ip>:53317 /tmp/opencode/walk-seed.txt
```

Expected: the box receiver prints `offer from ...` for B and `prepare declined:
NotTrusted <code12>` for an unpinned sender; no landing appears in
`/tmp/opencode/walk-c-downs` for the refused sender. Toggle the gate off and
repeat to confirm the same sender is then offered. The QR-only variant needs a
`--qr-only --known <fp>` receiver line and the `QrUnknown` refusal; a refusal
without that startup line is not evidence of the QR-only gate.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 1.1 | Trusted peer pinned | phone Known devices QR | `scan: pinned … (code verified …)` | DEVICE | not verified |
| 1.2 | Trusted offer accepted | B `send --pin` + phone log | `offer from …`, hash-exact landing | DEVICE | not verified |
| 1.3 | Untrusted offer refused | C `send` + phone log | `prepare declined: NotTrusted <code12>`, no landing | DEVICE | not verified |
| 1.4 | QR-only refusal | phone/CLI QR-only toggle | `prepare declined: QrUnknown <code12>` | DEVICE | not verified |
| 1.5 | Gate order and codes | `TrustGateTest`, `PeerIdentityPinTest` | CertAbsent → CertMismatch → NotTrusted → QrUnknown order | PURE | not verified |
| 1.6 | Box receiver gate | `serve --only-trusted --pinned` | startup gate line; accepted/refused offers | SIM-HARN | not verified |

## 3. Flow 2 — sender pin mismatch

Two different mismatches must be kept separate in the note.

Sender-side TLS pin. The `--pin` flag on `send` is the sender's anchor for the
receiver's leaf certificate (`SendTarget.expectServerFp`). A wrong pin is a
client-side refusal before any request byte is sent, so the phone must show no
`offer from` and no `prepare declined` for that attempt:

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli send <phone-ip>:53317 /tmp/opencode/walk-seed.txt \
  --pin 0000000000000000000000000000000000000000000000000000000000000000
# expected CLI: sent 0/1 …, "  FAIL walk-seed.txt: TLS peer certificate does not
# match the expected fingerprint"; exit code 3
# control: repeat with --pin <phone-fp> → sent 1/1, "  ok …"; phone logs offer from
```

The exact failure text comes from `TlsIdentity`:
`TLS peer certificate does not match the expected fingerprint` (no certificate
for the expected pin gives `TLS peer presented no certificate for the expected
pin`). Record the reason line, the exit code and the timestamped absence of a
phone prepare line.

Prepare declared/presented mismatch. `TrustGate` refuses a declared fingerprint
that differs from the certificate digest derived from the request body with
`prepare declined: CertMismatch <code12>`. The stock CLI sends its own identity
in both fields, so this branch cannot be emitted by the commands above. If a
client that declares a different fingerprint than it presents can be emitted on
this rig, capture its refusal line; otherwise record **not verified on device**
and leave the branch at PURE (`TrustGateTest`, `PeerIdentityPinTest`) and
SIM-HARN (`CircleHardeningTest`, `ProtocolRefusalTest`). Do not infer the line
from a source string.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 2.1 | Wrong sender pin refused | `flit-cli send … --pin <wrong>` | `FAIL …: TLS peer certificate does not match the expected fingerprint`, exit 3 | SIM-HARN (CLI) / DEVICE (absent phone line) | not verified |
| 2.2 | Correct pin control | `flit-cli send … --pin <phone-fp>` | `sent 1/1`, `ok …`, phone `offer from …` | DEVICE | not verified |
| 2.3 | Declared vs presented mismatch | crafted sender only | `prepare declined: CertMismatch <code12>` | PURE / SIM-HARN unless emitted here | not verified |

## 4. Flow 3 — signed JOIN

Found the Circle from the phone (Home → Circle → start) and record the circle
id, invite token, host fingerprint and the exact v3 QR URI shown on screen.
Confirm the URI has no `key` parameter:

```bash
adb exec-out screencap -p > /tmp/opencode/evidence/circle-invite.png
flit-cli parse-qr /tmp/opencode/evidence/circle-invite.png
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli circle join --host <phone-ip>:53317 --circle <ID> --invite <TOKEN> \
  --host-fp <host-fp printed by the app>
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli circle join --host <phone-ip>:53317 --circle <ID> --invite <TOKEN> \
  --host-fp <host-fp printed by the app>
```

The CLI mints the signed JOIN proof from its own identity; the phone host
recomputes it from host fingerprint, circle id, invite, joining fingerprint and
the five-minute bucket before admitting the member. Capture the phone lines
`circle host: join <fp12> — N event(s)` and `circle sync: +K event(s) from
<fp12>`, the CLI line `joined <ID>: N member(s), M event(s), key=…`, the three
fingerprint prefixes and the roster count on each node after both joins. Record
the host fingerprint used for `--host-fp` and confirm that an answer signed by
another fingerprint is not admitted; if no such answer can be emitted on this
rig, record not verified for that branch.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 3.1 | Founding QR and URI | phone Circle start + `parse-qr` | circle id, invite, host fp, URI without `key` | DEVICE | not verified |
| 3.2 | Signed joins | B and C `circle join` | host join lines, `joined …` lines, three-member roster | DEVICE | not verified |
| 3.3 | Proof refused | crafted proof, if available | `join proof required` / `invalid join proof` / `join proof replay` | CODE / PURE / SIM-HARN unless emitted here | not verified |

## 5. Flow 4 — keyed file landing and receipt

Start C's listener under its own home; a one-shot CLI identity has no listener
and would see the announcement only on a later `circle sync`:

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli serve --dir /tmp/opencode/walk-c-downs        # keep running through the receipt step
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli circle file --file /tmp/opencode/walk-seed.txt --host <phone-ip>:53317
sha256sum /tmp/opencode/walk-seed.txt                  # plaintext digest announced in the event
adb shell sha256sum /sdcard/Download/Flit/walk-seed.txt
adb exec-out screencap -p > /tmp/opencode/evidence/keyed-card.png
```

On the phone confirm the file card reads `Landed here` with an enabled `Open
file` and read the landed digest. Capture the CLI `file <sha12> → … event(s),
… member(s), gen=…` line and its local status line `file … status is local-only,
never gossiped`; the phone lines `receiving walk-seed.txt` and `→
Downloads/Flit/walk-seed.txt`; the landed path and digest; and the stored `file`
body keys from B's `circle.state`. The body must show exactly `name`, `size`,
`sha256`, `keyGen`, `cipherSha`, `iv` and `wraps`, with one wrap per current
member. Compare the opened plaintext digest with the announced `sha256`.
Record the sealed copy's digest against `cipherSha` only if the sender's
`*.flitdrop` file is available to hash in this run. With C's listener up record
its `drop-open <name> <plainSha> (<bytes> bytes)` line and the landed hash under
`/tmp/opencode/walk-c-downs`; if the listener is not up, record no landing on C
and do not infer one from the signed announcement.

Receipt, published explicitly from C (the CLI does not detect landings by
itself):

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli circle receipt --sha <plaintext-sha256> --host <phone-ip>:53317
flit-cli circle sync --host <phone-ip>:53317
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli circle sync --host <phone-ip>:53317
```

Capture the CLI `receipt <id8> → … event(s), … member(s), gen=…` line, the
stored body keys `{dropId, sha256, keyId}`, the confirmed count printed by
`circle sync` on B and C, and the confirmed count on the phone's file card.
Record `keyId` as `<file-event-id>:<keyGen>` from the keyed event; no value is
invented. A confirmed count is evidence of signed authors in the local log, not
a claim that every member received the bytes. Stop C's `serve` before Flow 6 so
C is absent for the courier handoff.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 4.1 | Keyed drop announced | `circle file` + phone log | `file <sha12> …`, `receiving …`, `→ Downloads/Flit/…` | DEVICE | not verified |
| 4.2 | Hash-exact landing | `adb shell sha256sum` + card | landed digest equals announced `sha256`; `Landed here` | DEVICE | not verified |
| 4.3 | Keyed body shape | B `circle.state` | closed key set, one wrap per member | DEVICE | not verified |
| 4.4 | Local-only status | `circle file` / `circle sync` output | `status is local-only, never gossiped` | SIM-HARN (CLI) / DEVICE (phone card) | not verified |
| 4.5 | Listener landing on C | C `serve` log + landed hash | `drop-open …`, hash equals plaintext | SIM-HARN | not verified |
| 4.6 | Explicit receipt and count | C `circle receipt`, B/C `sync`, phone card | `receipt <id8> …`, `{dropId, sha256, keyId}`, confirmed counts | DEVICE (card + CLI in same walk) | not verified |
| 4.7 | Tampered drop / bad receipt | crafted input only | `circle drop: cannot open …` / `drop-refused … open failed` | PURE / SIM-HARN unless emitted here | not verified |

## 6. Flow 5 — officer governance

Use the phone as host and B as a promoted admin. Promote B from the phone's
member sheet, or from the CLI where the role command is available:

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli circle role --target <B-fp> --role ADMIN --host <phone-ip>:53317
flit-cli circle kick --target <C-fp> --host <phone-ip>:53317
flit-cli circle sync --host <phone-ip>:53317
flit-cli circle leave --host <phone-ip>:53317
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli circle sync --host <phone-ip>:53317
```

Capture the phone's `circle host: kick <fp12> — N event(s)` and `circle host:
sync <fp12> — N event(s)` lines (the host writes `circle host: <action>
<fp12> — N event(s)` for each served action), the roster drop from three to two
members, the advance of `rekeyGen`, and the signed `role`, `kick`, `leave` and
`rekey` bodies in B's log. Confirm the promoted admin's kick executes
immediately and that the departure forces a fresh host rotation. Confirm C's
later `circle sync` is refused with `!! sync refused: host refused:
not-a-member` while C's earlier local events remain readable. Confirm no second
`OWNER` is appointed and that an ordinary member cannot appoint an admin or
issue a direct kick; use the member sheet state and the CLI refusal output.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 5.1 | Promotion | phone member sheet / `circle role` | B is ADMIN, no second OWNER | DEVICE | not verified |
| 5.2 | Admin kick and rotation | `circle kick` + phone log | `circle host: kick …`, roster 3→2, rekeyGen advances | DEVICE | not verified |
| 5.3 | Departure | `circle leave` + B log | signed `leave` and `rekey`, fresh rotation | DEVICE | not verified |
| 5.4 | Departed member refused | C `circle sync` | `!! sync refused: host refused: not-a-member` | DEVICE | not verified |
| 5.5 | Authority fold rules | `FlitCircleStoreTest`, `CircleAuthorityTest` | officer-only fold, same-batch veto, order independence | PURE / SIM-HARN unless emitted here | not verified |

## 7. Flow 6 — courier handoff

Make C absent, seal a parcel on B for C, then move the bag as a directory copy:

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli courier drop --to <C-fp> --text 'walk-courier-note' \
  --circle <ID> --cert <C-cert-base64> --bag /tmp/opencode/walk-bag
flit-cli courier carry --bag /tmp/opencode/walk-bag
flit-cli courier status --bag /tmp/opencode/walk-bag
# directory copy of the bag into C's harness home is the handoff transport
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli courier receive --bag /tmp/opencode/walk-c/courier-bag
flit-cli courier status --bag /tmp/opencode/walk-c/courier-bag
```

Capture the `courier.state` rows on both nodes before and after the copy, the
`<id>.parcel` file names, the opened JSON in `courier-received/`, and the exit
codes. Repeat the same parcel into C's bag to confirm one fold and one
`delivered` row; keep the replay result separate from the first handoff. If a
file card is present on the phone and the app has published a handoff entry for
that SHA-256, record the carry line shown on the card; otherwise record that no
carry line was present. The carry line is process-local and is not copied from
the bag.

Phone lines to look for, with their exact wording from `FlitCircleSync`:
`courier: bag row unreadable, starting empty`, `courier: holding for <fp12>`,
`courier: duplicate parcel id`, `courier: parcel expired`, `courier: parcel
outside window`, `courier: bag full, N parcel(s) held`, `courier: invalid parcel
body`, and `courier parcel unreadable — rejected`. Do not substitute wording
from an earlier walk. CLI evidence comes from `courier status` rows and the bag
contents, not from a count on the phone card.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 6.1 | Parcel sealed and carried | `courier drop`, `carry`, `status` on B | `<id>.parcel` present, carried row, exit codes | SIM-HARN | not verified |
| 6.2 | Phone holding line | phone log during drop | `courier: holding for <fp12>` | DEVICE | not verified |
| 6.3 | Handoff by directory copy | bag copy + `courier receive` on C | opened JSON in `courier-received/`, one fold, `delivered` row | SIM-HARN | not verified |
| 6.4 | Replay kept separate | second `receive` | `courier: duplicate parcel id`, no second fold | SIM-HARN | not verified |
| 6.5 | Phone carry card line | phone file card, if published | exact carry line; otherwise absent | DEVICE | not verified |
| 6.6 | Tampered / expired parcels | crafted parcel only | `courier parcel unreadable — rejected` / `parcel expired` | PURE / SIM-HARN unless emitted here | not verified |

## 8. Flow 7 — QR camera intake

Do this flow with radios off and no CLI listener; restore settings afterwards:

```bash
adb shell settings get global wifi_on                  # 0 expected
adb shell settings get global bluetooth_on             # 0 expected
pgrep -af 'flit-cli (serve|relay)'                     # no output expected
```

Phone → box. Stage the box certificate and a fixture as out-of-band public
material, then use Home → "QR parcel" → Show, enter the box recipient
fingerprint, pick the certificate and the file, tap "Make frames", step with
Next and capture complete loops:

```bash
adb push box-cert.b64 /sdcard/Download/flit-gap/box-cert.b64
adb push /tmp/opencode/walk-seed.txt /sdcard/Download/flit-gap/walk-seed.txt
adb shell sha256sum /sdcard/Download/flit-gap/walk-seed.txt
adb exec-out screencap -p > /tmp/opencode/evidence/frames/phone-loop1-0001.png
# one capture per frame index per loop; Next between captures
flit-cli parcel decode --dir /tmp/opencode/evidence/frames --out /tmp/opencode/parsed-seed.txt
sha256sum /tmp/opencode/parsed-seed.txt
```

Record the decode fields `out`, `bytes`, `sha256`, `signerFp` and
`recipientFp`; `recipientFp` must equal the box fingerprint. The fixture and
certificate are not frame inputs.

Box → phone camera intake. Stage the phone certificate on the box, encode, and
show the PNGs full-screen in front of the camera (`ParcelScanState` decodes the
camera Y-plane at about 8 fps; if camera permission is denied, paste the frame
strings instead and record that the paste path was used):

```bash
flit-cli parcel encode /tmp/opencode/walk-8k.bin --dir /tmp/opencode/parcel-frames \
  --to <phone-fp> --cert phone-cert.b64
# record EncodeResult.dir, frames, sealedChars and sha256
# phone: QR parcel → Scan tab; show each frame to the camera
adb shell sha256sum /sdcard/Download/Flit/parcel-<timestamp>.bin
```

Capture the app line `parcel → Downloads/Flit/<name> (<size>)`; on failure
`parcel: could not create Downloads/Flit/<name>` or `parcel: could not write
<name>`. Compare the landed digest with the encode digest and confirm no
`/partial`, `queued` or `.part` line appears for this path. Three loops must
produce one landed file. If no display surface can be placed before the camera,
write the camera direction as **not verified** and keep the phone → box
direction. A one-box CLI encode → decode loopback is SIM-HARN and is kept
separate. No radio carrier is part of either direction.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 7.1 | Phone frames decoded | phone Show + `parcel decode` | fields `out`, `bytes`, `sha256`, `signerFp`, `recipientFp`; digest matches | DEVICE | not verified |
| 7.2 | Camera intake landed | phone Scan tab + camera | `parcel → Downloads/Flit/…`, digest equals encode digest, one file | DEVICE | not verified |
| 7.3 | Camera permission fallback | paste path, if used | record that paste was used; camera line absent | DEVICE | not verified |
| 7.4 | Landing failure lines | failed intake only | `parcel: could not create …` / `could not write …` | DEVICE | not verified |
| 7.5 | CLI loopback | `parcel encode` + `decode` on box | matching digest; kept separate from camera walk | SIM-HARN | not verified |

## 9. Flow 8 — pad convergence

Use the phone pad card inside the Circle surface and the CLI pad commands from
two box homes:

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli circle pad put --key alpha --text 'first line' --host <phone-ip>:53317
flit-cli circle pad show
export FLIT_HARNESS_HOME=/tmp/opencode/walk-c
flit-cli circle pad put --key beta --text 'second line' --host <phone-ip>:53317
flit-cli circle pad show
export FLIT_HARNESS_HOME=/tmp/opencode/walk-b
flit-cli circle pad del --key alpha --host <phone-ip>:53317
flit-cli circle pad show
```

On the phone enter a line through the pad card's key and text fields, then
delete a line with its row control. Confirm the card lists live keys in
lexicographic order and that a tombstoned key disappears. Capture the exact
`circle pad show` output from each node after each write, the phone's ordinary
`circle sync: +N event(s) from <fp12>` and `circle host: sync <fp12> — N
event(s)` lines, and the stored `pad` bodies `{op,key,text}` for put and
`{op,key}` for del. There is no separate pad log line; do not claim one. A
blank or over-cap key or text must be refused without an event, which stays
CODE and PURE unless the refusal is observed here.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 8.1 | Pad writes and show | `circle pad put/show`, phone pad card | exact show output on B and C; card key order | DEVICE | not verified |
| 8.2 | Delete and tombstone | `circle pad del`, phone row control | alpha disappears; `{op,key}` stored | DEVICE | not verified |
| 8.3 | Convergence | B/C `circle sync` + phone card | same live keys on all nodes; sync/host lines | DEVICE (views) / PURE (merge order) | not verified |
| 8.4 | Invalid key or text | blank/over-cap input only | refusal with no event | CODE / PURE unless observed here | not verified |

## 10. Flow 9 — download host/list/get

Run this only if P7 showed `host`, `list` and `get` in the CLI help for the
binary hashed at P6. Otherwise record the whole flow as **not verified** and
state that `docs/OPERATIONS.md` §2.5 describes the slice as absent from the
shipped binary. This is a CLI-to-CLI exchange on one box; the slice has no
phone-facing surface, so DEVICE evidence is not reachable for it in this walk.
Record SIM-HARN for the run and CODE/PURE for the seams it exercises.

The host prints the bearer token exactly once at startup. Capture it into a
shell variable from that line to use with `list`/`get`; do not paste the token
value into `walk-logcat.txt`, the evidence note, a screenshot or a crash report.
Record only that the token used matched the one printed.

```bash
export FLIT_HARNESS_HOME=/tmp/opencode/walk-host
mkdir -p /tmp/opencode/dl-share /tmp/opencode/dl-dest
printf 'download-seed-1\n' > /tmp/opencode/dl-share/download-seed.txt
sha256sum /tmp/opencode/dl-share/download-seed.txt
flit-cli host --dir /tmp/opencode/dl-share --port 53319 --alias walk-host
# startup lines to capture:
#   sharing /tmp/opencode/dl-share
#   download https://<lan-ip>:53319/api/flit/v1/download/list
#   download token <printed once>
#   fingerprint <host-fp>
# in a second shell, same FLIT_HARNESS_HOME and a saved token variable:
flit-cli list <host-ip>:53319 --host-fp <host-fp> --token "$TOKEN"
# expected row: <id32> <size> <sha256> download-seed.txt
flit-cli get <host-ip>:53319 --host-fp <host-fp> --token "$TOKEN" \
  --dest /tmp/opencode/dl-dest --id <id-from-list>
# expected line: rx download-seed.txt <bytes>
sha256sum /tmp/opencode/dl-dest/download-seed.txt
```

Compare the landed digest with the digest in the list row and with the fixture
digest read before hosting. Capture the exit codes of both client commands and
the absence of any `flit-downloads/` staging file left in the destination.

Refusal branches, each in its own invocation with its exact line and exit code:

```bash
flit-cli list <host-ip>:53319 --host-fp <host-fp> --token 0000000000000000    # weak/wrong token
flit-cli list 8.8.8.8:53319 --host-fp <host-fp> --token "$TOKEN"              # off-LAN target
flit-cli get <host-ip>:53319 --host-fp <wrong-fp> --token "$TOKEN" \
  --dest /tmp/opencode/dl-dest --id <id>                                       # pin mismatch
flit-cli get <host-ip>:53319 --host-fp <host-fp> --token "$TOKEN" \
  --dest /tmp/opencode/dl-dest --id deadbeef                                   # unknown id
flit-cli get <host-ip>:53319 --host-fp <host-fp> --token "$TOKEN" \
  --dest /tmp/opencode/dl-dest                                                 # no --id/--all
```

Expected CLI refusals from `DownloadCli`: `!! bad --token (a strong download
token is required)` (exit 2), `!! off-LAN target is unreachable` (exit 3),
`!! download list refused` (exit 3) for a failed pin or token, `!! unknown file
id` (exit 3), and `get needs --id ID or --all` (exit 2). No refusal line may
contain the token, an absolute path or a full fingerprint; record any line that
does. The batch caps (16 files / 512 MiB), catalogue confinement and code
parsing stay CODE and PURE (`DownloadCatalogueTest`, `DownloadCodeTest`,
`DownloadClientTest`, `DownloadRouteTest`) unless produced here.

| # | Observation | Command / surface | Expected text or state | Evidence | Status |
| --- | --- | --- | --- | --- | --- |
| 9.1 | Command availability | `flit-cli \| head -40` | `host`, `list`, `get` in usage for hashed binary | CODE | not verified |
| 9.2 | Host startup | `flit-cli host` | share dir, on-LAN URL, token printed once, fingerprint | SIM-HARN | not verified |
| 9.3 | List rows | `flit-cli list --host-fp --token` | `<id32> <size> <sha256> download-seed.txt` | SIM-HARN | not verified |
| 9.4 | Get lands hash-exact | `flit-cli get … --id` | `rx download-seed.txt <bytes>`; digest matches row and fixture | SIM-HARN | not verified |
| 9.5 | Refusals and exit codes | wrong token / off-LAN / pin / unknown id / no selection | exact `!!` lines, exit 2 or 3, no token echo | SIM-HARN | not verified |
| 9.6 | Caps, confinement, code parsing | `Download*Test` suites | bounded catalog, flat confinement, strict `flit://get?` parse | PURE | not verified |

## 11. Evidence note template

Write the completed note to `docs/completions/<actual-date>-full-feature-walk.md`
on the date the walk actually runs. Leave a value as **not observed** or a row
as **not verified** rather than filling it from an earlier document.

```markdown
# Full feature walk — <actual date>

## Device and build
- Device model: <adb getprop ro.product.model>
- Device and OS: <ro.product.device>, <release>, API <sdk>
- Installed app version: <dumpsys versionName>, code <versionCode>
- Build hash: <sha256sum of installed APK read before adb install>
- CLI launcher hash: <sha256sum of flit-cli used>
- CLI command set: <host/list/get present or absent in usage>
- Host/device clock and time zone: <date -Ins / adb shell date>
- Node table: A phone fingerprint; B, C, H harness homes and fingerprints
- Circle id, invite token, host fingerprint, QR URI
- Starting radio state: wifi_on, bluetooth_on, pgrep result
- Log file: <path, first and last timestamp>

## Flow entries

| # | Flow | Timestamp | Command / app surface | Observed result | Source of observation | Evidence level | Status | Limitations |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| P1–P10 | Preconditions | <time> | <exact commands> | <values read> | shell / adb | <level> | not verified until captured | <gaps> |
| 1 | Prepare gates | <time> | <command and screen> | <offer/refusal lines, landing difference> | logcat / UI / CLI stdout | CODE / PURE / SIM-HARN / DEVICE | not verified until captured | <gaps> |
| 2 | Sender pin mismatch | <time> | <command and exit> | <reason line, exit code, phone absence> | CLI stdout / logcat | <level> | not verified until captured | <gaps> |
| 3 | Signed JOIN | <time> | <command and screen> | <host lines, CLI joined line, roster> | logcat / CLI stdout | <level> | not verified until captured | <gaps> |
| 4 | Keyed file landing and receipt | <time> | <command and screen> | <sha256, landed path, body keys, counts> | logcat / digest read / state file | <level> | not verified until captured | <gaps> |
| 5 | Officer governance | <time> | <command and member sheet> | <roster, rekeyGen, refusal reason> | logcat / UI / CLI stdout | <level> | not verified until captured | <gaps> |
| 6 | Courier handoff | <time> | <command and bag copy> | <rows before/after, parcel ids, replay> | CLI stdout / state file / card | <level> | not verified until captured | <gaps> |
| 7 | QR camera intake | <time> | <screen and command> | <frame count, signer, sha256, landed path> | screenshot / decode output / logcat | <level> | not verified until captured | <gaps> |
| 8 | Pad convergence | <time> | <command and pad card> | <keys, order, tombstone, sync lines> | CLI stdout / UI / logcat | <level> | not verified until captured | <gaps> |
| 9 | Download host/list/get | <time> | <command sequence> | <list row, rx line, digests, refusals> | CLI stdout / digest read | CODE / PURE / SIM-HARN | not verified until captured | <gaps> |

## Log and file excerpts

<Timestamped logcat lines, CLI stdout, `circle.state` / `courier.state` rows,
frame counts, hashes and UI text, attached per flow. Every excerpt names its
source file and the flow number.>

## Limitations

- <branches that stayed CODE, PURE or SIM-HARN, with the reason>
- <directions that were not verified, with the reason>
- <radio, camera, second-phone and mesh constraints observed on this rig>
- <build constraints: which binary was actually installed and which CLI commands it contained>
```

Each row's evidence level is the weakest level that supports its claim. A
DEVICE entry is valid only where the corresponding log or observation excerpt
is attached. Absence of an expected line is recorded as an observation with its
timestamp; absence of a whole step is recorded as **not verified**. No row in
this plan is promoted by its presence in this table.

## 12. What stays outside this plan

No second physical phone is assumed, so phone-to-phone RFCOMM and a live
multi-phone mesh stay **not verified**. Wi-Fi Aware is absent on the rig phone
as recorded in `docs/TESTING.md` §6. A relay-only carrier, a multi-hop courier
chain, a desktop GUI and `.flitpack` bundles are not added by this walk. The
download host is CLI-only in this slice; no phone-hosting evidence is claimed.
No new route, header, DTO field, QR parameter or event verb is introduced; the
walk only observes surfaces already specified in the linked design and
completion documents. Whether the download slice is present in the installed
CLI is a precondition to measure, not an assumption.
