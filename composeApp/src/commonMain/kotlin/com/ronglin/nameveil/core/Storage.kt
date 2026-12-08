package com.ronglin.nameveil.core

const val DEFAULT_WORKERS = 4
const val MAX_WORKERS = 16
/** Upper bound for reading a NAMEVEIL file, so a large unrelated file with that name cannot exhaust memory. */
const val MAX_CONFIG_BYTES = 64 * 1024 * 1024
internal expect fun automaticWorkers(): Int

@kotlinx.serialization.Serializable
data class StorageLocation(val rootId: String, val displayName: String, val displayPath: String)
data class StorageItem(val id: String, val name: String, val isDirectory: Boolean)
data class QuickRoot(val label: String, val path: String)
data class BrowsableDirectory(
    val location: StorageLocation,
    val parentPath: String?,
    val breadcrumbs: List<QuickRoot>,
    val subdirectories: List<StorageLocation>,
)

interface StorageGateway {
    val supportsAllFilesAccessControl: Boolean get() = false
    fun hasAllFilesAccess(): Boolean = true
    fun requestAllFilesAccess(): Boolean = hasAllFilesAccess()
    fun setDirectFileAccessEnabled(enabled: Boolean) {}
    val useInAppDirectoryPicker: Boolean get() = false
    suspend fun browseDirectory(path: String? = null, showHidden: Boolean = false): BrowsableDirectory? = null
    fun quickRoots(): List<QuickRoot> = emptyList()
    fun validateSavedLocation(location: StorageLocation): StorageLocation? = location
    /** True where "a.txt" and "A.txt" cannot coexist (Windows, macOS, Android shared storage). */
    val caseInsensitiveNames: Boolean get() = false

    suspend fun pickDirectory(): StorageLocation?
    suspend fun listChildren(directoryId: String): List<StorageItem>
    /** Implementations must refuse files larger than [MAX_CONFIG_BYTES]. */
    suspend fun readBytes(fileId: String): ByteArray
    suspend fun createFile(directoryId: String, name: String, mimeType: String, content: ByteArray): String
    suspend fun rename(itemId: String, newName: String): String
    suspend fun delete(fileId: String)
}

interface CryptoSupport {
    fun secureRandomBytes(size: Int): ByteArray
    fun encryptAesGcm(plaintext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray): ByteArray
    fun decryptAesGcm(ciphertext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray): ByteArray
    fun currentTimeMillis(): Long
}

interface PlatformGateway : StorageGateway, CryptoSupport
