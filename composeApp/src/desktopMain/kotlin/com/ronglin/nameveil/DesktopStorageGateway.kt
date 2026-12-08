package com.ronglin.nameveil

import com.ronglin.nameveil.core.*
import java.nio.file.*
import javax.swing.*
import kotlin.coroutines.resume
import kotlinx.coroutines.*

class DesktopStorageGateway : JvmPlatformGateway() {
    /** Owner window so the chooser is modal and stays in front of the app. */
    var dialogParent: java.awt.Component? = null
    override val caseInsensitiveNames = System.getProperty("os.name").let { it.startsWith("Windows", true) || it.startsWith("Mac", true) }

    override suspend fun pickDirectory(): StorageLocation? = suspendCancellableCoroutine { c ->
        SwingUtilities.invokeLater {
            val chooser = JFileChooser().apply { dialogTitle = "选择要处理的目录"; fileSelectionMode = JFileChooser.DIRECTORIES_ONLY; isAcceptAllFileFilterUsed = false }
            val selected = if (chooser.showOpenDialog(dialogParent) == JFileChooser.APPROVE_OPTION) chooser.selectedFile.toPath().toAbsolutePath().normalize() else null
            if (c.isActive) c.resume(selected?.let(::locationOf))
        }
    }

    fun locationFor(directory: Path): StorageLocation {
        val norm = directory.toAbsolutePath().normalize()
        require(Files.isDirectory(norm)) { "目录不存在或无法读取：$norm" }
        return locationOf(norm)
    }

    override fun validateSavedLocation(location: StorageLocation): StorageLocation? = runCatching {
        Paths.get(location.rootId).toAbsolutePath().normalize().takeIf { Files.isDirectory(it) }?.let(::locationOf)
    }.getOrNull()

    private fun locationOf(p: Path) = StorageLocation(p.toString(), p.fileName?.toString().orEmpty().ifBlank { p.toString() }, p.toString())
    override suspend fun listChildren(directoryId: String) = withContext(Dispatchers.IO) { NioStorage.listChildren(Paths.get(directoryId)) }
    override suspend fun readBytes(fileId: String) = withContext(Dispatchers.IO) { NioStorage.readBytes(Paths.get(fileId)) }
    override suspend fun createFile(directoryId: String, name: String, mimeType: String, content: ByteArray) = withContext(Dispatchers.IO) { NioStorage.createFile(Paths.get(directoryId), name, content) }
    override suspend fun rename(itemId: String, newName: String) = withContext(Dispatchers.IO) { NioStorage.rename(Paths.get(itemId), newName) }
    override suspend fun delete(fileId: String) = withContext(Dispatchers.IO) { NioStorage.delete(Paths.get(fileId)) }
}
