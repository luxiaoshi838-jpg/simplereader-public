package com.simplereader.app.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import com.simplereader.app.data.cache.StructuredBookCache
import com.simplereader.app.data.db.SimpleReaderDatabase
import com.simplereader.app.data.entity.Book
import com.simplereader.app.reader.page.PageCacheStore
import com.simplereader.app.reader.ReaderDocumentLoader
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import kotlin.coroutines.coroutineContext

object ExternalBookStore {
    const val STATUS_PENDING = "EXTERNAL_PENDING"
    const val EXTRA_EXTERNAL_PENDING = "externalPendingShelfDecision"
    private const val STALE_PENDING_MS = 24L * 60L * 60L * 1000L

    data class Prepared(val bookId: Long, val pendingDecision: Boolean)

    suspend fun prepare(context: Context, database: SimpleReaderDatabase, uri: Uri, intentType: String? = null): Prepared {
        require(uri.scheme == "content") { "来源应用需要通过系统分享书籍文件" }
        val resolver = context.contentResolver
        var displayName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank)
            ?: "外部书籍"
        var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIndex >= 0) cursor.getString(nameIndex)?.takeIf(String::isNotBlank)?.let { displayName = it }
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex).takeIf { it >= 0L }
                    }
                }
        }
        val types = setOf(runCatching { resolver.getType(uri) }.getOrNull(), intentType)
            .mapNotNull { it?.substringBefore(';')?.trim()?.lowercase() }
        val format = when {
            displayName.endsWith(".txt", true) -> "TXT"
            displayName.endsWith(".epub", true) -> "EPUB"
            "application/epub+zip" in types -> "EPUB"
            "text/plain" in types || "text/*" in types -> "TXT"
            else -> error("简阅当前只能从其他应用打开 TXT 或 EPUB 文件")
        }
        if (!displayName.endsWith(".${format.lowercase()}", true)) displayName += ".${format.lowercase()}"

        val dao = database.bookDao()
        cleanupStale(context, database)
        val directory = managedDirectory(context).apply { mkdirs() }
        val safeName = displayName.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").take(120)
        val target = directory.resolve("${System.currentTimeMillis()}_${System.nanoTime()}_$safeName")
        var keepCopy = false
        try {
            resolver.openInputStream(uri)?.use { input ->
                target.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            } ?: error("无法读取外部文件")
            check(target.length() > 0L) { "外部文件为空或复制失败" }
            check(size == null || size == 0L || size == target.length()) { "外部文件复制不完整" }

            val existing = dao.getByFileNameAndSize(displayName, target.length())
            if (existing != null && existing.fileStatus == "AVAILABLE") {
                val source = ReaderDocumentLoader.resolveDocument(context, existing)
                if (source != null && matchesExisting(context, source, target)) return Prepared(existing.id, false)
            }

            val book = Book(
                title = displayName.removeSuffixIgnoreCase(".txt").removeSuffixIgnoreCase(".epub"),
                filePath = target.absolutePath,
                format = format,
                groupId = null,
                fileName = displayName,
                fileSize = target.length(),
                lastModified = target.lastModified().takeIf { it > 0L },
                fileStatus = STATUS_PENDING
            )
            val id = dao.insert(book)
            check(id > 0L) { "临时阅读记录创建失败" }
            keepCopy = true
            return Prepared(id, true)
        } finally {
            if (!keepCopy) target.delete()
        }
    }

    private suspend fun matchesExisting(context: Context, source: DocumentFile, target: File): Boolean =
        try {
            context.contentResolver.openInputStream(source.uri)?.use { original ->
                target.inputStream().use { copy -> sameContents(original, copy) }
            } ?: false
        } catch (_: java.io.IOException) {
            false
        } catch (_: SecurityException) {
            false
        }

    internal suspend fun sameContents(first: InputStream, second: InputStream): Boolean {
        val left = ByteArray(32 * 1024)
        val right = ByteArray(left.size)
        while (true) {
            coroutineContext.ensureActive()
            val count = readBlock(first, left)
            if (count != readBlock(second, right)) return false
            if (count == 0) return true
            for (i in 0 until count) if (left[i] != right[i]) return false
        }
    }

    private fun readBlock(input: InputStream, buffer: ByteArray): Int {
        var size = 0
        while (size < buffer.size) {
            val read = input.read(buffer, size, buffer.size - size)
            if (read < 0) break
            size += read
        }
        return size
    }

    suspend fun confirm(database: SimpleReaderDatabase, bookId: Long) {
        database.bookDao().updateFileStatus(bookId, "AVAILABLE")
    }

    suspend fun discard(context: Context, database: SimpleReaderDatabase, bookId: Long) {
        val book = database.withTransaction {
            val pending = database.bookDao().getBook(bookId)
                ?.takeIf { it.fileStatus == STATUS_PENDING } ?: return@withTransaction null
            database.bookmarkDao().deleteByBookId(bookId)
            database.readProgressDao().deleteByBookId(bookId)
            database.bookDao().deleteById(bookId)
            pending
        } ?: return
        StructuredBookCache.clearBook(context, bookId)
        PageCacheStore.clearBook(context, bookId)
        deleteManagedFile(context, book.filePath)
    }

    suspend fun cleanupStale(context: Context, database: SimpleReaderDatabase) {
        val cutoff = System.currentTimeMillis() - STALE_PENDING_MS
        database.bookDao().getByFileStatus(STATUS_PENDING)
            .filter { it.addTime in 1 until cutoff }
            .forEach { discard(context, database, it.id) }
    }

    private fun managedDirectory(context: Context): File = File(context.filesDir, "external_books")

    private fun deleteManagedFile(context: Context, path: String) {
        runCatching {
            val root = managedDirectory(context).canonicalFile
            val file = File(path).canonicalFile
            if (file.path.startsWith(root.path + File.separator)) file.delete()
        }
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String =
        if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length) else this
}
