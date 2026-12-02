package id.neotica.removify.data.local

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import id.neotica.removify.domain.model.MediaItem
import id.neotica.removify.domain.model.MediaType
import id.neotica.removify.domain.model.StagedTrashMove
import id.neotica.removify.domain.model.TrashEntry
import id.neotica.removify.domain.model.TrashMoveResult
import id.neotica.removify.platform.nowEpochMs
import id.neotica.removify.platform.readAppFile
import id.neotica.removify.platform.writeAppFile
import id.neotica.removify.utils.ExportNaming
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class AndroidTrashStore(private val context: Context) {

    private val trashDir = File(context.filesDir, "trash")
    private val serializer = ListSerializer(TrashEntry.serializer())
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    suspend fun stageMove(items: List<MediaItem>, sessionId: String): Result<StagedTrashMove> =
        runCatching {
            trashDir.mkdirs()
            val currentEntries = readEntries().toMutableList()
            val stagedEntries = mutableListOf<TrashEntry>()
            val deleteRequestUris = mutableListOf<String>()
            val directDeleteIds = mutableListOf<String>()
            var moved = 0
            var failed = 0
            var bytes = 0L
            val timestamp = nowEpochMs()

            for (item in items) {
                var target: File? = null
                try {
                    val sourceUri = Uri.parse(item.id)
                    target = File(trashDir, uniqueTrashName(item.name, timestamp))
                    val sourceHash = copyAndHash(sourceUri, target)
                    val targetHash = hashFile(target)
                    if (sourceHash != targetHash) error("Verification failed")
                    if (item.sizeBytes > 0 && target.length() != item.sizeBytes) {
                        error("Size mismatch")
                    }

                    val entry = TrashEntry(
                        id = UUID.randomUUID().toString(),
                        originalPath = item.id,
                        trashedPath = target.absolutePath,
                        name = item.name,
                        type = item.type,
                        sizeBytes = item.sizeBytes,
                        trashedAtEpochMs = timestamp,
                        sessionId = sessionId,
                        originalRelativePath = item.relativePath,
                        mimeType = item.mimeType,
                        treeUri = item.treeUri,
                    )
                    stagedEntries += entry
                    currentEntries += entry
                    moved++
                    bytes += item.sizeBytes

                    if (isMediaStoreUri(sourceUri)) {
                        deleteRequestUris += item.id
                    } else {
                        directDeleteIds += item.id
                    }
                } catch (_: Throwable) {
                    target?.delete()
                    failed++
                }
            }

            try {
                writeEntries(currentEntries)
            } catch (error: Throwable) {
                stagedEntries.forEach { File(it.trashedPath).delete() }
                throw error
            }

            StagedTrashMove(
                entries = stagedEntries,
                deleteRequestUris = deleteRequestUris,
                directDeleteIds = directDeleteIds,
                movedCount = moved,
                failedCount = failed,
                bytes = bytes,
            )
        }

    suspend fun commitStagedMove(staged: StagedTrashMove): Result<TrashMoveResult> = runCatching {
        var failed = staged.failedCount

        for (id in staged.directDeleteIds) {
            val deleted = runCatching {
                if (id.startsWith("content://")) {
                    DocumentFile.fromSingleUri(context, Uri.parse(id))?.delete() ?: false
                } else {
                    File(id).delete()
                }
            }.getOrDefault(false)

            if (!deleted) failed++
        }

        TrashMoveResult(
            movedCount = staged.movedCount,
            failedCount = failed,
            bytes = staged.bytes,
        )
    }

    suspend fun cancelStagedMove(staged: StagedTrashMove) {
        val remaining = readEntries().toMutableList()
        for (entry in staged.entries) {
            if (File(entry.trashedPath).delete()) {
                remaining.removeAll { it.id == entry.id }
            }
        }
        writeEntries(remaining)
    }

    suspend fun listEntries(): Result<List<TrashEntry>> = runCatching {
        readEntries().filter { File(it.trashedPath).isFile }
    }

    suspend fun restore(entries: List<TrashEntry>): Result<Int> = runCatching {
        var restored = 0
        val remaining = readEntries().toMutableList()

        for (entry in entries) {
            val trashed = File(entry.trashedPath)
            if (!trashed.isFile) {
                remaining.removeAll { it.id == entry.id }
                continue
            }

            try {
                if (entry.treeUri != null && entry.originalRelativePath != null) {
                    restoreToSaf(entry, trashed)
                } else {
                    restoreToMediaStore(entry, trashed)
                }
                trashed.delete()
                remaining.removeAll { it.id == entry.id }
                restored++
            } catch (_: Throwable) {
                // Keep the entry so the user can retry.
            }
        }

        writeEntries(remaining)
        restored
    }

    suspend fun empty(): Result<Long> = runCatching {
        var freed = 0L
        val remaining = mutableListOf<TrashEntry>()
        for (entry in readEntries()) {
            val file = File(entry.trashedPath)
            if (!file.isFile) continue
            val length = file.length()
            if (file.delete()) freed += length else remaining += entry
        }
        writeEntries(remaining)
        freed
    }

    private fun restoreToSaf(entry: TrashEntry, trashed: File) {
        val treeUri = entry.treeUri ?: error("Missing tree URI")
        val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUri))
            ?: error("Original folder is not accessible")

        var parent = root
        entry.originalRelativePath
            ?.split('/')
            ?.filter { it.isNotBlank() }
            ?.forEach { segment ->
                parent = parent.findFile(segment)
                    ?: parent.createDirectory(segment)
                    ?: error("Cannot recreate folder '$segment'")
            }

        val existing = parent.listFiles().mapNotNull { it.name }.toSet()
        val name = ExportNaming.uniqueName(entry.name, existing)
        val destination = parent.createFile(
            entry.mimeType ?: "application/octet-stream",
            name,
        ) ?: error("Cannot recreate file")

        context.contentResolver.openOutputStream(destination.uri)?.use { output ->
            trashed.inputStream().use { input -> input.copyTo(output) }
        } ?: error("Cannot open destination")
    }

    private fun restoreToMediaStore(entry: TrashEntry, trashed: File) {
        val isImage = entry.type == MediaType.IMAGE
        val collection = if (isImage) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val relativePath = normalizeRelativePath(entry.originalRelativePath, isImage)
        val mimeType = entry.mimeType ?: defaultMimeType(entry)
        val existing = queryExistingNames(collection, relativePath)
        val name = ExportNaming.uniqueName(entry.name, existing)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(collection, values)
            ?: error("Cannot insert restored media")

        try {
            context.contentResolver.openOutputStream(uri)?.use { output ->
                trashed.inputStream().use { input -> input.copyTo(output) }
            } ?: error("Cannot write restored media")

            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, publish, null, null)
        } catch (error: Throwable) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw error
        }
    }

    private fun normalizeRelativePath(path: String?, isImage: Boolean): String {
        val base = path?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
            ?: if (isImage) "Pictures/Removify Restored" else "Movies/Removify Restored"
        return if (base.endsWith('/')) base else "$base/"
    }

    private fun queryExistingNames(collection: Uri, relativePath: String): Set<String> {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val names = mutableSetOf<String>()

        context.contentResolver.query(
            collection,
            projection,
            selection,
            arrayOf(relativePath),
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            if (index >= 0) {
                while (cursor.moveToNext()) {
                    cursor.getString(index)?.let { names += it }
                }
            }
        }

        return names
    }

    private fun defaultMimeType(entry: TrashEntry): String {
        val extension = entry.name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: if (entry.type == MediaType.IMAGE) "image/jpeg" else "video/mp4"
    }

    private fun isMediaStoreUri(uri: Uri): Boolean = uri.authority == "media"

    private fun copyAndHash(source: Uri, target: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val input = context.contentResolver.openInputStream(source)
            ?: error("Cannot open source file")

        input.use { sourceStream ->
            target.outputStream().use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = sourceStream.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
        }

        return digest.digest().toHex()
    }

    private fun hashFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun uniqueTrashName(name: String, timestamp: Long): String {
        var candidate = "${timestamp}_$name"
        var index = 1
        while (File(trashDir, candidate).exists()) {
            candidate = "${timestamp}_${index}_$name"
            index++
        }
        return candidate
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { byte -> ((byte.toInt() and 0xFF) + 0x100).toString(16).substring(1) }

    private suspend fun readEntries(): List<TrashEntry> {
        val content = readAppFile(MANIFEST_FILE) ?: return emptyList()
        return runCatching {
            json.decodeFromString(serializer, content)
        }.getOrElse { emptyList() }
    }

    private suspend fun writeEntries(entries: List<TrashEntry>) {
        writeAppFile(MANIFEST_FILE, json.encodeToString(serializer, entries)).getOrThrow()
    }

    private companion object {
        const val MANIFEST_FILE = "trash.json"
        const val BUFFER_SIZE = 64 * 1024
    }
}
