package id.neotica.removify.platform

import id.neotica.removify.data.local.AndroidTrashStore
import id.neotica.removify.domain.model.MediaItem
import id.neotica.removify.domain.model.StagedTrashMove
import id.neotica.removify.domain.model.TrashEntry
import id.neotica.removify.domain.model.TrashMoveResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val store: AndroidTrashStore by lazy {
    AndroidTrashStore(AndroidAppContext.appContext ?: error("Android context is not available"))
}

actual suspend fun moveToTrash(
    items: List<MediaItem>,
    sessionId: String,
): Result<TrashMoveResult> = Result.failure(
    UnsupportedOperationException("Android uses staged trash moves"),
)

actual suspend fun stageTrashMove(
    items: List<MediaItem>,
    sessionId: String,
): Result<StagedTrashMove> = withContext(Dispatchers.IO) {
    store.stageMove(items, sessionId)
}

actual suspend fun commitStagedTrashMove(
    staged: StagedTrashMove,
): Result<TrashMoveResult> = withContext(Dispatchers.IO) {
    store.commitStagedMove(staged)
}

actual suspend fun cancelStagedTrashMove(staged: StagedTrashMove) {
    withContext(Dispatchers.IO) {
        store.cancelStagedMove(staged)
    }
}

actual suspend fun listTrashEntries(): Result<List<TrashEntry>> = withContext(Dispatchers.IO) {
    store.listEntries()
}

actual suspend fun restoreTrashEntries(entries: List<TrashEntry>): Result<Int> =
    withContext(Dispatchers.IO) {
        store.restore(entries)
    }

actual suspend fun emptyTrashFiles(): Result<Long> = withContext(Dispatchers.IO) {
    store.empty()
}
