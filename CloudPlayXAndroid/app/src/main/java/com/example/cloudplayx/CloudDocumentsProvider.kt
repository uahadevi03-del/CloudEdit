package com.example.cloudplayx

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import android.widget.Toast
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

class CloudDocumentsProvider : DocumentsProvider() {

    companion object {
        private const val ROOT_ID_TERABOX = "terabox_root"
        private const val DOC_ID_TERABOX_ROOT = "terabox:/"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
        )

        fun notifyRootsChanged(context: Context) {
            val rootsUri = DocumentsContract.buildRootsUri("${context.packageName}.documents")
            context.contentResolver.notifyChange(rootsUri, null)
        }
    }

    private lateinit var authManager: AuthManager
    private lateinit var driveManager: CloudDriveManager
    private lateinit var ioHandler: Handler
    private val mainHandler = Handler(Looper.getMainLooper())
    private val itemCache = ConcurrentHashMap<String, TeraBoxItem>()
    private val pendingUploads = ConcurrentHashMap<String, File>()

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        authManager = AuthManager(ctx.applicationContext)
        driveManager = CloudDriveManager(ctx.applicationContext)
        val thread = HandlerThread("CloudPlayXUploadIO").apply { start() }
        ioHandler = Handler(thread.looper)
        return true
    }

    private fun showToast(msg: String) {
        val ctx = context ?: return
        mainHandler.post {
            Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun requireClient(): TeraBoxApiClient {
        val cookies = authManager.getToken(AuthManager.Provider.TERA_BOX)
            ?: throw FileNotFoundException("TeraBox is not connected")
        return TeraBoxApiClient(cookies, authManager.getTeraBoxHost())
    }

    private fun authority(): String = "${context!!.packageName}.documents"

    private fun toPath(documentId: String): String {
        val raw = documentId.removePrefix("terabox:")
        return if (raw.isBlank()) "/" else raw
    }

    private fun toDocId(path: String): String {
        val clean = if (path.startsWith("/")) path else "/$path"
        return "terabox:$clean"
    }

    private fun parentPathOf(path: String): String {
        if (path == "/" || !path.contains("/")) return "/"
        val idx = path.lastIndexOf('/')
        return if (idx <= 0) "/" else path.substring(0, idx)
    }

    private fun sanitizeName(name: String): String {
        val cleaned = name
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim()
            .trimEnd('.')
            .trim()
        return if (cleaned.isBlank()) "unnamed" else cleaned
    }

    private fun joinPath(parentPath: String, name: String): String {
        val cleanName = sanitizeName(name)
        return if (parentPath == "/") "/$cleanName" else "${parentPath.trimEnd('/')}/$cleanName"
    }

    private fun notifyChildrenChanged(parentDocId: String) {
        val ctx = context ?: return
        val uri = DocumentsContract.buildChildDocumentsUri(authority(), parentDocId)
        ctx.contentResolver.notifyChange(uri, null)
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val cookies = authManager.getToken(AuthManager.Provider.TERA_BOX)
        if (!cookies.isNullOrBlank()) {
            result.newRow().apply {
                add(Root.COLUMN_ROOT_ID, ROOT_ID_TERABOX)
                add(Root.COLUMN_TITLE, "TeraBox (CLOUDPLAY X)")
                add(Root.COLUMN_SUMMARY, authManager.getTeraBoxHost())
                add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
                add(Root.COLUMN_DOCUMENT_ID, DOC_ID_TERABOX_ROOT)
                add(Root.COLUMN_MIME_TYPES, "*/*")
                add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            }
        }
        return result
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parentPath = toPath(parentDocumentId).trimEnd('/')
        val childPath = toPath(documentId)
        if (parentPath.isEmpty()) return childPath.startsWith("/")
        return childPath == parentPath || childPath.startsWith("$parentPath/")
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        if (documentId == DOC_ID_TERABOX_ROOT) {
            result.newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, DOC_ID_TERABOX_ROOT)
                add(Document.COLUMN_DISPLAY_NAME, "TeraBox")
                add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE)
                add(Document.COLUMN_SIZE, 0L)
                add(Document.COLUMN_LAST_MODIFIED, System.currentTimeMillis())
            }
            return result
        }

        val item = itemCache[documentId]
        if (item != null) {
            includeItem(result, item)
        } else {
            val path = toPath(documentId)
            val name = path.substringAfterLast('/').ifBlank { "TeraBox" }
            val pendingFile = pendingUploads[documentId]
            result.newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, documentId)
                add(Document.COLUMN_DISPLAY_NAME, name)
                add(Document.COLUMN_MIME_TYPE, guessMimeType(name, isDir = false))
                add(
                    Document.COLUMN_FLAGS,
                    Document.FLAG_SUPPORTS_WRITE or
                        Document.FLAG_SUPPORTS_DELETE or
                        Document.FLAG_SUPPORTS_RENAME or
                        Document.FLAG_SUPPORTS_MOVE or
                        Document.FLAG_SUPPORTS_COPY
                )
                add(Document.COLUMN_SIZE, pendingFile?.length() ?: 0L)
                add(Document.COLUMN_LAST_MODIFIED, System.currentTimeMillis())
            }
        }
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val cookies = authManager.getToken(AuthManager.Provider.TERA_BOX) ?: return result
        val dirPath = toPath(parentDocumentId)

        try {
            val client = TeraBoxApiClient(cookies, authManager.getTeraBoxHost())
            val items = client.listDirectory(dirPath)
            for (item in items) {
                val docId = toDocId(item.path)
                itemCache[docId] = item
                includeItem(result, item)
            }
        } catch (_: Exception) {
        }
        return result
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String
    ): String {
        val parentPath = toPath(parentDocumentId)
        val newPath = joinPath(parentPath, displayName)
        val newDocId = toDocId(newPath)

        if (mimeType == Document.MIME_TYPE_DIR) {
            val res = requireClient().createFolder(newPath)
            if (!res.ok) {
                showToast(res.message.ifBlank { "Failed to create folder" })
                throw FileNotFoundException(res.message.ifBlank { "Failed to create folder $newPath" })
            }
            itemCache[newDocId] = TeraBoxItem(
                fsId = 0L,
                name = displayName,
                path = newPath,
                isDir = true,
                size = 0L,
                modifiedMs = System.currentTimeMillis(),
                dlink = ""
            )
            notifyChildrenChanged(parentDocumentId)
            return newDocId
        }

        val stagingDir = File(driveManager.getCacheRoot(), "pending_uploads").apply { mkdirs() }
        val safeFile = File(
            stagingDir,
            "${System.currentTimeMillis()}_${displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
        )
        safeFile.createNewFile()
        pendingUploads[newDocId] = safeFile
        itemCache[newDocId] = TeraBoxItem(
            fsId = 0L,
            name = displayName,
            path = newPath,
            isDir = false,
            size = 0L,
            modifiedMs = System.currentTimeMillis(),
            dlink = ""
        )
        notifyChildrenChanged(parentDocumentId)
        return newDocId
    }

    override fun deleteDocument(documentId: String) {
        val path = toPath(documentId)
        if (path == "/") throw FileNotFoundException("Cannot delete root directory")

        pendingUploads.remove(documentId)?.delete()
        val res = requireClient().deletePath(path)
        if (!res.ok) {
            showToast(res.message.ifBlank { "Delete failed" })
            throw FileNotFoundException(res.message)
        }
        itemCache.remove(documentId)
        notifyChildrenChanged(toDocId(parentPathOf(path)))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val oldPath = toPath(documentId)
        val parentPath = parentPathOf(oldPath)
        val res = requireClient().renamePath(oldPath, displayName)
        if (!res.ok) {
            showToast(res.message.ifBlank { "Rename failed" })
            throw FileNotFoundException(res.message)
        }

        val newPath = joinPath(parentPath, displayName)
        val newDocId = toDocId(newPath)
        val oldItem = itemCache.remove(documentId)
        if (oldItem != null) {
            itemCache[newDocId] = oldItem.copy(name = displayName, path = newPath)
        }
        notifyChildrenChanged(toDocId(parentPath))
        return newDocId
    }

    override fun moveDocument(
        sourceDocumentId: String,
        sourceParentDocumentId: String,
        targetParentDocumentId: String
    ): String {
        val srcPath = toPath(sourceDocumentId)
        val destDir = toPath(targetParentDocumentId)
        val name = srcPath.substringAfterLast('/')
        val res = requireClient().movePath(srcPath, destDir, name)
        if (!res.ok) {
            showToast(res.message.ifBlank { "Move failed" })
            throw FileNotFoundException(res.message)
        }

        val newPath = joinPath(destDir, name)
        val newDocId = toDocId(newPath)
        val oldItem = itemCache.remove(sourceDocumentId)
        if (oldItem != null) {
            itemCache[newDocId] = oldItem.copy(path = newPath)
        }
        notifyChildrenChanged(sourceParentDocumentId)
        notifyChildrenChanged(targetParentDocumentId)
        return newDocId
    }

    override fun copyDocument(
        sourceDocumentId: String,
        targetParentDocumentId: String
    ): String {
        val srcPath = toPath(sourceDocumentId)
        val destDir = toPath(targetParentDocumentId)
        val name = srcPath.substringAfterLast('/')
        val res = requireClient().copyPath(srcPath, destDir, name)
        if (!res.ok) {
            showToast(res.message.ifBlank { "Copy failed" })
            throw FileNotFoundException(res.message)
        }

        val newPath = joinPath(destDir, name)
        val newDocId = toDocId(newPath)
        val oldItem = itemCache[sourceDocumentId]
        if (oldItem != null) {
            itemCache[newDocId] = oldItem.copy(path = newPath)
        }
        notifyChildrenChanged(targetParentDocumentId)
        return newDocId
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val remotePath = toPath(documentId)
        val client = requireClient()

        if (mode.contains("w")) {
            val stagingDir = File(driveManager.getCacheRoot(), "pending_uploads").apply { mkdirs() }
            val name = remotePath.substringAfterLast('/').ifBlank { "upload.bin" }
            val stagingFile = pendingUploads[documentId] ?: File(
                stagingDir,
                "${System.currentTimeMillis()}_${name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
            ).also { pendingUploads[documentId] = it }

            val accessMode = ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_TRUNCATE or
                ParcelFileDescriptor.MODE_READ_WRITE

            return ParcelFileDescriptor.open(stagingFile, accessMode, ioHandler) { closeErr ->
                if (closeErr == null) {
                    try {
                        val res = client.uploadFile(remotePath, stagingFile)
                        if (res.ok) {
                            itemCache[documentId] = TeraBoxItem(
                                fsId = 0L,
                                name = name,
                                path = remotePath,
                                isDir = false,
                                size = stagingFile.length(),
                                modifiedMs = System.currentTimeMillis(),
                                dlink = ""
                            )
                            showToast("Uploaded to TeraBox: $name")
                        } else {
                            showToast(res.message.ifBlank { "Upload failed: $name" })
                        }
                    } catch (e: Exception) {
                        showToast("Upload error: ${e.message}")
                    } finally {
                        pendingUploads.remove(documentId)
                        stagingFile.delete()
                        notifyChildrenChanged(toDocId(parentPathOf(remotePath)))
                    }
                }
            }
        }

        pendingUploads[documentId]?.let { localPending ->
            if (localPending.exists()) {
                return ParcelFileDescriptor.open(localPending, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }

        val fallbackName = remotePath.substringAfterLast('/').ifBlank { "file" }
        val item = itemCache[documentId] ?: TeraBoxItem(
            fsId = 0L,
            name = fallbackName,
            path = remotePath,
            isDir = false,
            size = 0L,
            modifiedMs = System.currentTimeMillis(),
            dlink = ""
        )

        val safeName = "${remotePath.hashCode()}_${item.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
        val cacheFile = File(driveManager.getCacheRoot(), safeName)
        synchronized(safeName.intern()) {
            if (!cacheFile.exists() || cacheFile.length() == 0L) {
                var lastError: Exception? = null
                for (attempt in 1..2) {
                    try {
                        val targetItem = if (attempt == 1) item else item.copy(dlink = "")
                        val downloadUrl = client.resolveDownloadUrl(targetItem)
                            ?: throw FileNotFoundException("No download link for ${item.name}")
                        client.downloadToFile(downloadUrl, cacheFile)
                        lastError = null
                        break
                    } catch (e: Exception) {
                        cacheFile.delete()
                        lastError = e
                    }
                }
                if (lastError != null) {
                    showToast("Play/Download error: ${lastError.message}")
                    throw FileNotFoundException("Download failed: ${lastError.message}")
                }
            }
        }
        return ParcelFileDescriptor.open(cacheFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun includeItem(cursor: MatrixCursor, item: TeraBoxItem) {
        val docId = toDocId(item.path)
        val flags = if (item.isDir) {
            Document.FLAG_DIR_SUPPORTS_CREATE or
                Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or
                Document.FLAG_SUPPORTS_MOVE or
                Document.FLAG_SUPPORTS_COPY
        } else {
            Document.FLAG_SUPPORTS_WRITE or
                Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or
                Document.FLAG_SUPPORTS_MOVE or
                Document.FLAG_SUPPORTS_COPY
        }
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, docId)
            add(Document.COLUMN_DISPLAY_NAME, item.name)
            add(Document.COLUMN_MIME_TYPE, guessMimeType(item.name, item.isDir))
            add(Document.COLUMN_FLAGS, flags)
            add(Document.COLUMN_SIZE, item.size)
            add(Document.COLUMN_LAST_MODIFIED, item.modifiedMs)
        }
    }

    private fun guessMimeType(name: String, isDir: Boolean): String {
        if (isDir) return Document.MIME_TYPE_DIR
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isBlank()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }
}
