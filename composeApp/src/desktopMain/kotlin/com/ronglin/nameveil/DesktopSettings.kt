package com.ronglin.nameveil

import com.ronglin.nameveil.core.MAX_WORKERS
import java.nio.file.*
import kotlinx.serialization.json.*

/**
 * Desktop settings. Default: `<config home>/NameVeil/settings.json` (`%APPDATA%` on Windows, `$XDG_CONFIG_HOME` or
 * `~/.config` on Linux). After "更改位置" the file is `<chosen dir>/NameVeil-settings.json` and the default folder only
 * keeps a one-line `location` pointer.
 *
 * Deletion safety: we only ever delete (1) files whose name is one we create and whose content carries our marker
 * (or the legacy default file at its fixed path), (2) our own temp files, (3) the NameVeil folder in the config home,
 * and only once it is empty. Nothing is deleted recursively and symlinks are never followed.
 */
internal class DesktopSettings(home: Path = defaultHome()) : SettingsFile {
    private val home = home.toAbsolutePath().normalize()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val defaultFile = home.resolve(DEFAULT_NAME)
    private val pointerFile = home.resolve(POINTER_NAME)
    private var file: Path? = readPointer() ?: defaultFile
    override val path get() = file?.toString()

    fun load() = runCatching { json.decodeFromString<RunSettings>(Files.readString(requireNotNull(file))).let { it.copy(manualWorkers = it.manualWorkers.coerceIn(1, MAX_WORKERS)) } }.getOrDefault(RunSettings())

    /** No-op after [delete] until the user picks a new location. */
    fun save(settings: RunSettings) { file?.let { write(it, settings) } }

    override fun moveTo(directory: String, settings: RunSettings): String {
        val target = Path.of(directory).toAbsolutePath().normalize().resolve(CUSTOM_NAME)
        if (target == file) return target.toString()
        check(!Files.exists(target, LinkOption.NOFOLLOW_LINKS) || isOurs(target)) { "目标目录已有同名文件且不是 NameVeil 设置：$target" }
        write(target, settings)
        try { atomicWrite(pointerFile, target.toString()) } catch (e: Exception) { Files.deleteIfExists(target); throw e }
        val old = file
        file = target
        old?.let { runCatching { removeOwned(it) } } // a file that fails the ownership check is simply left alone
        cleanup(home, keepFolder = true)
        return target.toString()
    }

    override fun deletionTargets(): List<String> = buildList {
        val f = file
        if (f != null && Files.exists(f, LinkOption.NOFOLLOW_LINKS)) {
            check(isOwned(f)) { "$f 不是 NameVeil 设置文件，不会删除" }
            add(f)
        }
        if (Files.isRegularFile(pointerFile, LinkOption.NOFOLLOW_LINKS)) add(pointerFile)
        setOfNotNull(home, f?.parent).forEach { addAll(tempFiles(it)) }
        if (Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS) && Files.list(home).use { s -> s.allMatch { it in this } }) add(home)
    }.map { if (it == home) "$it（NameVeil 文件夹，已为空）" else it.toString() }

    override fun delete() {
        file?.let(::removeOwned)
        file?.parent?.takeIf { it != home }?.let { cleanup(it, keepFolder = true) } // a folder chosen by the user is never removed
        if (Files.isRegularFile(pointerFile, LinkOption.NOFOLLOW_LINKS)) Files.delete(pointerFile)
        cleanup(home, keepFolder = false)
        file = null
    }

    private fun readPointer(): Path? = runCatching { pointerFile.takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }?.let { Path.of(Files.readString(it).trim()) } }.getOrNull()?.takeIf { it.isAbsolute && it.fileName?.toString() == CUSTOM_NAME }

    private fun write(target: Path, settings: RunSettings) =
        atomicWrite(target, JsonObject(json.encodeToJsonElement(settings).jsonObject + (MARKER_KEY to JsonPrimitive(MARKER))).toString())

    private fun atomicWrite(target: Path, text: String) {
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, TEMP_PREFIX, TEMP_SUFFIX)
        try {
            Files.writeString(tmp, text)
            try { Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(tmp) }
    }

    /** Ours = carries our marker; the default path also accepts files written by 1.2.0, which had no marker. */
    private fun isOurs(p: Path) = Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && runCatching {
        val obj = Json.parseToJsonElement(Files.readString(p)).jsonObject
        obj[MARKER_KEY]?.jsonPrimitive?.content == MARKER || (p == defaultFile && "threadMode" in obj)
    }.getOrDefault(false)

    private fun isOwned(p: Path) = (p == defaultFile || p.fileName?.toString() == CUSTOM_NAME) && isOurs(p)

    private fun removeOwned(p: Path) {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return
        check(isOwned(p)) { "拒绝删除：$p 不是 NameVeil 设置文件" }
        Files.delete(p)
    }

    private fun tempFiles(dir: Path): List<Path> = if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) emptyList()
        else Files.newDirectoryStream(dir, "$TEMP_PREFIX*$TEMP_SUFFIX").use { s -> s.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) } }

    /** Removes leftover temp files we created; deletes [dir] itself only if it is the empty NameVeil home. */
    private fun cleanup(dir: Path, keepFolder: Boolean) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
        tempFiles(dir).forEach(Files::deleteIfExists)
        if (!keepFolder && dir == home && Files.list(dir).use { it.findAny().isEmpty }) Files.delete(dir) // Files.delete never removes a non-empty folder
    }

    companion object {
        private const val DEFAULT_NAME = "settings.json"
        private const val CUSTOM_NAME = "NameVeil-settings.json"
        private const val POINTER_NAME = "location"
        private const val TEMP_PREFIX = "NameVeil-settings-"
        private const val TEMP_SUFFIX = ".tmp"
        private const val MARKER_KEY = "app"
        private const val MARKER = "NameVeil"
        private fun defaultHome(): Path {
            val env = if (System.getProperty("os.name").startsWith("Windows", true)) System.getenv("APPDATA") else System.getenv("XDG_CONFIG_HOME")
            // Relative values are ignored (XDG spec), so settings never land in the current working directory.
            val base = env?.takeIf(String::isNotBlank)?.let(Path::of)?.takeIf { it.isAbsolute } ?: Path.of(System.getProperty("user.home"), ".config")
            return base.resolve("NameVeil")
        }
    }
}
