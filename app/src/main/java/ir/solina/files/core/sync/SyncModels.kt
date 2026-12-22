package ir.solina.files.core.sync

import kotlinx.serialization.Serializable

/** Direction of a folder sync pair. */
@Serializable
enum class SyncDirection { UPLOAD, DOWNLOAD, TWO_WAY }

/** One saved sync pair: a local folder and a folder on a saved server. */
@Serializable
data class SyncPair(
    val id: String,
    val name: String,
    val localPath: String,
    val connectionId: String,
    val remotePath: String,
    val direction: SyncDirection,
    val mirrorDeletes: Boolean = false,
)

