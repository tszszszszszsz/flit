package app.flit.share.protocol.server

/**
 * One HTTP exchange, transport-neutral. This is the seam that allows the
 * exact same wire semantics (v2.2 routes, Flit extensions) to ride TCP/ktor
 * *and* any other pipe — Bluetooth RFCOMM — without forking the protocol:
 * ServerCore consumes this and knows nothing about sockets.
 *
 * Threading: single sequential consumer per exchange (one request-response
 * per `Connection: close` connection over every carrier Flit speaks).
 */
interface HttpExchange {
    /** HTTP method as sent: "GET"/"POST". */
    val method: String

    /** Matched request path, e.g. Protocol.PATH_UPLOAD. */
    val path: String

    /**
     * Stable peer label for this connection: the remote IP on TCP, the
     * remote device address over Bluetooth. Drives trust checks and the
     * interrupted-parts registry — the label Flit compares is all it needs
     * to know about who is talking.
     */
    val origin: String

    /** First decoded query parameter value, or null. */
    fun query(name: String): String?

    /** Header value, name matched case-insensitively, or null. */
    fun header(name: String): String?

    /**
     * Pulls the request body into [buf][off..off+len); 0 (or negative) =
     * body over. Main use is the big upload body pump, so implementations
     * may block; returning 0 mid-body (carrier died) is allowed — the digest
     * gate judges the result.
     */
    suspend fun readBody(buf: ByteArray, offset: Int, len: Int): Int

    /** Whole body as UTF-8 text (small: JSON payloads only). */
    suspend fun readBodyText(): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = readBody(buf, 0, buf.size)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Bounded variant for control routes: `null` means the body exceeded
     * [maxBytes], so the caller can answer 400 instead of buffering a flood.
     * The v2.2 routes keep using the unbounded [readBodyText] above.
     */
    suspend fun readBodyCapped(maxBytes: Int): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = readBody(buf, 0, buf.size)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /** Text response ([status] plain integer; contentType like "application/json"). */
    suspend fun respondText(status: Int, contentType: String, body: String)

    /**
     * Text response with extra response headers. Additive: the default drops
     * them, so every existing carrier and test double stays byte-for-byte
     * unchanged. Only transports that override this (TCP/ktor and the pipe /
     * Bluetooth carrier) actually emit them, for Flit-only answers.
     */
    suspend fun respondText(
        status: Int,
        contentType: String,
        body: String,
        headers: Map<String, String>,
    ) = respondText(status, contentType, body)

    /**
     * Binary response ([status], [contentType], exact [bytes]) with extra
     * headers. Additive with a throwing default: carriers and test doubles
     * that only ever speak text keep compiling unchanged; a route that needs
     * to emit bytes fails loudly until its carrier opts in. The two real
     * carriers (TCP/ktor and the pipe/Bluetooth binder) override it.
     */
    suspend fun respondBytes(
        status: Int,
        contentType: String,
        bytes: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ): Unit = error("binary response not supported by this carrier")

    /**
     * Largest binary response body this carrier is willing to buffer at
     * once. TCP/ktor keeps the full protocol cap; a pipe carrier (Bluetooth,
     * relay) lowers it so a 256 MiB row is never copied into a pipe's memory.
     * Additive with a default, so every existing carrier and test double
     * stays unchanged.
     */
    val maxBinaryResponseBytes: Long get() = 256L * 1024 * 1024

    /** Status-only response, empty body. */
    suspend fun respondStatus(status: Int)
}
