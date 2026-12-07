package com.ronglin.nameveil

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import javax.swing.UIManager
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking

fun main(args: Array<String>) {
    if (args.isNotEmpty() && args.singleOrNull() != "--gui") exitProcess(runBlocking { NameVeilCli.run(args, DesktopStorageGateway()) })
    runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    val gateway = DesktopStorageGateway()
    val settings = DesktopSettings()
    val controller = AppController(gateway, settings.load(), settings, settings::save)
    application {
        Window({ if (controller.canClose()) exitApplication() }, title = "NameVeil", icon = painterResource("nameveil-icon-generated.png"), state = rememberWindowState(width = 1180.dp, height = 780.dp)) {
            LaunchedEffect(window) { gateway.dialogParent = window }
            NameVeilApp(controller)
        }
    }
}
