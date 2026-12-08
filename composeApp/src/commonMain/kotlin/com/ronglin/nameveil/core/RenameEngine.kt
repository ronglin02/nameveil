package com.ronglin.nameveil.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

enum class OperationMode { Transform, Restore }
data class RenameMapping(val itemId: String, val directoryPath: String, val fromName: String, val toName: String)
data class DirectoryPlan(
    val directoryId: String, val relativePath: String, val mappings: List<RenameMapping>,
    val configId: String? = null, val password: String? = null, internal val buildPendingConfig: (() -> ByteArray)? = null,
)
data class RenamePlan(val mode: OperationMode, val location: StorageLocation, val directories: List<DirectoryPlan>, val skipped: List<String> = emptyList()) {
    val mappings: List<RenameMapping> = directories.flatMap { it.mappings }
    /** Restore only: the distinct passwords stored in the configs (empty when only corrupt pending configs are cleaned). */
    val passwords: Set<String> get() = directories.mapNotNullTo(mutableSetOf()) { it.password }
}
data class OperationProgress(val completedDirectories: Int, val totalDirectories: Int, val currentDirectory: String, val completedFiles: Int, val totalFiles: Int)
data class OperationReport(val renamedFiles: Int, val completedDirectories: Int, val failures: List<String>, val warnings: List<String>, val elapsedMs: Long = 0) {
    val isSuccess: Boolean get() = failures.isEmpty()
}
class PlanException(message: String) : IllegalStateException(message)

/**
 * Directories are independent transactions, so they run in parallel (up to [workers]); files inside one directory are
 * renamed sequentially because file systems serialize renames within a directory anyway.
 */
class RenameEngine(private val storage: StorageGateway, private val crypto: CryptoSupport, private val workers: Int = automaticWorkers()) {
    init { require(workers in 1..MAX_WORKERS) }

    /** Restore ignores [password]: every config carries its own recovery password. */
    suspend fun createPlan(location: StorageLocation, mode: OperationMode, password: String, includeSubdirectories: Boolean, preserveExtension: Boolean): RenamePlan = coroutineScope {
        val transform = mode == OperationMode.Transform
        if (transform && password.isEmpty()) throw PlanException("请输入配置密码")
        val batchSalt = crypto.secureRandomBytes(16)
        val problems = mutableListOf<Pair<String, String>>()
        val plans = mutableListOf<DirectoryPlan>()
        val pending = ArrayDeque<Deferred<Pair<String, Result<DirectoryPlan?>>>>()

        suspend fun collectNext() {
            val (path, result) = pending.removeFirst().await()
            result.fold(onSuccess = { if (it != null) plans += it }, onFailure = { problems += path to (it.message ?: "无法读取目录") })
        }
        walkDirectories(location, includeSubdirectories, onError = { path, message -> problems += path to message }) { dir, children ->
            pending.addLast(async(Dispatchers.Default) {
                dir.relativePath to try { Result.success(if (transform) planTransform(dir, children, password, preserveExtension, batchSalt) else planRestore(dir, children)) }
                catch (c: CancellationException) { throw c }
                catch (e: Exception) { Result.failure(e) }
            })
            if (pending.size >= workers) collectNext()
        }
        while (pending.isNotEmpty()) collectNext()
        val skipped = problems.groupBy({ it.second }, { it.first }).map { (reason, paths) ->
            paths.joinToString("、", limit = 3) + (if (paths.size > 3) "（共 ${paths.size} 个目录）" else "") + "：$reason"
        }
        if (plans.isEmpty()) throw PlanException(skipped.joinToString("\n").ifEmpty { if (transform) "所选范围内没有可改名的文件" else "所选范围内未发现 $CONFIG_FILE_NAME 配置" })
        RenamePlan(mode, location, plans, skipped)
    }

    suspend fun execute(plan: RenamePlan, onProgress: (OperationProgress) -> Unit = {}): OperationReport = coroutineScope {
        val start = TimeSource.Monotonic.markNow()
        val dirs = plan.directories
        val failures = arrayOfNulls<String>(dirs.size)
        val warnings = mutableListOf<String>()
        val lock = Mutex(); var doneFiles = 0; var doneDirs = 0
        // completedFiles counts processed files (renamed or rolled back), so progress never goes backwards.
        suspend fun report(dir: DirectoryPlan, files: Int, finished: Boolean = false, warning: String? = null) = lock.withLock {
            doneFiles += files; if (finished) doneDirs++; warning?.let(warnings::add)
            onProgress(OperationProgress(doneDirs, dirs.size, dir.relativePath, doneFiles, plan.mappings.size))
        }
        val queue = Channel<Int>(Channel.UNLIMITED).apply { dirs.indices.forEach { trySend(it) }; close() }
        List(minOf(workers, dirs.size)) {
            launch {
                for (i in queue) {
                    val dir = dirs[i]; var moved = 0; var warning: String? = null
                    report(dir, 0)
                    val onFile: suspend () -> Unit = { moved++; report(dir, 1) }
                    try {
                        if (plan.mode == OperationMode.Transform) executeTransform(dir, onFile) else warning = executeRestore(dir, onFile)
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) { failures[i] = "${dir.relativePath}：${e.message ?: "操作失败"}" }
                    report(dir, dir.mappings.size - moved, finished = true, warning = warning)
                }
            }
        }.joinAll()
        val succeeded = dirs.filterIndexed { i, _ -> failures[i] == null }
        OperationReport(succeeded.sumOf { it.mappings.size }, succeeded.size, failures.filterNotNull(), warnings, start.elapsedNow().inWholeMilliseconds)
    }

    /** An unreadable directory (e.g. Android/data, System Volume Information) is reported via [onError] and skipped. */
    private suspend fun walkDirectories(location: StorageLocation, recursive: Boolean, onError: (String, String) -> Unit, visit: suspend (DirectoryRef, List<StorageItem>) -> Unit) {
        val remaining = ArrayDeque<DirectoryRef>().apply { addLast(DirectoryRef(location.rootId, location.displayName.ifBlank { "." })) }
        while (remaining.isNotEmpty()) {
            val dir = remaining.removeLast()
            val children = try { storage.listChildren(dir.id) } catch (c: CancellationException) { throw c } catch (e: Exception) { onError(dir.relativePath, "无法读取目录（${e.message ?: e::class.simpleName}）"); continue }
            if (recursive) children.filter { it.isDirectory }.sortedBy { it.name.lowercase() }.asReversed().forEach { remaining.addLast(DirectoryRef(it.id, "${dir.relativePath}/${it.name}")) }
            visit(dir, children)
        }
    }

    private fun planTransform(dir: DirectoryRef, children: List<StorageItem>, password: String, preserveExt: Boolean, batchSalt: ByteArray): DirectoryPlan? {
        require(children.none { it.name.lowercase() in configNamesCI }) { "已存在 NameVeil 配置或未完成操作配置，请先恢复" }
        val files = children.filter { !it.isDirectory }.sortedBy { it.name.lowercase() }
        if (files.isEmpty()) return null
        val unavailableCI = children.mapTo(mutableSetOf()) { it.name.lowercase() }.apply { addAll(configNamesCI) }
        var pool = crypto.secureRandomBytes(files.size * RANDOM_LEN); var off = 0
        fun nextName() = buildString(RANDOM_LEN) {
            if (off + RANDOM_LEN > pool.size) { pool = crypto.secureRandomBytes(256); off = 0 }
            repeat(RANDOM_LEN) { append(ALPHABET[pool[off++].toUByte().toInt() % ALPHABET.length]) }
        }
        val mappings = files.map { f ->
            // Only short extensions are kept so the target always fits the 255-byte file-name limit.
            val dot = f.name.lastIndexOf('.')
            val ext = if (preserveExt && dot > 0 && f.name.length - dot in 2..MAX_EXTENSION) f.name.substring(dot) else ""
            var target: String
            do { target = nextName() + ext } while (!unavailableCI.add(target.lowercase()))
            RenameMapping(f.id, dir.relativePath, f.name, target)
        }
        return DirectoryPlan(dir.id, dir.relativePath, mappings) {
            NameVeilConfigCodec.encrypt(NameVeilConfigPayload(crypto.currentTimeMillis(), mappings.map { StoredNameMapping(it.toName, it.fromName) }), password, crypto, batchSalt)
        }
    }

    private suspend fun planRestore(dir: DirectoryRef, children: List<StorageItem>): DirectoryPlan? {
        val configs = children.filter { !it.isDirectory && it.name.lowercase() in configNamesCI }
        if (configs.isEmpty()) return null
        require(configs.size == 1) { "发现多个 NameVeil 配置，无法判断应使用哪一份" }
        val cfg = configs.single()
        val files = children.filter { !it.isDirectory && it.id != cfg.id }
        val bytes = storage.readBytes(cfg.id)
        val (password, entries) = try {
            NameVeilConfigCodec.recoverPassword(bytes).let { it to NameVeilConfigCodec.decrypt(bytes, it, crypto).entries }
        } catch (e: UnsupportedConfigException) {
            throw e // a config from a newer version is never treated as corrupt
        } catch (e: Exception) {
            // The pending config is synced to disk before the first rename, so an unreadable one means nothing was renamed.
            require(cfg.name.lowercase() == PENDING_CONFIG_FILE_NAME.lowercase() && files.none { looksGenerated(it.name) }) { e.message ?: "配置已损坏" }
            return DirectoryPlan(dir.id, dir.relativePath, emptyList(), configId = cfg.id)
        }
        require(entries.isNotEmpty()) { "配置中没有文件记录" }
        require(entries.distinctBy { it.currentName.lowercase() }.size == entries.size) { "配置包含重复的当前文件名" }
        require(entries.distinctBy { it.originalName }.size == entries.size) { "配置包含重复的原始文件名" }
        val originals = entries.mapTo(HashSet()) { it.originalName }
        val originalsCI = originals.mapTo(HashSet()) { it.lowercase() }
        require(entries.none { it.currentName.lowercase() in originalsCI }) { "配置中的当前文件名与原始文件名重叠，不是 NameVeil 生成的配置" }
        require(!storage.caseInsensitiveNames || originalsCI.size == entries.size) { "配置中有仅大小写不同的原始文件名（如 a.txt 与 A.txt），当前系统无法同时保存，请在 Linux 等区分大小写的系统上恢复" }

        val dirsCI = children.filter { it.isDirectory }.mapTo(mutableSetOf()) { it.name.lowercase() }
        val byExact = files.associateBy { it.name }; val byLower = files.groupBy { it.name.lowercase() }
        // On case-sensitive file systems a restored "a.txt" does not occupy the target "A.txt" of another entry.
        fun occupant(name: String) = byExact[name] ?: byLower[name.lowercase()]?.firstOrNull { it.name !in originals }
        val mappings = entries.mapNotNull { e ->
            val origCI = e.originalName.lowercase()
            require(origCI !in dirsCI && origCI !in configNamesCI) { "原始文件名已被占用：${e.originalName}" }
            val src = byExact[e.currentName] ?: byLower[e.currentName.lowercase()]?.singleOrNull()
            val occupied = occupant(e.originalName) != null
            if (src == null) { require(occupied) { "找不到配置记录的文件：${e.currentName}（原名：${e.originalName}）" }; null }
            else { require(!occupied) { "原始文件名已被占用：${e.originalName}" }; RenameMapping(src.id, dir.relativePath, src.name, e.originalName) }
        }
        return DirectoryPlan(dir.id, dir.relativePath, mappings, cfg.id, password)
    }

    private suspend fun executeTransform(plan: DirectoryPlan, onFile: suspend () -> Unit) {
        val bytes = requireNotNull(plan.buildPendingConfig).invoke()
        currentCoroutineContext().ensureActive()
        val pendingId = withContext(NonCancellable) { storage.createFile(plan.directoryId, PENDING_CONFIG_FILE_NAME, "application/octet-stream", bytes) }
        applyMappings(plan, onFile, commit = { storage.rename(pendingId, CONFIG_FILE_NAME) }, afterRollback = { storage.delete(pendingId) })
    }

    /** Returns a warning when the names were restored but the config could not be removed. */
    private suspend fun executeRestore(plan: DirectoryPlan, onFile: suspend () -> Unit): String? {
        applyMappings(plan, onFile)
        // Names that do not match on disk (e.g. a provider appended " (1)") are a failure: the config stays for another try.
        runCatching { withContext(NonCancellable) { verifyNames(plan.directoryId, plan.mappings.map { it.toName }) } }
            .onFailure { throw IllegalStateException("改名后核对失败，已保留 NameVeil 配置：${it.message}", it) }
        return runCatching { withContext(NonCancellable) { storage.delete(requireNotNull(plan.configId)) } }
            .exceptionOrNull()?.let { "${plan.relativePath}：文件名已恢复，但 NameVeil 配置删除失败（${it.message}）" }
    }

    /** Renames every mapping, then runs [commit]; on any failure rolls back and runs [afterRollback] only if the rollback is verified. */
    private suspend fun applyMappings(plan: DirectoryPlan, onFile: suspend () -> Unit, commit: suspend () -> Unit = {}, afterRollback: suspend () -> Unit = {}) {
        val states = plan.mappings.map(::RenameState)
        try {
            for (s in states) {
                currentCoroutineContext().ensureActive()
                // NonCancellable: a rename that reached the file system must be recorded, otherwise rollback would miss it.
                s.currentId = withContext(NonCancellable) { storage.rename(s.currentId, s.mapping.toName) }
                s.moved = true
                onFile()
            }
            withContext(NonCancellable) { commit() }
        } catch (error: Exception) {
            val errors = withContext(NonCancellable) {
                val errors = mutableListOf<String>()
                states.asReversed().filter { it.moved }.forEach { s -> runCatching { storage.rename(s.currentId, s.mapping.fromName) }.onFailure { errors += "${s.mapping.fromName}：${it.message}" } }
                if (errors.isEmpty()) runCatching { verifyNames(plan.directoryId, plan.mappings.map { it.fromName }); afterRollback() }.onFailure { errors += it.message.orEmpty() }
                errors
            }
            if (error is CancellationException) throw error
            throw IllegalStateException("操作未完成，已回滚：${error.message}" + if (errors.isEmpty()) "" else "；回滚异常：${errors.joinToString("；")}", error)
        }
    }

    /** Re-lists the directory so config files are only deleted when the names on disk match what we expect. */
    private suspend fun verifyNames(directoryId: String, expected: List<String>) {
        val names = storage.listChildren(directoryId).mapTo(HashSet()) { it.name }
        val missing = expected.filter { it !in names }
        check(missing.isEmpty()) { "校验失败，未找到：${missing.joinToString("、", limit = 5)}" }
    }

    private fun looksGenerated(name: String) =
        name.length >= RANDOM_LEN && (name.length == RANDOM_LEN || name[RANDOM_LEN] == '.') && name.take(RANDOM_LEN).all { it in ALPHABET }

    private data class DirectoryRef(val id: String, val relativePath: String)
    private class RenameState(val mapping: RenameMapping) { var currentId = mapping.itemId; var moved = false }
    private companion object {
        const val RANDOM_LEN = 20
        const val MAX_EXTENSION = 16
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val configNamesCI = setOf(CONFIG_FILE_NAME.lowercase(), PENDING_CONFIG_FILE_NAME.lowercase())
    }
}
