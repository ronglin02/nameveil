package com.ronglin.nameveil

import androidx.compose.runtime.*
import com.ronglin.nameveil.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

enum class ThreadMode(val label: String) { Auto("自动"), On("手动"), Off("单线程") }
enum class ThemeMode(val label: String) { System("跟随系统"), Light("日间"), Dark("夜间") }

@kotlinx.serialization.Serializable
data class RunSettings(
    val threadMode: ThreadMode = ThreadMode.Auto,
    val manualWorkers: Int = DEFAULT_WORKERS,
    val includeSubdirectories: Boolean = true,
    val preserveExtension: Boolean = false,
    val directFileAccess: Boolean = true,
    val rememberLastDirectory: Boolean = true,
    val savedLocation: StorageLocation? = null,
    val rememberPassword: Boolean = true,
    val savedPassword: String? = null,
    val themeMode: ThemeMode = ThemeMode.System,
)

/** A settings file the user can relocate or remove (desktop only). */
interface SettingsFile {
    val path: String?
    fun moveTo(directory: String, settings: RunSettings): String
    /** Exactly what [delete] would remove right now, shown to the user before confirming. */
    fun deletionTargets(): List<String>
    fun delete()
}

class AppController(
    private val platform: PlatformGateway,
    initialSettings: RunSettings = RunSettings(),
    private val settingsFile: SettingsFile? = null,
    private val saveSettings: (RunSettings) -> Unit = {},
) {
    var settings by mutableStateOf(initialSettings); private set
    var workerInput by mutableStateOf(initialSettings.manualWorkers.toString()); private set
    val autoWorkers = automaticWorkers()
    val validWorkers get() = workerInput.toIntOrNull() in 1..MAX_WORKERS
    val supportsAllFilesAccessControl get() = platform.supportsAllFilesAccessControl
    var hasAllFilesAccess by mutableStateOf(platform.hasAllFilesAccess()); private set
    val isDirectFileAccessActive get() = !supportsAllFilesAccessControl || (settings.directFileAccess && hasAllFilesAccess)
    val hasSettingsFile get() = settingsFile != null
    var settingsFilePath by mutableStateOf(settingsFile?.path); private set
    var pendingSettingsDeletion: List<String>? by mutableStateOf(null); private set

    var location: StorageLocation? by mutableStateOf(null); private set
    var mode by mutableStateOf(OperationMode.Restore); private set
    var password by mutableStateOf(initialSettings.savedPassword.takeIf { initialSettings.rememberPassword }.orEmpty()); private set
    var showPassword by mutableStateOf(false); private set
    var plan: RenamePlan? by mutableStateOf(null); private set
    var report: OperationReport? by mutableStateOf(null); private set
    var progress: OperationProgress? by mutableStateOf(null); private set
    var errorMessage: String? by mutableStateOf(null); private set
    var infoMessage: String? by mutableStateOf(null); private set
    var isBusy by mutableStateOf(false); private set
    var showPermissionGuide by mutableStateOf(false); private set
    var browserState: BrowsableDirectory? by mutableStateOf(null); private set
    var browserShowHidden by mutableStateOf(false); private set
    var quickRoots by mutableStateOf(emptyList<QuickRoot>()); private set
    private var browseJob: Job? = null

    private fun restoreSavedLocation() {
        if (location == null && settings.rememberLastDirectory) location = settings.savedLocation?.let(platform::validateSavedLocation)
    }

    init {
        platform.setDirectFileAccessEnabled(isDirectFileAccessActive)
        restoreSavedLocation()
    }

    fun updateSettings(value: RunSettings) {
        if (isBusy) return
        if (settings.includeSubdirectories != value.includeSubdirectories || settings.preserveExtension != value.preserveExtension || settings.directFileAccess != value.directFileAccess) invalidatePreview()
        persistSettings(value)
    }

    private fun persistSettings(value: RunSettings) {
        settings = value
        platform.setDirectFileAccessEnabled(isDirectFileAccessActive)
        runCatching { saveSettings(value) }.onFailure { errorMessage = "设置已在本次运行生效，保存失败：${it.message.orEmpty()}" }
    }

    fun updateWorkerInput(text: String) {
        if (isBusy) return; workerInput = text
        text.toIntOrNull()?.takeIf { it in 1..MAX_WORKERS }?.let { updateSettings(settings.copy(manualWorkers = it)) }
    }

    private fun closeBrowser() { browseJob?.cancel(); browserState = null }
    private fun deactivateDirectAccess() { closeBrowser(); if (location?.rootId?.startsWith("content://") == false) location = null }
    fun refreshAllFilesAccess() {
        val prev = isDirectFileAccessActive; hasAllFilesAccess = platform.hasAllFilesAccess()
        val cur = isDirectFileAccessActive; platform.setDirectFileAccessEnabled(cur)
        if (!cur) deactivateDirectAccess() else restoreSavedLocation()
        if (prev != cur && !isBusy) invalidatePreview()
    }

    fun updateDirectFileAccess(enabled: Boolean) {
        if (isBusy) return
        hasAllFilesAccess = platform.hasAllFilesAccess()
        if (enabled) {
            updateSettings(settings.copy(directFileAccess = true))
            if (!hasAllFilesAccess) {
                platform.setDirectFileAccessEnabled(false)
                if (!platform.requestAllFilesAccess()) errorMessage = "无法打开系统权限设置，请在系统设置中手动授予所有文件访问权限。"
            } else restoreSavedLocation()
        } else {
            deactivateDirectAccess(); platform.setDirectFileAccessEnabled(false); updateSettings(settings.copy(directFileAccess = false))
        }
    }

    fun promptInitialPermissionGuide() { showPermissionGuide = true }
    fun dismissPermissionGuide() { showPermissionGuide = false }
    fun confirmPermissionGuide() { showPermissionGuide = false; updateDirectFileAccess(true) }

    private fun runPick(scope: CoroutineScope, block: suspend () -> Unit) = scope.launch {
        if (isBusy) return@launch
        isBusy = true; errorMessage = null
        try { block() } catch (e: Exception) { errorMessage = e.userMessage("无法选择目录") } finally { isBusy = false }
    }

    fun updateRememberLastDirectory(enabled: Boolean) = updateSettings(settings.copy(rememberLastDirectory = enabled, savedLocation = if (enabled) location else null))
    fun updateRememberPassword(enabled: Boolean) = updateSettings(settings.copy(rememberPassword = enabled, savedPassword = password.takeIf { enabled && it.isNotEmpty() }))

    private fun rememberPassword(value: String) {
        if (settings.rememberPassword && settings.savedPassword != value) persistSettings(settings.copy(savedPassword = value))
    }

    private fun applySelectedLocation(selected: StorageLocation) {
        location = selected
        invalidatePreview()
        if (settings.rememberLastDirectory) persistSettings(settings.copy(savedLocation = selected))
    }

    fun chooseDirectory(scope: CoroutineScope) = runPick(scope) {
        if (platform.useInAppDirectoryPicker) {
            quickRoots = withContext(Dispatchers.Default) { platform.quickRoots() }
            platform.browseDirectory(location?.rootId?.takeUnless { it.startsWith("content://") }, browserShowHidden)?.let { browserState = it; return@runPick }
        }
        platform.pickDirectory()?.let(::applySelectedLocation)
    }

    fun navigateBrowser(scope: CoroutineScope, path: String?) {
        browseJob?.cancel()
        browseJob = scope.launch {
            runCatching { platform.browseDirectory(path, browserShowHidden) }.onSuccess { if (it != null) browserState = it }.onFailure { if (it !is CancellationException) errorMessage = it.userMessage("无法读取目录") }
        }
    }

    fun toggleBrowserHidden(scope: CoroutineScope) { browserShowHidden = !browserShowHidden; navigateBrowser(scope, browserState?.location?.rootId) }
    fun dismissBrowser() = closeBrowser()
    fun selectBrowsedDirectory(selected: StorageLocation) {
        closeBrowser()
        platform.validateSavedLocation(selected)?.let(::applySelectedLocation) ?: run { errorMessage = "无法直接写入该目录，请点击“系统选择器”授权后再选。" }
    }
    fun useSystemPicker(scope: CoroutineScope) {
        closeBrowser()
        runPick(scope) { platform.pickDirectory()?.let(::applySelectedLocation) }
    }

    fun moveSettingsFile(scope: CoroutineScope) = runPick(scope) {
        val file = settingsFile ?: return@runPick
        val dir = platform.pickDirectory() ?: return@runPick
        settingsFilePath = withContext(Dispatchers.Default) { file.moveTo(dir.rootId, settings) }
        infoMessage = "设置文件已保存到：$settingsFilePath"
    }

    fun requestDeleteSettingsFile() {
        if (!isBusy) runCatching { pendingSettingsDeletion = settingsFile?.deletionTargets() }.onFailure { errorMessage = it.userMessage("无法检查设置文件") }
    }
    fun cancelDeleteSettingsFile() { pendingSettingsDeletion = null }

    fun deleteSettingsFile() {
        pendingSettingsDeletion = null
        val file = settingsFile ?: return
        if (isBusy) return
        runCatching { file.delete() }
            .onSuccess { settingsFilePath = null; infoMessage = "设置文件已删除。本次运行中的修改不再保存，选择保存位置即可重新启用。" }
            .onFailure { errorMessage = it.userMessage("无法删除设置文件") }
    }

    private fun engineForSettings(): RenameEngine? {
        val w = when (settings.threadMode) { ThreadMode.Auto -> autoWorkers; ThreadMode.Off -> 1; ThreadMode.On -> workerInput.toIntOrNull()?.takeIf { it in 1..MAX_WORKERS } }
        if (w == null) { errorMessage = "请在设置中输入 1 至 $MAX_WORKERS 的并发数。"; return null }
        return RenameEngine(platform, platform, w)
    }

    fun createPreview(scope: CoroutineScope) = scope.launch {
        if (isBusy) return@launch
        val selected = location ?: run { errorMessage = "请先选择要处理的目录"; return@launch }
        val engine = engineForSettings() ?: return@launch
        isBusy = true; errorMessage = null; infoMessage = null; report = null
        try {
            val created = withContext(Dispatchers.Default) { engine.createPlan(selected, mode, password, settings.includeSubdirectories, settings.preserveExtension) }
            plan = created
            val used = if (created.mode == OperationMode.Transform) setOf(password) else created.passwords
            when (used.size) {
                0 -> {}
                1 -> used.single().let { password = it; rememberPassword(it) }
                else -> { password = ""; infoMessage = "所选目录使用了多组密码，再次隐匿前请重新输入密码。" }
            }
        } catch (e: Exception) { plan = null; errorMessage = e.userMessage("无法生成预览") } finally { isBusy = false }
    }

    /** Starts the confirmed plan; busy state is set synchronously so nothing can change the plan before the job runs. */
    fun execute(scope: CoroutineScope): Job? {
        val cur = plan ?: return null
        if (isBusy) return null
        val engine = engineForSettings() ?: return null
        isBusy = true; errorMessage = null; infoMessage = null; report = null
        progress = OperationProgress(0, cur.directories.size, "", 0, cur.mappings.size)
        return scope.launch {
            try {
                report = coroutineScope {
                    val updates = Channel<OperationProgress>(Channel.CONFLATED)
                    launch { for (u in updates) progress = u }
                    try { withContext(Dispatchers.Default) { engine.execute(cur) { updates.trySend(it) } } } finally { updates.close() }
                }
                plan = null
            } catch (c: CancellationException) {
                plan = null; errorMessage = "执行已中断，请重新生成预览以检查目录状态。"; throw c
            } catch (e: Exception) { errorMessage = e.userMessage("执行失败") } finally { progress = null; isBusy = false }
        }
    }

    /** Desktop window close: refuse while renaming so no directory is left half-done. */
    fun canClose(): Boolean {
        if (progress != null) errorMessage = "正在执行改名，请等待完成后再关闭窗口。"
        return progress == null
    }

    fun updateMode(value: OperationMode) { if (!isBusy && mode != value) { mode = value; invalidatePreview() } }
    fun updatePassword(value: String) { if (!isBusy) { password = value; invalidatePreview() } }
    /** Appearance is safe to change at any time, even while renaming. */
    fun updateThemeMode(value: ThemeMode) = persistSettings(settings.copy(themeMode = value))
    fun updateIncludeSubdirectories(value: Boolean) = updateSettings(settings.copy(includeSubdirectories = value))
    fun updatePreserveExtension(value: Boolean) = updateSettings(settings.copy(preserveExtension = value))
    fun togglePasswordVisibility() { showPassword = !showPassword }
    fun dismissError() { errorMessage = null }
    fun dismissInfo() { infoMessage = null }
    private fun invalidatePreview() { plan = null; report = null; errorMessage = null; infoMessage = null }
    private fun Throwable.userMessage(fallback: String) = message?.takeIf(String::isNotBlank) ?: fallback
}
