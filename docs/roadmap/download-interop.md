# Download surface — LocalSend interop plan

This record covers only the interoperability questions raised by the first
host-side download slice. The wire contract is `docs/CONTRACTS.md` §27, the CLI
syntax is `docs/OPERATIONS.md` §2.5 and the planned test classes are
`docs/TESTING.md` §4.11. The slice is in implementation and not shipped. No
fresh JUnit XML, assembly, device walk or release exists for it, and the
1,195-test inventory predates it (`docs/STATUS.md`, `docs/CONTRACTS.md` §27.7).
Nothing below records a passed interop result.

## What the v2.2 browser download API defines

The LocalSend protocol v2.2 specification (localsend/protocol README, sections
5 and 6.1) defines reverse file transfer, also called the Download API. It is
the alternative to upload for a receiver that does not run LocalSend: the
sender hosts the files, and the receiver opens a browser URL
`http://<sender-ip>:<sender-port>`. Plain HTTP is specified for that browser
flow because browsers reject self-signed certificates.

Two routes make up the API. Both sit under the v2.2 root and are distinct from
the upload verbs:

- `POST /api/localsend/v2/prepare-download` — no body; an optional
  `?sessionId=...` lets a browser refresh reuse the session, and an optional
  `?pin=...` carries a PIN. A `200` answer carries `info`, `sessionId` and a
  `files` map of `FileInfo` rows. The listed errors are `401`, `403`, `429` and
  `500`.
- `GET /api/localsend/v2/download?sessionId=...&fileId=...` — no body, binary
  answer, callable in parallel. The specification lists no error table for it.

The `download` boolean in the announcement, register request and response,
prepare-upload info, prepare-download info and `/info` DTOs means "the download
API (sections 5.2, 5.3) is active"; it is optional and defaults to false. Flit
maps the field as `PeerInfo.download = false` and carries it into
`AnnounceMessage`
(`protocol/src/main/kotlin/app/flit/share/protocol/model/Model.kt`). WireJson
writes default-valued fields, so that false value appears on the wire instead
of being omitted (`docs/CONTRACTS.md` §2.1).

## Why Flit keeps the capability bit false

`downloadApiEnabled` stays false and feeds no route, client or consumer. Flit
does not implement `/prepare-download` or `/download`, does not run a
plain-HTTP browser listener and has no PIN or download page. The first slice
serves a bounded folder over the existing TLS wire through two Flit-only
routes, `GET /api/flit/v1/download/list` and
`GET /api/flit/v1/download/file`. They are gated by a bearer token in
`X-Flit-Download-Token` and answer with `X-Flit-Download-Sha256`
(`docs/CONTRACTS.md` §27.1–27.4).

Setting `download: true` would tell a v2.2 peer that sections 5.2 and 5.3 are
active. A client that trusts the bit would call routes Flit does not serve and
would expect a plain-HTTP browser exchange where Flit speaks TLS on the
production listener. Keeping the bit false avoids inviting a v2.2 peer to a
missing route and keeps the rule that a stock LocalSend peer sees the same
info, register, prepare, upload and cancel surface it always saw
(`docs/ARCHITECTURE.md`, "v2.2 is untouched" and the following invariant;
`docs/roadmap/03-quality-gates.md`, "Code and tests"). DTO shape, route set and
status codes stay unchanged. This is a scope boundary, not a pending
compatibility gap: implementing the v2.2 download verbs would be a separate
decision (`docs/roadmap/failure-analysis.md`, "Host-side download service").

## What a Flit-only ticket means for third-party clients

The ticket is a `flit://get?` URI produced by `DownloadCode`
(`core/src/main/kotlin/app/flit/share/DownloadCode.kt`): a literal LAN host, a
port, a TLS flag, a certificate fingerprint, a bearer token and an optional
alias. Its parser refuses unknown or repeated fields, off-LAN hosts, bad
ports, malformed pins and invalid tokens. It carries no DNS name, cloud,
account, relay or user identity field. The URI contains the live token, so it
is handed to the peer out of band; `DownloadCode.toString()` redacts it.

A stock LocalSend v2.2 client has no parser for this URI, no path that sends
`X-Flit-Download-Token`, and no reason to call the Flit-only routes: it reads
`download: false` and does not offer the browser-download flow. If it probes
sections 5.2 or 5.3 anyway, both verbs answer 404 on a Flit host; no alias is
added under the v2.2 root to bridge them. The ticket is consumable by
`flit-cli list` and `flit-cli get`, which accept a code as their target and
check the fingerprint pin before any request byte
(`docs/CONTRACTS.md` §27.3, §27.5).

Interop with third-party clients in this slice is limited to the existing
upload direction: a LocalSend sender can still push files to a Flit receiver,
and a Flit CLI can still push to a LocalSend receiver. No third-party client
can fetch a file from a Flit host, and no phone-side fetch client is part of
this slice. Neither absence is reported as a passed download case. The LocalSend
CLI interop log (`interop/README.md`) records the upload rows T1-r and T1-s
only; no download row is added to it by this plan. Store copy continues to
avoid trademark reuse of "LocalSend" (`docs/play-listing.md`).

## Interop cases to test

Evidence labels follow `docs/roadmap/03-quality-gates.md` ("Code and tests")
and `docs/QUALITY-CONFIDENCE.md` §1: CODE, PURE, SIM-HARN and DEVICE. Where
several levels apply to one claim, the weakest governs what may be asserted.
The label below is the level each case would earn when run, not evidence
already held. No case in this table has been run for the slice.

| ID | Case and exact check | Evidence label | Status now |
| --- | --- | --- | --- |
| I1 | Capability bit. With `shareDir` set, the gate on and a token minted, decode the `/info` and `/register` answers and an announce frame from `flit-cli host`; `download` is `false` in all three and no v2.2 DTO gains a download field. Pin this beside `DtoParityTest`. | PURE (source-level route absence is CODE) | Not run |
| I2 | No v2.2 download verbs. Against a running `flit-cli host`, over TLS on a port and over the in-process `Link` pipe, `POST /api/localsend/v2/prepare-download` and `GET /api/localsend/v2/download?sessionId=s&fileId=f` answer `404`, with and without `X-Flit-Download-Token`; the same host answers the Flit-only list route only with a valid token. | SIM-HARN for the route run; PURE for the route table | Not run |
| I3 | Two Flit CLIs. Node A runs `flit-cli host --dir A --port P`; node B, under a distinct `FLIT_HARNESS_HOME`, runs `flit-cli list <ip:port> --host-fp FP --token T` and `flit-cli get ... --dest B --id ID`. List rows carry id, size, sha256 and fileName; the landed file is hash-exact; a refusal or a mismatch exits 3, malformed arguments exit 2, and no token is echoed; gate-off stays `404`. Cover both the two-node `PipePair`/TLS-port-0 run and a two-process loopback run. | SIM-HARN (two processes on one box are not DEVICE evidence) | Not run |
| I4 | Phone-to-CLI. On the Wi-Fi LAN, the phone app discovers the CLI host through announce/register, the info row it receives reports `download: false`, and the phone sends a file to the CLI receiver through the unchanged `/prepare-upload` and `/upload` flow with byte-exact landing. No download request is observed from the phone. A phone fetching from the CLI host, or a phone hosting the folder, is outside this slice and is recorded as not verified. | DEVICE | Not walked; `docs/TESTING.md` §4.11 has no device row for the slice, so this is a later LAN observation |
| I5 | Third-party client, negative download case. With the slice integrated, re-run T1-r and T1-s from `interop/README.md` against `localsend-cli` v1.18.2, then point that client at a Flit host and record that it cannot fetch: `download: false` in info and `404` on the section 5 verbs. No ticket is supplied to the reference client as a substitute for a download claim. | SIM-HARN (a reference CLI process on one box) | Not run |
| I6 | No third-party download claims in artifacts. Source and docs audit: no `downloadApiEnabled = true`, no section 5 route registered, no `PATH_DOWNLOAD` constant under the v2.2 root, no download row added to `interop/README.md`, and no trademark reuse in `docs/play-listing.md`. | CODE | Not run; repeat the audit after integration |

## Evidence status for this record

The plan assigns labels to cases; it does not supply results. Until fresh XML
exists, the test inventory stays at 463 + 187 + 257 + 252 = 1,195
(`docs/TESTING.md` §4.11; `docs/STATUS.md`, "Evidence boundary"). I1, I2, I3 and
I5 are in-process or local-reference observations at SIM-HARN or below; I4 is
the only case that can produce DEVICE evidence, and it has not been walked. I6
is a source-level audit. A passing I3 or I2 does not establish I4 or I5, and a
passing upload row in `interop/README.md` does not establish any download
interop with a third-party client.
