package com.ronglin.nameveil

import android.app.Application
import com.ronglin.nameveil.core.DEFAULT_WORKERS
import com.ronglin.nameveil.core.MAX_WORKERS
import com.ronglin.nameveil.core.StorageLocation
import kotlinx.coroutines.*

class NameVeilApplication : Application() {
    val storage by lazy { AndroidStorageGateway(this) }
    private val prefs by lazy { getSharedPreferences("run_options", MODE_PRIVATE) }
    val controller by lazy {
        val rememberLast = prefs.getBoolean("rememberLastDir", true)
        val savedLoc = if (rememberLast) prefs.getString("lastRootId", null)?.takeIf(String::isNotBlank)?.let {
            StorageLocation(it, prefs.getString("lastDisplayName", null).orEmpty(), prefs.getString("lastDisplayPath", null).orEmpty())
        } else null
        val saved = RunSettings(
            threadMode = ThreadMode.entries.find { it.name == prefs.getString("threads", null) } ?: ThreadMode.Auto,
            manualWorkers = prefs.getInt("workers", DEFAULT_WORKERS).coerceIn(1, MAX_WORKERS),
            includeSubdirectories = prefs.getBoolean("recursive", true),
            preserveExtension = prefs.getBoolean("keepExtension", false),
            directFileAccess = prefs.getBoolean("directFileAccess", true),
            rememberLastDirectory = rememberLast,
            savedLocation = savedLoc,
            rememberPassword = prefs.getBoolean("rememberPassword", true),
            savedPassword = prefs.getString("password", null),
            themeMode = ThemeMode.entries.find { it.name == prefs.getString("theme", null) } ?: ThemeMode.System,
        )
        AppController(storage, saved) { s ->
            prefs.edit().putString("threads", s.threadMode.name).putInt("workers", s.manualWorkers)
                .putBoolean("recursive", s.includeSubdirectories).putBoolean("keepExtension", s.preserveExtension)
                .putBoolean("directFileAccess", s.directFileAccess).putBoolean("rememberLastDir", s.rememberLastDirectory).apply {
                    val loc = s.savedLocation.takeIf { s.rememberLastDirectory }
                    if (loc != null) putString("lastRootId", loc.rootId).putString("lastDisplayName", loc.displayName).putString("lastDisplayPath", loc.displayPath)
                    else remove("lastRootId").remove("lastDisplayName").remove("lastDisplayPath")
                    putBoolean("rememberPassword", s.rememberPassword).putString("theme", s.themeMode.name)
                    s.savedPassword.takeIf { s.rememberPassword }?.let { putString("password", it) } ?: remove("password")
                }.apply()
        }
    }
    val executionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun consumeInitialAllFilesPrompt(): Boolean {
        if (prefs.getBoolean("allFilesPrompted", false)) return false
        prefs.edit().putBoolean("allFilesPrompted", true).apply()
        return true
    }
}
