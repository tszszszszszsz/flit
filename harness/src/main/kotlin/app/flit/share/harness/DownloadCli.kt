package app.flit.share.harness

import app.flit.share.DownloadCode
import app.flit.share.DownloadToken
import app.flit.share.isLanAddress
import app.flit.share.protocol.Protocol
import app.flit.share.protocol.client.ProtocolClient
import app.flit.share.protocol.client.SendTarget
import app.flit.share.protocol.model.DownloadFile
import app.flit.share.protocol.model.DownloadListResponse
import app.flit.share.protocol.net.localIpv4s
import app.flit.share.protocol.discovery.UdpDiscovery
import app.flit.share.protocol.relay.RelayCore
import app.flit.share.protocol.server.ProtocolServer
import app.flit.share.protocol.server.ServerConfig
import app.flit.share.protocol.tls.TlsIdentity
import java.io.OutputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Slice-1 download commands. `host` turns a bounded local folder into a Flit
 * download service; `list` and `get` are the two client commands over the
 * production [ProtocolClient] routes.
 *
 * Security shape of this slice: LAN-only, TLS-only, pinned by default, with a
 * strong bearer token handed out once at host startup. No relay is implied —
 * a target that is not a LAN literal is reported unreachable before any token
 * leaves this process. `get` never guesses which files you want: it needs an
 * explicit `--id` set or `--all`, bounded to 16 files / 512 MiB before the
 * first file request.
 *
 * Exit codes follow the CourierCli convention: 2 = bad arguments, 3 = a
 * download was refused, unreachable or did not land hash-exact. No refusal
 * line prints the token, a body, an absolute path or a fingerprint.
 */
internal object DownloadCli {
    const val EXIT_BAD_ARGS = 2
    const val EXIT_DOWNLOAD_FAILED = 3
    const val DEFAULT_SHARE_DIR = "flit-share"
    const val DEFAULT_BIND_HOST = "0.0.0.0"
    const val MAX_BATCH_FILES = 16
    const val MAX_BATCH_BYTES = 512L * 1024 * 1024
    const val MAX_LANDING_CHARS = 255

    private val RESERVED_NAMES = buildSet {
        addAll(listOf("CON", "PRN", "AUX", "NUL"))
        for (n in 1..9) {
            add("COM$n")
            add("LPT$n")
        }
    }

    fun usage(): String = """host [--dir DIR] [--port P] [--host IP] [--token T] [--http] [--hidden] [--alias N]
      -- serve a bounded LAN share folder; a strong token is printed once at startup
list <ip[:port]|alias|code> --host-fp FP [--token T]
      -- print id size sha256 fileName rows from a pinned TLS host
get  <ip[:port]|alias|code> --host-fp FP --token T --dest DIR (--id ID ... | --all) [--parallel N]
      -- fetch selected rows into DIR, hash-verified before any write"""

    // ==== argument seams (pure, so the CLI can be tested without a socket) ====

    /** null = a usable token. The text is value-free: no token echo, ever. */
    internal fun tokenProblem(args: ParsedArgs): String? {
        val token = tokenValue(args)
        if (token == null || token.isBlank() || !DownloadToken.valid(token) || !RelayCore.isStrongToken(token)) {
            return "bad --token (a strong download token is required)"
        }
        return null
    }

    internal fun tokenValue(args: ParsedArgs): String? =
        args.opt("--token")?.takeIf { it.isNotBlank() } ?: downloadCode(args)?.token

    /** null = an invalid explicit --port; absent means the Flit default. */
    internal fun hostPort(args: ParsedArgs): Int? {
        val raw = args.opt("--port") ?: return Protocol.DEFAULT_PORT
        return raw.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    /** Out-of-range values are clamped; a non-number is a bad argument. */
    internal fun parallelLimit(args: ParsedArgs): Int? {
        val raw = args.opt("--parallel") ?: return 4
        return raw.toIntOrNull()?.coerceIn(1, 4)
    }

    /** The target argument is positional[1] for both client commands. */
    internal fun targetArg(args: ParsedArgs): String? =
        args.positional.takeIf { it.size >= 2 }?.get(1)?.takeIf { it.isNotBlank() }

    internal fun downloadCode(args: ParsedArgs): DownloadCode? {
        val raw = targetArg(args) ?: return null
        if (!raw.startsWith("flit://get?", ignoreCase = true)) return null
        return DownloadCode.parse(raw)
    }

    internal fun codeProblem(args: ParsedArgs): String? {
        val raw = targetArg(args) ?: return null
        if (!raw.startsWith("flit://get?", ignoreCase = true)) return null
        if (downloadCode(args) == null) return "bad download code"
        return null
    }

    /** A pin comes from --host-fp or from a scanned/pasted DownloadCode. */
    internal fun pinValue(args: ParsedArgs): String? =
        args.opt("--host-fp")?.trim()?.takeIf { it.isNotBlank() }
            ?: downloadCode(args)?.fingerprint?.takeIf { it.isNotBlank() }

    internal fun pinProblem(args: ParsedArgs): String? {
        val pin = pinValue(args) ?: return "--host-fp FP is required (or use a pinned download code)"
        if (args.has("--http")) return "--http cannot be combined with a certificate pin"
        if (downloadCode(args)?.tls == false) return "a plain-HTTP code cannot carry a token safely"
        return null
    }

    internal fun selectionProblem(args: ParsedArgs): String? {
        val ids = args.opts("--id")
        val all = args.has("--all")
        return when {
            ids.isNotEmpty() && all -> "use --id or --all, not both"
            ids.isEmpty() && !all -> "get needs --id ID or --all"
            else -> null
        }
    }

    /** Slice 1 is LAN-only: off-link targets are unreachable, never refused. */
    internal fun lanProblem(host: String): String? =
        if (isLanAddress(host)) null else "off-LAN target is unreachable (slice 1 is LAN-only)"

    /** Only characters a server-supplied name may contribute to an error line. */
    internal fun displayName(raw: String): String = raw.take(24).map { ch ->
        if (ch.isLetterOrDigit() || ch == '.' || ch == '-' || ch == '_') ch else '?'
    }.joinToString("")

    /**
     * sanitizeRelative-style landing name: one relative component, no control
     * characters, no traversal, no Windows device name, and room left for the
     * `.<name>.part` staging file inside the 255-character bound.
     */
    internal fun downloadLandingName(raw: String): String? {
        val name = raw.trim()
        if (name.isEmpty() || name.length > MAX_LANDING_CHARS) return null
        if (name.any { it.isISOControl() }) return null
        if (name.contains('/') || name.contains('\\')) return null
        if (name == "." || name == ".." || name.contains("..")) return null
        if (name.endsWith('.') || name.endsWith(' ')) return null
        if (name.substringBefore('.').uppercase(Locale.ROOT) in RESERVED_NAMES) return null
        val cleaned = name.replace(Regex("[\\\\:*?\"<>|]"), "_").ifEmpty { "_" }
        // ".<name>.part" adds six characters; keep both names within the bound.
        if (cleaned.length + 6 > MAX_LANDING_CHARS) return null
        return cleaned
    }

    /** A bind is safe only with a strong token; a weak one is minted over on loopback. */
    internal fun hostToken(args: ParsedArgs): String? {
        val bind = args.opt("--host")?.takeIf { it.isNotBlank() } ?: DEFAULT_BIND_HOST
        val loopback = runCatching { InetAddress.getByName(bind).isLoopbackAddress }.getOrDefault(false)
        val supplied = args.opt("--token")?.takeIf { it.isNotBlank() }
        val problem = RelayCore.bindTokenProblem(supplied, loopback)
        if (supplied != null && (!DownloadToken.valid(supplied) || !RelayCore.isStrongToken(supplied))) {
            if (!loopback) {
                System.err.println("!! ${problem ?: "weak-token"}: weak --token refused on a non-loopback bind")
                return null
            }
            return DownloadToken.mint()
        }
        return supplied ?: DownloadToken.mint()
    }

    private sealed interface ResolvedTarget {
        data class Ok(val target: SendTarget) : ResolvedTarget
        data object BadArgs : ResolvedTarget
        data object Unreachable : ResolvedTarget
    }

    /** The pin travels on SendTarget: the protocol checks it before request byte 1. */
    private suspend fun resolvePinned(args: ParsedArgs, identity: TlsIdentity): ResolvedTarget {
        val pin = pinValue(args) ?: return ResolvedTarget.BadArgs
        val code = downloadCode(args)
        val base = if (code != null) {
            SendTarget(code.host, code.port, code.tls)
        } else {
            val raw = targetArg(args) ?: return ResolvedTarget.BadArgs
            runCatching {
                resolveTarget(raw, args, identity, args.opt("--alias") ?: "Flit-downloader")
            }.getOrElse { return ResolvedTarget.BadArgs }
        }
        if (lanProblem(base.ip) != null) return ResolvedTarget.Unreachable
        return ResolvedTarget.Ok(base.copy(expectServerFp = pin))
    }

    /** Local guard: no pin means no token is even put on the wire. */
    internal fun unpinnedProblem(target: SendTarget): String? =
        if (!target.tls || target.expectServerFp.isNullOrBlank()) "no TLS pin: token not sent" else null

    internal fun selectFiles(
        files: List<DownloadFile>,
        ids: List<String>,
        all: Boolean,
    ): List<DownloadFile> = if (all) {
        files
    } else {
        val wanted = ids.toSet()
        files.filter { it.id in wanted }
    }

    /** Checked from the list response, before a single file request is sent. */
    internal fun batchProblem(
        files: List<DownloadFile>,
        ids: List<String>,
        all: Boolean,
    ): String? {
        val selected = selectFiles(files, ids, all)
        return when {
            !all && selected.size != ids.toSet().size -> "unknown file id"
            selected.size > MAX_BATCH_FILES -> "batch exceeds the file cap"
            selected.sumOf { it.size } > MAX_BATCH_BYTES -> "batch exceeds the byte cap"
            else -> null
        }
    }

    // ==== host ================================================================

    /**
     * Starts the production TCP server with the share folder wired in. The
     * discovery daemon is the same one `serve` uses, so `list`/`get` can reach
     * the host by alias; --hidden keeps it address-only. The gate is on only
     * for the lifetime of this process. Never returns on a healthy run; a
     * setup problem returns 2 for main to exit with.
     */
    suspend fun host(args: ParsedArgs): Int {
        val token = hostToken(args) ?: return EXIT_BAD_ARGS
        val port = hostPort(args)
        if (port == null) {
            System.err.println("!! bad --port ${args.flags["--port"]} (expected 1..65535)")
            return EXIT_BAD_ARGS
        }
        val bindHost = args.opt("--host")?.takeIf { it.isNotBlank() } ?: DEFAULT_BIND_HOST
        val identity = loadOrCreateIdentity()
        val shareDir = Path.of(args.opt("--dir") ?: DEFAULT_SHARE_DIR)
        val destDir = Path.of("flit-downloads")
        val delegate = ConsoleDelegate(identity, destDir = destDir)
        val hosting = AtomicBoolean(true)
        val config = ServerConfig(
            alias = args.opt("--alias") ?: "Flit (${System.getenv("USER") ?: "dev"})",
            port = port,
            host = bindHost,
            tls = !args.has("--http"),
            destDir = destDir,
            deviceModel = System.getenv("FLIT_MODEL"),
            deviceType = "headless",
            shareDir = shareDir,
            downloadGate = { hosting.get() },
            downloadGrantByDefault = true,
            downloadToken = { token },
        )
        val server = try {
            Files.createDirectories(shareDir)
            Files.createDirectories(destDir)
            ProtocolServer(identity, delegate, config).also { it.start() }
        } catch (_: Exception) {
            System.err.println("!! host could not start")
            return EXIT_BAD_ARGS
        }
        val client = ProtocolClient(identity)
        val discovery: UdpDiscovery = try {
            UdpDiscovery(
                udpPort = args.optInt("--udp-port", Protocol.MULTICAST_PORT),
                own = server::selfInfo,
                onPeerDiscovered = { ip: java.net.InetAddress, info: app.flit.share.protocol.model.PeerInfo ->
                    delegate.announceSeen(ip, info)
                },
                registerPoster = { ip: String, p: Int, protocol: String, self: app.flit.share.protocol.model.PeerInfo ->
                    client.register(SendTarget(ip, p, protocol == "https"), self)
                },
                // Same meaning as `serve --hidden`: reachable by address only.
                announce = !args.has("--hidden"),
            ).also { d ->
                d.create()
            }
        } catch (_: Exception) {
            hosting.set(false)
            runCatching { server.close() }
            System.err.println("!! host discovery could not start")
            return EXIT_BAD_ARGS
        }

        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { discovery.start() }
        val loopbackBind = runCatching { InetAddress.getByName(bindHost).isLoopbackAddress }.getOrDefault(false)
        val lan = if (loopbackBind) bindHost else localIpv4s().firstOrNull() ?: "0.0.0.0"
        println("${ts()} sharing ${shareDir.toAbsolutePath()}")
        // One handoff value carries the address, TLS pin and bearer token.
        // It is printed once at startup and never again; toString() redacts it.
        val ticket = DownloadCode(
            host = lan, port = server.port, tls = server.scheme == "https",
            fingerprint = identity.fingerprint, token = token,
            alias = config.alias.takeIf { it.isNotBlank() },
        )
        println("${ts()} download code ${ticket.uri()}")
        Runtime.getRuntime().addShutdownHook(Thread {
            hosting.set(false)
            runCatching { discovery.stop(); server.close() }
            println("\n${ts()} bye")
        })
        while (true) Thread.sleep(1_000_000)
    }

    // ==== list ================================================================

    suspend fun list(args: ParsedArgs): Int {
        val bad = if (targetArg(args) == null) "list needs ip[:port], alias or code"
        else pinProblem(args) ?: codeProblem(args) ?: tokenProblem(args)
        if (bad != null) {
            System.err.println("!! $bad")
            return EXIT_BAD_ARGS
        }
        val identity = loadOrCreateIdentity()
        val resolved = resolvePinned(args, identity)
        if (resolved is ResolvedTarget.BadArgs) return EXIT_BAD_ARGS
        if (resolved is ResolvedTarget.Unreachable) {
            System.err.println("!! off-LAN target is unreachable")
            return EXIT_DOWNLOAD_FAILED
        }
        val target = (resolved as ResolvedTarget.Ok).target
        return ProtocolClient(identity).use { cli ->
            fetchList(cli, target, tokenValue(args)!!, { println(it) }) { System.err.println(it) }
        }
    }

    /** Testable seam: one list exchange, rows, and the refusal exit code. */
    internal suspend fun fetchList(
        cli: ProtocolClient,
        target: SendTarget,
        token: String,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int {
        val local = unpinnedProblem(target)
        if (local != null) {
            err("!! $local")
            return EXIT_DOWNLOAD_FAILED
        }
        val response = runCatching { cli.downloadList(target, token) }
            .getOrElse { null }
            ?: run {
                err("!! download list refused")
                return EXIT_DOWNLOAD_FAILED
            }
        printRows(response, out)
        return 0
    }

    internal fun printRows(response: DownloadListResponse, out: (String) -> Unit) {
        for (f in response.files) {
            // Every field comes from the peer. Format only validated forms so a
            // hostile host cannot inject controls or forge an extra row.
            val id = if (f.id.length <= 128 && f.id.all { it.isLetterOrDigit() }) f.id else displayName(f.id)
            val sha = if (f.sha256.length == 64 && f.sha256.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                f.sha256.lowercase() else ""
            out("$id ${f.size.coerceAtLeast(0)} $sha ${displayName(f.fileName)}")
        }
    }

    // ==== get =================================================================

    suspend fun get(args: ParsedArgs): Int {
        val bad = if (targetArg(args) == null) {
            "get needs ip[:port], alias or code"
        } else {
            pinProblem(args) ?: codeProblem(args) ?: tokenProblem(args)
                ?: (if (args.opt("--dest").isNullOrBlank()) "--dest DIR is required"
                else selectionProblem(args))
        }
        if (bad != null) {
            System.err.println("!! $bad")
            return EXIT_BAD_ARGS
        }
        val dest = try {
            Path.of(args.opt("--dest")!!).also { Files.createDirectories(it) }
        } catch (_: Exception) {
            System.err.println("!! cannot create --dest directory")
            return EXIT_BAD_ARGS
        }
        val identity = loadOrCreateIdentity()
        val resolved = resolvePinned(args, identity)
        if (resolved is ResolvedTarget.BadArgs) return EXIT_BAD_ARGS
        if (resolved is ResolvedTarget.Unreachable) {
            System.err.println("!! off-LAN target is unreachable")
            return EXIT_DOWNLOAD_FAILED
        }
        val target = (resolved as ResolvedTarget.Ok).target
        return ProtocolClient(identity).use { cli ->
            fetchFiles(
                cli = cli,
                target = target,
                token = tokenValue(args)!!,
                dest = dest,
                ids = args.opts("--id"),
                all = args.has("--all"),
                parallel = parallelLimit(args)!!,
                out = { println(it) },
                err = { System.err.println(it) },
            )
        }
    }

    /**
     * Testable seam: list once, select explicit ids (or --all), enforce the
     * batch caps before any file request, then land each row through the
     * single-component confinement used for keyed drops. The client verifies
     * both digests before onBytes, so a bad body never reaches the staging file.
     */
    internal suspend fun fetchFiles(
        cli: ProtocolClient,
        target: SendTarget,
        token: String,
        dest: Path,
        ids: List<String> = emptyList(),
        all: Boolean = false,
        parallel: Int = 4,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int {
        val local = unpinnedProblem(target)
        if (local != null) {
            err("!! $local")
            return EXIT_DOWNLOAD_FAILED
        }
        val response = runCatching { cli.downloadList(target, token) }
            .getOrElse { null }
            ?: run {
                err("!! download list refused")
                return EXIT_DOWNLOAD_FAILED
            }
        val problem = batchProblem(response.files, ids, all)
        if (problem != null) {
            err("!! $problem")
            return EXIT_DOWNLOAD_FAILED
        }
        val selected = selectFiles(response.files, ids, all)
        if (selected.isEmpty()) {
            out("(no files shared)")
            return 0
        }
        val gate = Semaphore(parallel.coerceIn(1, 4))
        val results = coroutineScope {
            selected.map { file ->
                async {
                    gate.withPermit { landOne(cli, target, token, dest, file, out, err) }
                }
            }.awaitAll()
        }
        return if (results.all { it }) 0 else EXIT_DOWNLOAD_FAILED
    }

    private suspend fun landOne(
        cli: ProtocolClient,
        target: SendTarget,
        token: String,
        dest: Path,
        file: DownloadFile,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Boolean {
        val name = downloadLandingName(file.fileName)
        if (name == null) {
            err("!! refused unsafe name")
            return false
        }
        val finalPath = safeLandingPath(dest, name)
        val partPath = safeLandingPath(dest, ".$name.part")
        if (finalPath == null || partPath == null) {
            err("!! refused unsafe name")
            return false
        }
        if (Files.exists(partPath, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(partPath, LinkOption.NOFOLLOW_LINKS) ||
                runCatching { Files.delete(partPath) }.isFailure
            ) {
                err("!! unsafe staging path")
                return false
            }
        }
        var stream: OutputStream? = null
        var written = 0L
        var opened = false
        try {
            val ok = cli.downloadFile(target, token, file, onBytes = { bytes ->
                if (stream == null) {
                    stream = Files.newOutputStream(
                        partPath,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE,
                    )
                    opened = true
                }
                stream!!.write(bytes)
                written += bytes.size.toLong()
            })
            runCatching { stream?.close() }
            stream = null
            if (!ok || !opened) {
                runCatching { Files.deleteIfExists(partPath) }
                err("!! download failed ${displayName(file.id)}")
                return false
            }
            // Re-check at the last moment: no REPLACE_EXISTING means CREATE_NEW,
            // and a symlink planted meanwhile is never followed.
            if (Files.exists(finalPath, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { Files.deleteIfExists(partPath) }
                err("!! destination exists")
                return false
            }
            Files.move(partPath, finalPath)
            out("rx ${displayName(name)} $written")
            return true
        } catch (_: Exception) {
            runCatching { stream?.close() }
            runCatching { Files.deleteIfExists(partPath) }
            err("!! download failed ${displayName(file.id)}")
            return false
        }
    }
}
