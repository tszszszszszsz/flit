package app.flit.share.protocol

import app.flit.share.protocol.model.FileInfo
import java.security.MessageDigest

/**
 * LocalSend wire protocol v2.2 defaults.
 *
 * Reference: https://github.com/localsend/protocol (sections 1–7).
 * Clean-room implementation — no upstream code, spec only.
 */
object Protocol {
    /** Protocol version announced on the wire (major.minor). */
    const val VERSION: String = "2.2"

    /** Default TCP port for the HTTP transfer server. */
    const val DEFAULT_PORT: Int = 53317

    /** Default UDP multicast announcement port. */
    const val MULTICAST_PORT: Int = DEFAULT_PORT

    /** Multicast group. Some Android devices reject anything outside 224.0.0.0/24. */
    const val MULTICAST_GROUP: String = "224.0.0.167"

    const val API_ROOT: String = "/api/localsend/v2"

    const val PATH_INFO: String = "$API_ROOT/info"
    const val PATH_REGISTER: String = "$API_ROOT/register"
    const val PATH_PREPARE_UPLOAD: String = "$API_ROOT/prepare-upload"
    const val PATH_UPLOAD: String = "$API_ROOT/upload"
    const val PATH_CANCEL: String = "$API_ROOT/cancel"

    // Flit extension (Flit↔Flit only; v2.2 wire stays untouched, other
    // LocalSend-compatible apps simply never call these).
    const val FLIT_ROOT: String = "/api/flit/v1"
    const val PATH_PARTIAL: String = "$FLIT_ROOT/partial"

    /** Flit-only panic route: never registered under the v2.2 API root. */
    const val PATH_PANIC: String = "$FLIT_ROOT/panic"

    /** Flit-only Circle routes: bearer-invite join and signed event-log sync. */
    const val PATH_CIRCLE_JOIN: String = "$FLIT_ROOT/circle/join"
    const val PATH_CIRCLE_SYNC: String = "$FLIT_ROOT/circle/sync"

    /**
     * Flit-only download routes: a bounded, opt-in host folder served over
     * the existing wire. v2.2 peers never call them; nothing is announced
     * through the v2.2 info/register surface.
     */
    const val PATH_DOWNLOAD_LIST: String = "$FLIT_ROOT/download/list"
    const val PATH_DOWNLOAD_FILE: String = "$FLIT_ROOT/download/file"

    /** Short-lived bearer token: never logged, echoed or written to a QR in slice 1. */
    const val HEADER_DOWNLOAD_TOKEN: String = "X-Flit-Download-Token"

    /** SHA-256 of the exact bytes in a download response, hex lowercase. */
    const val HEADER_DOWNLOAD_SHA256: String = "X-Flit-Download-Sha256"

    /**
     * Base64 DER of the sender's self-signed cert. The receiver pins it under
     * the SHA-256 of its DER (the same value as the announced fingerprint)
     * before trusting the signature, so the QR-paired fingerprint is the
     * anchor — not the TLS transport.
     */
    const val HEADER_PANIC_CERT: String = "X-Flit-Panic-Cert"

    /**
     * Base64 DER of the Circle requester's own cert. Pinned by the receiver
     * under its own SHA-256 DER before it verifies that requester's events;
     * a claimed authorFp can never borrow another device's signature.
     */
    const val HEADER_CIRCLE_CERT: String = "X-Flit-Circle-Cert"

    /**
     * Base64 DER of the prepare sender's self-signed cert. The receiver
     * computes the SHA-256 of the DER itself; a fingerprint written in the
     * request body is caller-declared and is never trusted on its own while
     * the certificate gate is on.
     */
    const val HEADER_PREPARE_CERT: String = "X-Flit-Prepare-Cert"

    /**
     * Base64 signature over the exact UTF-8 bytes of the prepare-upload body,
     * made with the private key of [HEADER_PREPARE_CERT]. A certificate alone
     * is public to every peer that completed a handshake and is replayable,
     * so the route verifies this signature before it trusts the digest.
     */
    const val HEADER_PREPARE_SIG: String = "X-Flit-Prepare-Sig"

    /**
     * Flit-only marker on a prepare-upload request. A v2.2 sender never sends
     * it, so the receiver can add Flit response semantics without changing a
     * byte of the v2.2 answer.
     */
    const val HEADER_FLIT_CLIENT: String = "X-Flit-Client"
    const val FLIT_CLIENT_VALUE: String = "1"

    /**
     * Flit-only answer to a marked prepare-upload that the receiver deliberately
     * declined. Sent with 403 (same status as v2.2 rejection) so the client can
     * tell "the peer said no — story over" from a dead carrier or a transient
     * 409/5xx, which still throw.
     */
    const val HEADER_FLIT_REFUSAL: String = "X-Flit-Refusal"
    const val REFUSAL_DECLINED: String = "declined"

    /**
     * Identity of a resumable file across sessions: name + size + content
     * hash. Nobody ever uploads against a token they didn't first offer to
     * us in prepare (the part registry is verified against the live
     * session's FileInfo), so this value only scans; it doesn't grant.
     */
    fun resumeToken(info: FileInfo): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(info.fileName.toByteArray(Charsets.UTF_8))
        md.update(byteArrayOf(0))
        md.update(info.size.toString().toByteArray(Charsets.US_ASCII))
        md.update(byteArrayOf(0))
        md.update((info.sha256 ?: "").toByteArray(Charsets.US_ASCII))
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        return hex.take(32)
    }
}
