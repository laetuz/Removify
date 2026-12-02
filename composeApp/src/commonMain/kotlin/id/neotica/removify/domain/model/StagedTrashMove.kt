package id.neotica.removify.domain.model

data class StagedTrashMove(
    val entries: List<TrashEntry>,
    val deleteRequestUris: List<String>,
    val directDeleteIds: List<String>,
    val movedCount: Int,
    val failedCount: Int,
    val bytes: Long,
) {
    val requiresApproval: Boolean get() = deleteRequestUris.isNotEmpty()
}
