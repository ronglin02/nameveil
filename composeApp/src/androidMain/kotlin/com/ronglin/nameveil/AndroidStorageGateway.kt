package com.ronglin.nameveil

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import com.ronglin.nameveil.core.*
import java.nio.file.*
import kotlin.coroutines.*
import kotlinx.coroutines.*

private const val EXT_AUTH = "com.android.externalstorage.documents"
private const val DL_AUTH = "com.android.providers.downloads.documents"

internal fun resolveDocumentPath(
    authority: String?, docId: String, primaryRoot: Path, documentsRoot: Path, downloadsRoot: Path,
    storageRoot: Path = Paths.get("/storage"), volumeRoots: Map<String, Path> = emptyMap(),
): Path? {
    if (docId.isBlank()) return null
    return when (authority) {
        EXT_AUTH -> {
            val i = docId.indexOf(':')
            val vol = if (i >= 0) docId.substring(0, i) else docId
            val rel = if (i >= 0) docId.substring(i + 1).trimStart('/') else ""
            val base = when (vol.lowercase()) {
                "primary" -> primaryRoot
                "home" -> documentsRoot
                else -> if (vol.isBlank()) return null else volumeRoots[vol.lowercase()] ?: storageRoot.resolve(vol)
            }.toAbsolutePath().normalize()
            (if (rel.isEmpty()) base else base.resolve(rel).normalize()).takeIf { it.startsWith(base) }
        }
        DL_AUTH -> when {
            docId == "downloads" -> downloadsRoot.toAbsolutePath().normalize()
            docId.startsWith("raw:") -> docId.removePrefix("raw:").takeIf { it.isNotBlank() }?.let { Paths.get(it).toAbsolutePath().normalize() }
            else -> null
        }
        else -> null
    }
}

internal fun formatAndroidDisplayPath(path: Path, primaryRoot: Path, storageRoot: Path = Paths.get("/storage")): String {
    val norm = path.toAbsolutePath().normalize(); val primary = primaryRoot.toAbsolutePath().normalize(); val storage = storageRoot.toAbsolutePath().normalize()
    if (norm == primary) return "内部存储"
    if (norm.startsWith(primary)) return "内部存储 / " + primary.relativize(norm).joinToString(" / ")
    if (norm.startsWith(storage) && norm != storage) {
        val rel = storage.relativize(norm); val vol = "存储卡 (${rel.getName(0)})"
        return if (rel.nameCount == 1) vol else "$vol / " + (1 until rel.nameCount).joinToString(" / ") { rel.getName(it).toString() }
    }
    return norm.toString()
}

class AndroidStorageGateway(context: Context) : JvmPlatformGateway() {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private var launchPicker: (() -> Unit)? = null
    private var pendingPicker: Continuation<StorageLocation?>? = null
    private var permissionRequester: (() -> Boolean)? = null
    @Volatile private var directFileAccessEnabled = true

    override val supportsAllFilesAccessControl get() = true
    override val caseInsensitiveNames get() = true
    override val useInAppDirectoryPicker get() = useDirectFiles
    private val useDirectFiles get() = directFileAccessEnabled && hasAllFilesAccess()

    override fun hasAllFilesAccess() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
    else appContext.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED && appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    override fun requestAllFilesAccess() = permissionRequester?.invoke() ?: hasAllFilesAccess()
    override fun setDirectFileAccessEnabled(enabled: Boolean) { directFileAccessEnabled = enabled }

    override fun quickRoots(): List<QuickRoot> {
        val primary = primaryRoot()
        return buildList {
            add(QuickRoot("内部存储", primary.toString()))
            listOf("Download", "Pictures", "DCIM", "Movies", "Documents").forEach { name ->
                primary.resolve(name).takeIf { Files.isDirectory(it) && Files.isReadable(it) }?.let { add(QuickRoot(name, it.toString())) }
            }
            externalVolumeRoots().forEach { (uuid, dir) ->
                if (Files.isDirectory(dir) && Files.isReadable(dir)) add(QuickRoot("存储卡 (${uuid.uppercase()})", dir.toString()))
            }
        }
    }

    override suspend fun browseDirectory(path: String?, showHidden: Boolean): BrowsableDirectory? = withContext(Dispatchers.IO) {
        if (!useDirectFiles) return@withContext null
        val primary = primaryRoot()
        val requested = path?.takeIf { it.isNotBlank() }?.let { runCatching { Paths.get(it).toAbsolutePath().normalize() }.getOrNull() }
        val target = requested?.takeIf { Files.isDirectory(it) && Files.isReadable(it) } ?: primary
        if (!Files.isDirectory(target) || !Files.isReadable(target)) return@withContext null

        val volumes = listOf(QuickRoot("内部存储", primary.toString()) to primary) +
            externalVolumeRoots().map { (uuid, dir) -> QuickRoot("存储卡 (${uuid.uppercase()})", dir.toString()) to dir }
        val owner = volumes.firstOrNull { target.startsWith(it.second) }
        val parentPath = if (owner == null || target != owner.second) target.parent?.toString() else null
        val breadcrumbs = buildList {
            if (owner == null) add(QuickRoot(target.fileName?.toString().orEmpty().ifBlank { target.toString() }, target.toString()))
            else {
                add(owner.first)
                if (target != owner.second) {
                    var acc = owner.second
                    owner.second.relativize(target).forEach { seg -> acc = acc.resolve(seg); add(QuickRoot(seg.toString(), acc.toString())) }
                }
            }
        }
        val subdirs = Files.newDirectoryStream(target).use { s ->
            s.asSequence().filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(it) }
                .map { it.toAbsolutePath().normalize() }.filter { showHidden || !it.fileName.toString().startsWith(".") }
                .sortedBy { it.fileName.toString().lowercase() }
                .map { StorageLocation(it.toString(), it.fileName.toString(), formatAndroidDisplayPath(it, primary)) }.toList()
        }
        val label = if (owner != null && target == owner.second) owner.first.label else target.fileName?.toString().orEmpty().ifBlank { target.toString() }
        BrowsableDirectory(StorageLocation(target.toString(), label, formatAndroidDisplayPath(target, primary)), parentPath, breadcrumbs, subdirs)
    }

    fun bindPicker(l: () -> Unit) { launchPicker = l }
    fun unbindPicker(l: () -> Unit) { if (launchPicker === l) launchPicker = null }
    fun bindPermissionRequester(r: () -> Boolean) { permissionRequester = r }
    fun unbindPermissionRequester(r: () -> Boolean) { if (permissionRequester === r) permissionRequester = null }
    private fun primaryRoot() = Environment.getExternalStorageDirectory().toPath().toAbsolutePath().normalize()
    private inline fun resolveDirect(id: String, checkUri: (Path) -> Boolean) =
        if (!id.startsWith("content://")) Paths.get(id).toAbsolutePath().normalize() else if (useDirectFiles) resolveDirectUriPath(id)?.takeIf(checkUri) else null

    fun completePicker(treeUri: Uri?) {
        val cont = pendingPicker ?: return; pendingPicker = null
        if (treeUri == null) { cont.resume(null); return }
        runCatching { resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val local = resolveDirectUriPath(docUri.toString())
        val name = local?.fileName?.toString()?.takeIf { it.isNotBlank() } ?: queryCol(docUri, DocumentsContract.Document.COLUMN_DISPLAY_NAME).orEmpty().ifBlank { "已选目录" }
        cont.resume(StorageLocation(docUri.toString(), name, local?.let { formatAndroidDisplayPath(it, primaryRoot()) } ?: "系统授权 / $name"))
    }

    override fun validateSavedLocation(location: StorageLocation): StorageLocation? {
        if (!location.rootId.startsWith("content://")) {
            if (!useDirectFiles) return null
            val p = runCatching { Paths.get(location.rootId).toAbsolutePath().normalize() }.getOrNull() ?: return null
            // Some devices mount SD cards read-only for direct paths even with all-files access; those need SAF.
            if (!Files.isDirectory(p) || !Files.isReadable(p) || !Files.isWritable(p)) return null
            val name = location.displayName.ifBlank { p.fileName?.toString().orEmpty().ifBlank { p.toString() } }
            return StorageLocation(p.toString(), name, formatAndroidDisplayPath(p, primaryRoot()))
        }
        val uri = runCatching { Uri.parse(location.rootId) }.getOrNull() ?: return null
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val treeUri = DocumentsContract.buildTreeDocumentUri(uri.authority, treeId)
        val hasGrant = resolver.persistedUriPermissions.any { it.uri == treeUri && it.isReadPermission && it.isWritePermission }
        if (!hasGrant) return null
        val local = resolveDirectUriPath(location.rootId)
        if (local != null && useDirectFiles && !Files.isDirectory(local)) return null
        if (queryCol(uri, DocumentsContract.Document.COLUMN_DOCUMENT_ID) == null) return null
        return local?.let { location.copy(displayPath = formatAndroidDisplayPath(it, primaryRoot())) } ?: location
    }

    override suspend fun pickDirectory(): StorageLocation? = suspendCancellableCoroutine { c ->
        check(pendingPicker == null) { "已有目录选择窗口正在打开" }
        val launcher = checkNotNull(launchPicker) { "目录选择器尚未初始化" }
        pendingPicker = c; c.invokeOnCancellation { pendingPicker = null }; launcher()
    }

    override suspend fun listChildren(directoryId: String): List<StorageItem> = withContext(Dispatchers.IO) {
        resolveDirect(directoryId) { Files.isDirectory(it) && Files.isReadable(it) && Files.isWritable(it) }?.let { return@withContext NioStorage.listChildren(it) }
        val dirUri = Uri.parse(directoryId)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(dirUri, DocumentsContract.getDocumentId(dirUri))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        buildList {
            resolver.query(childrenUri, cols, null, null, null)?.use { c ->
                val iId = c.getColumnIndexOrThrow(cols[0]); val iName = c.getColumnIndexOrThrow(cols[1]); val iMime = c.getColumnIndexOrThrow(cols[2])
                while (c.moveToNext()) add(StorageItem(DocumentsContract.buildDocumentUriUsingTree(dirUri, c.getString(iId)).toString(), c.getString(iName).orEmpty(), c.getString(iMime) == DocumentsContract.Document.MIME_TYPE_DIR))
            } ?: error("Android 无法读取该目录，请重新授权")
        }
    }

    override suspend fun readBytes(fileId: String): ByteArray = withContext(Dispatchers.IO) {
        resolveDirect(fileId) { Files.isRegularFile(it) && Files.isReadable(it) }?.let { return@withContext NioStorage.readBytes(it) }
        resolver.openInputStream(Uri.parse(fileId))?.use { it.readLimited() } ?: error("无法打开 NameVeil 配置")
    }

    override suspend fun createFile(directoryId: String, name: String, mimeType: String, content: ByteArray): String = withContext(Dispatchers.IO) {
        resolveDirect(directoryId) { Files.isDirectory(it) && Files.isReadable(it) && Files.isWritable(it) }?.let { return@withContext NioStorage.createFile(it, name, content) }
        val uri = DocumentsContract.createDocument(resolver, Uri.parse(directoryId), mimeType, name) ?: error("目录提供方拒绝创建 NameVeil 配置")
        try {
            resolver.openFileDescriptor(uri, "wt")?.let(ParcelFileDescriptor::AutoCloseOutputStream)?.use { it.write(content); runCatching { it.fd.sync() } }
                ?: error("无法写入 NameVeil 配置")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }; throw e
        }
        uri.toString()
    }

    override suspend fun rename(itemId: String, newName: String): String = withContext(Dispatchers.IO) {
        require('/' !in newName) { "文件名不能包含路径分隔符" }
        resolveDirect(itemId) { Files.exists(it) && it.parent?.let(Files::isWritable) == true }?.let { return@withContext NioStorage.rename(it, newName) }
        DocumentsContract.renameDocument(resolver, Uri.parse(itemId), newName)?.toString() ?: error("目录提供方拒绝改名：$newName")
    }

    override suspend fun delete(fileId: String) = withContext(Dispatchers.IO) {
        resolveDirect(fileId) { Files.exists(it) && it.parent?.let(Files::isWritable) == true }?.let { NioStorage.delete(it); return@withContext }
        check(DocumentsContract.deleteDocument(resolver, Uri.parse(fileId))) { "目录提供方拒绝删除 NameVeil 配置" }
    }

    private fun resolveDirectUriPath(uriString: String): Path? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrElse { runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() } ?: return null
        resolveDocumentPath(uri.authority, docId, primaryRoot(), Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).toPath(), Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).toPath(), volumeRoots = externalVolumeRoots())?.let { return it }
        return if (uri.authority == DL_AUTH) queryCol(uri, "_data")?.let { Paths.get(it).toAbsolutePath().normalize() } else null
    }

    private fun externalVolumeRoots(): Map<String, Path> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyMap()
        val mgr = appContext.getSystemService(StorageManager::class.java) ?: return emptyMap()
        return buildMap { mgr.storageVolumes.forEach { v -> val u = v.uuid ?: return@forEach; val d = v.directory ?: return@forEach; put(u.lowercase(), d.toPath().toAbsolutePath().normalize()) } }
    }

    private fun queryCol(uri: Uri, col: String): String? = runCatching {
        resolver.query(uri, arrayOf(col), null, null, null)?.use { if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) else null }
    }.getOrNull()
}
