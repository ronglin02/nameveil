package com.ronglin.nameveil

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import com.ronglin.nameveil.core.PlatformGateway
import com.ronglin.nameveil.core.StorageItem
import com.ronglin.nameveil.core.StorageLocation
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
private const val DOWNLOADS_AUTHORITY = "com.android.providers.downloads.documents"

internal fun resolveDocumentPath(
    authority: String?,
    docId: String,
    primaryRoot: Path,
    documentsRoot: Path,
    downloadsRoot: Path,
    storageRoot: Path = Paths.get("/storage"),
    volumeRoots: Map<String, Path> = emptyMap(),
): Path? {
    if (docId.isBlank()) return null
    return when (authority) {
        EXTERNAL_STORAGE_AUTHORITY -> {
            val colon = docId.indexOf(':')
            val volume = if (colon >= 0) docId.substring(0, colon) else docId
            val relative = if (colon >= 0) docId.substring(colon + 1).trimStart('/') else ""
            val base = when (volume.lowercase()) {
                "primary" -> primaryRoot
                "home" -> documentsRoot
                else -> if (volume.isBlank()) return null else volumeRoots[volume.lowercase()] ?: storageRoot.resolve(volume)
            }.toAbsolutePath().normalize()
            val resolved = if (relative.isEmpty()) base else base.resolve(relative).normalize()
            resolved.takeIf { it.startsWith(base) }
        }
        DOWNLOADS_AUTHORITY -> when {
            docId == "downloads" -> downloadsRoot.toAbsolutePath().normalize()
            docId.startsWith("raw:") -> {
                val raw = docId.removePrefix("raw:")
                raw.takeIf { it.isNotBlank() }?.let { Paths.get(it).toAbsolutePath().normalize() }
            }
            else -> null
        }
        else -> null
    }
}

class AndroidStorageGateway(
    context: Context,
) : PlatformGateway {
    private val appContext: Context = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver
    private val secureRandom = SecureRandom()
    private var launchPicker: (() -> Unit)? = null
    private var pendingPicker: Continuation<StorageLocation?>? = null
    private var permissionRequester: (() -> Boolean)? = null

    @Volatile
    private var directFileAccessEnabled: Boolean = true

    override val supportsAllFilesAccessControl: Boolean get() = true

    override fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            appContext.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
                appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    override fun requestAllFilesAccess(): Boolean = permissionRequester?.invoke() ?: hasAllFilesAccess()

    override fun setDirectFileAccessEnabled(enabled: Boolean) {
        directFileAccessEnabled = enabled
    }

    private val useDirectFiles: Boolean
        get() = directFileAccessEnabled && hasAllFilesAccess()

    fun bindPicker(launcher: () -> Unit) {
        launchPicker = launcher
    }

    fun unbindPicker(launcher: () -> Unit) {
        if (launchPicker === launcher) launchPicker = null
    }

    fun bindPermissionRequester(requester: () -> Boolean) {
        permissionRequester = requester
    }

    fun unbindPermissionRequester(requester: () -> Boolean) {
        if (permissionRequester === requester) permissionRequester = null
    }

    fun completePicker(treeUri: Uri?) {
        val continuation = pendingPicker ?: return
        pendingPicker = null
        if (treeUri == null) {
            continuation.resume(null)
            return
        }

        runCatching {
            resolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }

        val documentUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val localPath = resolveDirectUriPath(documentUri.toString())
        val name = localPath?.fileName?.toString()?.takeIf { it.isNotBlank() }
            ?: queryName(documentUri).ifBlank { "已选目录" }
        continuation.resume(
            StorageLocation(
                rootId = documentUri.toString(),
                displayName = name,
                displayPath = localPath?.let { "Android / $it" } ?: "Android / $name",
            ),
        )
    }

    override suspend fun pickDirectory(): StorageLocation? = suspendCancellableCoroutine { continuation ->
        check(pendingPicker == null) { "已有目录选择窗口正在打开" }
        val launcher = checkNotNull(launchPicker) { "目录选择器尚未初始化" }
        pendingPicker = continuation
        continuation.invokeOnCancellation { pendingPicker = null }
        launcher()
    }

    override suspend fun listChildren(directoryId: String): List<StorageItem> = withContext(Dispatchers.IO) {
        resolveDirectDirectory(directoryId)?.let { directory ->
            Files.newDirectoryStream(directory).use { stream ->
                return@withContext stream.map { child ->
                    val isDirectory = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                    StorageItem(
                        id = child.toAbsolutePath().normalize().toString(),
                        name = child.fileName.toString(),
                        isDirectory = isDirectory,
                    )
                }.toList()
            }
        }

        val directoryUri = Uri.parse(directoryId)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            directoryUri,
            DocumentsContract.getDocumentId(directoryUri),
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )

        val result = mutableListOf<StorageItem>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val childUri = DocumentsContract.buildDocumentUriUsingTree(
                    directoryUri,
                    cursor.getString(idIndex),
                )
                result += StorageItem(
                    id = childUri.toString(),
                    name = cursor.getString(nameIndex).orEmpty(),
                    isDirectory = cursor.getString(mimeIndex) == DocumentsContract.Document.MIME_TYPE_DIR,
                )
            }
        } ?: error("Android 无法读取该目录，请重新授权")
        result
    }

    override suspend fun readBytes(fileId: String): ByteArray = withContext(Dispatchers.IO) {
        resolveDirectReadableFile(fileId)?.let { path ->
            return@withContext Files.readAllBytes(path)
        }
        resolver.openInputStream(Uri.parse(fileId))?.use { it.readBytes() }
            ?: error("无法打开 NameVeil 配置")
    }

    override suspend fun createFile(
        directoryId: String,
        name: String,
        mimeType: String,
        content: ByteArray,
    ): String = withContext(Dispatchers.IO) {
        require('/' !in name) { "文件名不能包含路径分隔符" }
        resolveDirectDirectory(directoryId)?.let { directory ->
            val target = directory.resolve(name).normalize()
            require(target.parent == directory) { "文件名无效：$name" }
            try {
                Files.write(target, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            } catch (exists: FileAlreadyExistsException) {
                throw exists
            } catch (error: Exception) {
                runCatching { Files.deleteIfExists(target) }
                throw error
            }
            return@withContext target.toAbsolutePath().normalize().toString()
        }

        val uri = DocumentsContract.createDocument(resolver, Uri.parse(directoryId), mimeType, name)
            ?: error("目录提供方拒绝创建 NameVeil 配置")
        try {
            resolver.openOutputStream(uri, "wt")?.use { it.write(content) }
                ?: error("无法写入 NameVeil 配置")
        } catch (error: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw error
        }
        uri.toString()
    }

    override suspend fun rename(itemId: String, newName: String): String = withContext(Dispatchers.IO) {
        require('/' !in newName) { "文件名不能包含路径分隔符" }
        resolveDirectWritableFile(itemId)?.let { source ->
            val parent = requireNotNull(source.parent) { "无法定位目标目录：$itemId" }
            val target = parent.resolve(newName).normalize()
            require(target.parent == parent) { "文件名无效：$newName" }
            Files.move(source, target)
            return@withContext target.toAbsolutePath().normalize().toString()
        }
        DocumentsContract.renameDocument(resolver, Uri.parse(itemId), newName)?.toString()
            ?: error("目录提供方拒绝改名：$newName")
    }

    override suspend fun delete(fileId: String) = withContext(Dispatchers.IO) {
        resolveDirectWritableFile(fileId)?.let { path ->
            Files.delete(path)
            return@withContext
        }
        check(DocumentsContract.deleteDocument(resolver, Uri.parse(fileId))) { "目录提供方拒绝删除 NameVeil 配置" }
    }

    override fun secureRandomBytes(size: Int): ByteArray = ByteArray(size).also(secureRandom::nextBytes)

    override fun encryptAesGcm(
        plaintext: ByteArray,
        password: String,
        salt: ByteArray,
        nonce: ByteArray,
        iterations: Int,
        associatedData: ByteArray,
    ): ByteArray = aesGcm(Cipher.ENCRYPT_MODE, plaintext, password, salt, nonce, iterations, associatedData)

    override fun decryptAesGcm(
        ciphertext: ByteArray,
        password: String,
        salt: ByteArray,
        nonce: ByteArray,
        iterations: Int,
        associatedData: ByteArray,
    ): ByteArray = aesGcm(Cipher.DECRYPT_MODE, ciphertext, password, salt, nonce, iterations, associatedData)

    override fun currentTimeMillis(): Long = System.currentTimeMillis()

    private fun resolveDirectDirectory(idOrUri: String): Path? {
        val path = resolveDirectPath(idOrUri) ?: return null
        if (!idOrUri.startsWith("content://")) return path
        return path.takeIf { Files.isDirectory(it) && Files.isReadable(it) && Files.isWritable(it) }
    }

    private fun resolveDirectReadableFile(idOrUri: String): Path? {
        val path = resolveDirectPath(idOrUri) ?: return null
        if (!idOrUri.startsWith("content://")) return path
        return path.takeIf { Files.isRegularFile(it) && Files.isReadable(it) }
    }

    private fun resolveDirectWritableFile(idOrUri: String): Path? {
        val path = resolveDirectPath(idOrUri) ?: return null
        if (!idOrUri.startsWith("content://")) return path
        return path.takeIf { Files.exists(it) && it.parent?.let(Files::isWritable) == true }
    }

    private fun resolveDirectPath(idOrUri: String): Path? {
        if (!idOrUri.startsWith("content://")) {
            return Paths.get(idOrUri).toAbsolutePath().normalize()
        }
        if (!useDirectFiles) return null
        return resolveDirectUriPath(idOrUri)
    }

    private fun resolveDirectUriPath(uriString: String): Path? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrElse {
            runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        } ?: return null
        resolveDocumentPath(
            authority = uri.authority,
            docId = docId,
            primaryRoot = Environment.getExternalStorageDirectory().toPath(),
            documentsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).toPath(),
            downloadsRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).toPath(),
            volumeRoots = externalVolumeRoots(),
        )?.let { return it }

        if (uri.authority == DOWNLOADS_AUTHORITY) {
            return queryDataPath(uri)
        }
        return null
    }

    private fun queryDataPath(uri: Uri): Path? = runCatching {
        resolver.query(uri, arrayOf("_data"), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val raw = cursor.getString(0)
                if (!raw.isNullOrBlank()) Paths.get(raw).toAbsolutePath().normalize() else null
            } else {
                null
            }
        }
    }.getOrNull()

    private fun externalVolumeRoots(): Map<String, Path> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyMap()
        val manager = appContext.getSystemService(StorageManager::class.java) ?: return emptyMap()
        return buildMap {
            manager.storageVolumes.forEach { volume ->
                val uuid = volume.uuid ?: return@forEach
                val directory = volume.directory ?: return@forEach
                put(uuid.lowercase(), directory.toPath().toAbsolutePath().normalize())
            }
        }
    }

    private fun queryName(uri: Uri): String {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        return resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
        }.orEmpty()
    }

    private fun aesGcm(
        mode: Int,
        input: ByteArray,
        password: String,
        salt: ByteArray,
        nonce: ByteArray,
        iterations: Int,
        associatedData: ByteArray,
    ): ByteArray {
        val keyBytes = derivePbkdf2Sha256(password, salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(associatedData)
            cipher.doFinal(input)
        } finally {
            keyBytes.fill(0)
        }
    }
}
