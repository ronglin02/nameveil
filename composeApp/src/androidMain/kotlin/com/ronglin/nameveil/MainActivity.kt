package com.ronglin.nameveil

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import com.ronglin.nameveil.core.OperationMode

class MainActivity : ComponentActivity() {
    private val app get() = application as NameVeilApplication
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        app.storage.completePicker(uri)
    }
    private val allFilesPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        app.controller.refreshAllFilesAccess()
    }
    private val legacyStoragePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        app.controller.refreshAllFilesAccess()
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            !app.storage.hasAllFilesAccess() &&
            !shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE)
        ) {
            openAppDetailsSettings()
        }
    }
    private val openPicker: () -> Unit = { picker.launch(null) }
    private val requestPermission: () -> Boolean = { requestAllFilesPermission() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && !app.controller.isBusy) {
            app.controller.updateMode(OperationMode.Restore)
        }
        app.storage.bindPicker(openPicker)
        app.storage.bindPermissionRequester(requestPermission)
        app.controller.refreshAllFilesAccess()
        if (
            !app.controller.isBusy &&
            app.consumeInitialAllFilesPrompt() &&
            app.controller.settings.directFileAccess &&
            !app.storage.hasAllFilesAccess()
        ) {
            app.storage.requestAllFilesAccess()
        }
        setContent { NameVeilApp(app.controller, app.executionScope) }
    }

    override fun onResume() {
        super.onResume()
        app.controller.refreshAllFilesAccess()
    }

    override fun onDestroy() {
        app.storage.unbindPicker(openPicker)
        app.storage.unbindPermissionRequester(requestPermission)
        super.onDestroy()
    }

    private fun requestAllFilesPermission(): Boolean {
        if (app.storage.hasAllFilesAccess()) return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appIntent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            runCatching {
                allFilesPermissionLauncher.launch(appIntent)
                true
            }.getOrElse {
                runCatching {
                    allFilesPermissionLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    true
                }.getOrDefault(false)
            }
        } else {
            runCatching {
                legacyStoragePermissionsLauncher.launch(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ),
                )
                true
            }.getOrDefault(false)
        }
    }

    private fun openAppDetailsSettings(): Boolean {
        val detailsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        return runCatching {
            allFilesPermissionLauncher.launch(detailsIntent)
            true
        }.getOrDefault(false)
    }
}
