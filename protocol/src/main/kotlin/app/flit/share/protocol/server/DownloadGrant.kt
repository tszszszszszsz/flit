package app.flit.share.protocol.server

import app.flit.share.protocol.model.DownloadFile
import java.io.InputStream

/**
 * What one bearer token may see and read. [files] is already a bounded,
 * curated list — a delegate cannot widen the host by returning a row it did
 * not build through [DownloadCatalogue] rules (the route still re-checks the
 * size cap). [open] must honour the same confinement on every call: the id
 * comes from the wire, so it is re-resolved against the host directory for
 * each request rather than cached as a path.
 */
data class DownloadGrant(
    val files: List<DownloadFile>,
    val open: (id: String) -> InputStream?,
    /** Entries the host deliberately left out of [files]; goes on the list answer. */
    val omitted: Int = 0,
)

/**
 * Tri-state answer from the application: a missing decision is NOT a grant.
 * [Unset] only falls back to the explicit opt-in default catalogue when
 * [ServerConfig.downloadGrantByDefault] is true; [Deny] is an unconditional
 * refusal; [Allow] carries the one grant to use. This removes the fail-open
 * "null means default share" behavior found in review.
 */
sealed interface DownloadGrantResult {
    data object Unset : DownloadGrantResult
    data object Deny : DownloadGrantResult
    data class Allow(val grant: DownloadGrant) : DownloadGrantResult
}
