package com.ronglin.nameveil

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import com.ronglin.nameveil.core.*
import kotlinx.coroutines.*

private val LightColors = lightColorScheme(primary = Color(0xFF315BE8), onPrimary = Color.White, primaryContainer = Color(0xFFDDE5FF), onPrimaryContainer = Color(0xFF10245F), secondary = Color(0xFF5B5D72), background = Color(0xFFF5F7FB), surface = Color(0xFFFCFCFF), surfaceVariant = Color(0xFFE8EAF2), outline = Color(0xFFB7BBC9), error = Color(0xFFBA1A1A))
private val DarkColors = darkColorScheme(primary = Color(0xFFB8C4FF), onPrimary = Color(0xFF002C72), primaryContainer = Color(0xFF17449D), onPrimaryContainer = Color(0xFFDCE2FF), background = Color(0xFF111318), surface = Color(0xFF191B21), surfaceVariant = Color(0xFF292B34), outline = Color(0xFF8E909D))

@Composable
fun NameVeilApp(controller: AppController, executionScope: CoroutineScope? = null) {
    val colors = if (controller.settings.themeMode.isDark()) DarkColors else LightColors
    // Android passes the application scope, so a pending system picker survives the activity being recreated.
    val uiScope = rememberCoroutineScope()
    val scope = executionScope ?: uiScope
    // Bound to the plan instance, so a stale request can never pop up for a later preview.
    var confirmPlan by remember { mutableStateOf<RenamePlan?>(null) }
    val onExecute = { confirmPlan = controller.plan }

    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(colors.background, colors.primaryContainer.copy(alpha = 0.28f), colors.background)))) {
                BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp, vertical = 16.dp)) {
                    val wide = maxWidth >= 900.dp
                    Column(Modifier.fillMaxSize()) {
                        AppHeader()
                        Spacer(Modifier.height(if (wide) 12.dp else 16.dp))
                        if (wide) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                            Column(Modifier.width(390.dp).fillMaxHeight()) {
                                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) { ControlPanel(controller, scope, true); Spacer(Modifier.height(10.dp)) }
                                ControlActions(controller, scope, onExecute, true)
                            }
                            PreviewPanel(controller, Modifier.weight(1f).fillMaxHeight(), true)
                        } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            ControlPanel(controller, scope, false)
                            ControlActions(controller, scope, onExecute, false)
                            PreviewPanel(controller, Modifier.fillMaxWidth(), false)
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
        }
        confirmPlan?.takeIf { it === controller.plan }?.let { plan ->
            val transform = plan.mode == OperationMode.Transform
            AlertDialog(
                onDismissRequest = { confirmPlan = null },
                icon = { Icon(Icons.Rounded.DriveFileRenameOutline, null) },
                title = { Text(if (transform) "确认隐匿文件名？" else "确认恢复文件名？") },
                text = {
                    Text(buildString {
                        append("将处理 ${plan.mappings.size} 个文件、${plan.directories.size} 个目录。")
                        append(if (transform) "每个目录都会保存独立的 NAMEVEIL 配置，复制或备份时务必一起保留，丢失后无法恢复原名。" else "成功后将删除对应的 NAMEVEIL 配置。")
                        if (plan.skipped.isNotEmpty()) append("\n另有 ${plan.skipped.size} 类问题目录将被跳过。")
                    })
                },
                confirmButton = { Button({ confirmPlan = null; controller.execute(scope) }) { Text("确认执行") } },
                dismissButton = { TextButton({ confirmPlan = null }) { Text("取消") } },
            )
        }
        controller.pendingSettingsDeletion?.let { targets ->
            AlertDialog(
                onDismissRequest = controller::cancelDeleteSettingsFile,
                icon = { Icon(Icons.Outlined.DeleteForever, null, tint = MaterialTheme.colorScheme.error) },
                title = { Text("删除设置文件？") },
                text = {
                    Text(if (targets.isEmpty()) "当前没有已保存的设置文件，无需删除任何内容。确认后本次运行中的修改不再保存。"
                    else "将永久删除以下内容（不进入回收站），其他文件和文件夹不受影响；本次运行中的修改也不再保存：\n\n" + targets.joinToString("\n") { "• $it" })
                },
                confirmButton = { Button(controller::deleteSettingsFile, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("确认删除") } },
                dismissButton = { TextButton(controller::cancelDeleteSettingsFile) { Text("取消") } },
            )
        }
        if (controller.showPermissionGuide) PermissionGuideDialog(controller::confirmPermissionGuide, controller::dismissPermissionGuide)
        controller.browserState?.let {
            DirectoryPickerDialog(it, controller.quickRoots, controller.browserShowHidden, { p -> controller.navigateBrowser(scope, p) }, { controller.toggleBrowserHidden(scope) }, controller::selectBrowsedDirectory, { controller.useSystemPicker(scope) }, controller::dismissBrowser)
        }
    }
}

@Composable
fun ThemeMode.isDark() = when (this) { ThemeMode.System -> isSystemInDarkTheme(); ThemeMode.Light -> false; ThemeMode.Dark -> true }

@Composable
private fun AppHeader() = Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(46.dp).clip(RoundedCornerShape(14.dp)).background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.primary, Color(0xFF7C4DFF)))), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.DriveFileRenameOutline, null, tint = Color.White, modifier = Modifier.size(25.dp)) }
    Spacer(Modifier.width(12.dp))
    Column { Text("NameVeil", fontSize = 22.sp, fontWeight = FontWeight.Bold); Text("名隐 · 离线隐匿 · 随目录恢复", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    Spacer(Modifier.weight(1f))
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.78f)) { Text("v$APP_VERSION", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun ControlPanel(controller: AppController, scope: CoroutineScope, compact: Boolean) = Column(verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp)) {
    val transform = controller.mode == OperationMode.Transform
    PanelCard(compact) {
        SectionTitle("处理方式", if (transform) "生成随机文件名，每个目录保存一份 NAMEVEIL 配置" else "按 NAMEVEIL 配置恢复，自动使用其中保存的密码")
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(4.dp)) {
            listOf("隐匿文件名" to OperationMode.Transform, "恢复文件名" to OperationMode.Restore).forEach { (label, m) ->
                val active = controller.mode == m
                Surface(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).selectable(active, enabled = !controller.isBusy, role = Role.Tab) { controller.updateMode(m) }, color = if (active) MaterialTheme.colorScheme.surface else Color.Transparent, shadowElevation = if (active) 2.dp else 0.dp, shape = RoundedCornerShape(10.dp)) {
                    Text(label, Modifier.padding(vertical = if (compact) 8.dp else 10.dp), color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                }
            }
        }
    }
    PanelCard(compact) {
        SectionTitle("工作目录", "应用只会访问你明确选择的目录")
        Spacer(Modifier.height(10.dp))
        val loc = controller.location
        if (loc == null) {
            OutlinedButton({ controller.chooseDirectory(scope) }, enabled = !controller.isBusy, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.FolderOpen, null); Spacer(Modifier.width(8.dp)); Text("选择目录") }
        } else SoftGroup {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                IconBadge(Icons.Rounded.Folder, 36.dp, 10.dp, 20.dp); Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) { Text(loc.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold); Text(loc.displayPath, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Spacer(Modifier.width(8.dp)); FilledTonalButton({ controller.chooseDirectory(scope) }, enabled = !controller.isBusy) { Text("更换") }
            }
        }
    }
    SettingsCard(controller, scope, compact)
    if (transform) PanelCard(compact) {
        OutlinedTextField(
            value = controller.password, onValueChange = controller::updatePassword, enabled = !controller.isBusy, modifier = Modifier.fillMaxWidth(),
            singleLine = true, label = { Text("配置密码") }, leadingIcon = { Icon(Icons.Outlined.Lock, null) },
            visualTransformation = if (controller.showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = { IconButton(controller::togglePasswordVisibility) { Icon(if (controller.showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, if (controller.showPassword) "隐藏密码" else "显示密码") } },
        )
        Text("映射使用 AES-256-GCM 包装；密码同时保存在目录配置中，恢复时自动读取。", Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SettingsCard(controller: AppController, scope: CoroutineScope, compact: Boolean) = PanelCard(compact) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val idle = !controller.isBusy
    val settings = controller.settings
    val summary = buildString {
        append(if (settings.includeSubdirectories) "包含子目录" else "仅当前目录")
        if (controller.mode == OperationMode.Transform) append(if (settings.preserveExtension) " · 保留扩展名" else " · 移除扩展名")
        if (controller.supportsAllFilesAccessControl) append(if (controller.isDirectFileAccessActive) " · 所有文件访问" else " · SAF 兼容模式")
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { expanded = !expanded }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { SectionTitle("设置", summary) }
        Icon(if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight, if (expanded) "收起设置" else "展开设置")
    }
    if (!expanded) return@PanelCard
    Spacer(Modifier.height(12.dp))
    SoftGroup {
        Column(Modifier.fillMaxWidth()) {
            if (controller.supportsAllFilesAccessControl) {
                val desc = when {
                    controller.isDirectFileAccessActive -> "已开启：直接通过文件系统改名，速度更快"
                    !controller.hasAllFilesAccess -> "未授予权限，当前使用 SAF 兼容模式；打开开关可请求权限"
                    else -> "已关闭：当前使用系统目录授权（SAF）兼容模式"
                }
                OptionRow("所有文件访问模式", desc, controller.isDirectFileAccessActive, controller::updateDirectFileAccess, compact, idle)
                SoftDivider()
            }
            OptionRow("记住上次目录", "下次打开应用时自动恢复上一次选择的工作目录", settings.rememberLastDirectory, controller::updateRememberLastDirectory, compact, idle)
            SoftDivider()
            OptionRow("记住密码", "在本机设置中明文保存最近使用的密码，再次隐匿时自动填入", settings.rememberPassword, controller::updateRememberPassword, compact, idle)
            SoftDivider()
            OptionRow("包含子目录", "递归处理所选目录下的所有层级", settings.includeSubdirectories, controller::updateIncludeSubdirectories, compact, idle)
            if (controller.mode == OperationMode.Transform) { SoftDivider(); OptionRow("保留扩展名（不推荐）", "关闭后才能规避仅根据 .jpg、.pdf 等后缀工作的扫描器", settings.preserveExtension, controller::updatePreserveExtension, compact, idle) }
        }
    }
    SettingGroup("外观") { ChoiceRow(ThemeMode.entries, settings.themeMode, ThemeMode::label, true, controller::updateThemeMode) }
    SettingGroup("多线程") {
        ChoiceRow(ThreadMode.entries, settings.threadMode, ThreadMode::label, idle) { controller.updateSettings(settings.copy(threadMode = it)) }
        when (settings.threadMode) {
            ThreadMode.On -> OutlinedTextField(controller.workerInput, controller::updateWorkerInput, label = { Text("同时处理的目录数（1–$MAX_WORKERS）") }, isError = !controller.validWorkers, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth())
            ThreadMode.Auto -> Hint("多个目录并行处理，此设备最多同时处理 ${controller.autoWorkers} 个目录")
            ThreadMode.Off -> Hint("逐个目录处理")
        }
    }
    if (controller.hasSettingsFile) SettingGroup("设置文件") {
        val path = controller.settingsFilePath
        Hint(path ?: "已删除：本次运行中的修改不会保存")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ controller.moveSettingsFile(scope) }, enabled = idle) { Text(if (path == null) "选择保存位置" else "更改位置") }
            TextButton(controller::requestDeleteSettingsFile, enabled = idle && path != null, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("删除设置文件") }
        }
    }
}

@Composable
private fun SettingGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(10.dp))
    SoftGroup {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
            content()
        }
    }
}

@Composable
private fun <T> ChoiceRow(options: List<T>, selected: T, label: (T) -> String, enabled: Boolean, onSelect: (T) -> Unit) = SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
    options.forEachIndexed { i, o -> SegmentedButton(selected = o == selected, enabled = enabled, onClick = { onSelect(o) }, shape = SegmentedButtonDefaults.itemShape(i, options.size)) { Text(label(o)) } }
}

@Composable
private fun PermissionGuideDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    icon = { Icon(Icons.Rounded.Bolt, null) },
    title = { Text("开启高速文件访问") },
    text = { Text("推荐授予所有文件访问权限：\n• 更快的批量改名：直接通过文件系统改名，避免 SAF 逐个文件的跨进程调用。\n• 纯本地：只读写你主动选择的目录，不请求相册权限。") },
    confirmButton = { Button(onConfirm) { Text("前往开启权限") } },
    dismissButton = { TextButton(onDismiss) { Text("暂不开启") } },
)

@Composable
private fun DirectoryPickerDialog(browser: BrowsableDirectory, quickRoots: List<QuickRoot>, showHidden: Boolean, onNavigate: (String?) -> Unit, onToggleHidden: () -> Unit, onSelect: (StorageLocation) -> Unit, onUseSystemPicker: () -> Unit, onDismiss: () -> Unit) =
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 580.dp).fillMaxWidth(0.94f).heightIn(max = 560.dp), shape = RoundedCornerShape(24.dp), tonalElevation = 6.dp) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(Icons.Rounded.Folder, 40.dp, 12.dp); Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) { Text("选择工作目录", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold); Text(browser.location.displayPath, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    FilterChip(selected = showHidden, onClick = onToggleHidden, label = { Text("显示隐藏") })
                }
                if (quickRoots.isNotEmpty()) { Spacer(Modifier.height(10.dp)); LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(quickRoots, key = { it.path }) { r -> FilterChip(selected = browser.location.rootId == r.path, onClick = { onNavigate(r.path) }, label = { Text(r.label) }) } } }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    browser.parentPath?.let { p -> IconButton({ onNavigate(p) }, Modifier.size(34.dp)) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回上级") } }
                    LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        itemsIndexed(browser.breadcrumbs) { idx, c ->
                            val last = idx == browser.breadcrumbs.lastIndex
                            if (idx > 0) Icon(Icons.Rounded.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(c.label, Modifier.clip(RoundedCornerShape(8.dp)).clickable { onNavigate(c.path) }.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = if (last) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = if (last) FontWeight.Bold else FontWeight.Medium)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Surface(Modifier.weight(1f).fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.34f)) {
                    if (browser.subdirectories.isEmpty()) Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Hint("此目录下没有子文件夹，可直接点击“选择此目录”") }
                    else LazyColumn(Modifier.fillMaxSize().padding(6.dp)) {
                        items(browser.subdirectories, key = { it.rootId }) { dir ->
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onNavigate(dir.rootId) }.padding(horizontal = 12.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Folder, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(10.dp))
                                Text(dir.displayName, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onUseSystemPicker) { Text("系统选择器") }; Spacer(Modifier.weight(1f)); TextButton(onDismiss) { Text("取消") }; Spacer(Modifier.width(6.dp)); Button({ onSelect(browser.location) }) { Text("选择此目录") }
                }
            }
        }
    }

@Composable
private fun ControlActions(controller: AppController, scope: CoroutineScope, onExecute: () -> Unit, compact: Boolean) {
    val h = if (compact) 44.dp else 48.dp; val plan = controller.plan
    if (plan == null) {
        Button({ controller.createPreview(scope) }, enabled = !controller.isBusy, modifier = Modifier.fillMaxWidth().height(h)) {
            if (controller.isBusy && controller.progress == null) CircularProgressIndicator(Modifier.size(19.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary) else Icon(Icons.AutoMirrored.Rounded.ManageSearch, null)
            Spacer(Modifier.width(8.dp)); Text("生成改名预览")
        }
    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ controller.createPreview(scope) }, enabled = !controller.isBusy, modifier = Modifier.weight(1f).height(h)) { Icon(Icons.Outlined.Refresh, null, Modifier.size(19.dp)); Spacer(Modifier.width(6.dp)); Text("重新预览") }
        Button(onExecute, enabled = !controller.isBusy, modifier = Modifier.weight(1f).height(h)) {
            Icon(Icons.Rounded.DriveFileRenameOutline, null, Modifier.size(19.dp)); Spacer(Modifier.width(6.dp)); Text(if (plan.mode == OperationMode.Transform) "执行隐匿" else "执行恢复")
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PreviewPanel(controller: AppController, modifier: Modifier, fillAvailableHeight: Boolean) = Card(modifier.animateContentSize(), shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)) {
    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val plan = controller.plan
        // On phones the panel sits below a long settings column: scroll it into view whenever a new status appears.
        val requester = remember { BringIntoViewRequester() }
        LaunchedEffect(controller.errorMessage, controller.infoMessage, controller.report, controller.progress != null) {
            if (controller.errorMessage != null || controller.infoMessage != null || controller.report != null || controller.progress != null) requester.bringIntoView(Rect(0f, 0f, 1f, 1200f))
        }
        Row(Modifier.bringIntoViewRequester(requester), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("改名预览", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold); Hint("执行前核对每一个原文件名与目标文件名") }
            plan?.let { p -> Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) { Text("${p.mappings.size} 个文件", Modifier.padding(horizontal = 12.dp, vertical = 7.dp), color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold) } }
        }
        // Status lives next to the preview so it is visible right after pressing a button, in both layouts.
        controller.progress?.let { p ->
            SoftGroup {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Text("已处理 ${p.completedFiles} / ${p.totalFiles} 个文件 · ${p.completedDirectories} / ${p.totalDirectories} 个目录", fontWeight = FontWeight.SemiBold); Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { p.completedFiles.toFloat() / p.totalFiles.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth())
                    if (p.currentDirectory.isNotEmpty()) Text(p.currentDirectory, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        controller.errorMessage?.let { MessageCard(Icons.Outlined.ErrorOutline, "需要处理", it, true, controller::dismissError) }
        controller.infoMessage?.let { MessageCard(Icons.Outlined.Info, "提示", it, false, controller::dismissInfo) }
        controller.report?.let { ReportCard(it) }
        if (plan == null) {
            Column(Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val done = controller.report != null
                Box(Modifier.size(82.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)), contentAlignment = Alignment.Center) { Icon(if (done) Icons.Outlined.CheckCircle else Icons.AutoMirrored.Rounded.ManageSearch, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary) }
                Spacer(Modifier.height(16.dp)); Text(if (done) "本次操作已经结束" else "还没有生成预览", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                Hint(if (done) "如需继续，请重新选择设置并生成预览。" else "选择目录，然后点击“生成改名预览”。", Modifier.padding(top = 6.dp))
            }
            return@Column
        }
        var expandedDirs by remember(plan) { mutableStateOf(plan.directories.singleOrNull()?.let { setOf(it.directoryId) } ?: emptySet()) }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)).padding(horizontal = 13.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(8.dp))
            Text("${plan.directories.size} 个目录 · ${plan.mappings.size} 个文件，没有名称冲突" + if (plan.skipped.isEmpty()) "" else "（另有目录将被跳过）", Modifier.weight(1f), color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            val allExpanded = expandedDirs.size == plan.directories.size
            TextButton({ expandedDirs = if (allExpanded) emptySet() else plan.directories.mapTo(HashSet()) { it.directoryId } }) { Text(if (allExpanded) "全部收起" else "全部展开") }
        }
        if (plan.skipped.isNotEmpty()) MessageCard(Icons.Outlined.ErrorOutline, "以下目录将被跳过", plan.skipped.joinToString("\n"), true)
        LazyColumn((if (fillAvailableHeight) Modifier.weight(1f) else Modifier.height(420.dp)).fillMaxWidth()) {
            plan.directories.forEach { dir ->
                val expanded = dir.directoryId in expandedDirs
                item(key = "directory:${dir.directoryId}") {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { expandedDirs = if (expanded) expandedDirs - dir.directoryId else expandedDirs + dir.directoryId }.padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight, if (expanded) "收起目录" else "展开目录", Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.width(6.dp))
                        Icon(Icons.Rounded.Folder, null, Modifier.size(23.dp), tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(10.dp))
                        Text(dir.relativePath, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceVariant) { Text(if (dir.mappings.isEmpty()) "仅清理配置" else "${dir.mappings.size} 个文件", Modifier.padding(horizontal = 9.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall) }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
                }
                if (expanded) itemsIndexed(dir.mappings, key = { _, m -> "mapping:${dir.directoryId}:${m.itemId}" }) { idx, m ->
                    Row(Modifier.fillMaxWidth().padding(start = 42.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(29.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) { Text("${idx + 1}", style = MaterialTheme.typography.labelSmall) }
                        Spacer(Modifier.width(11.dp)); Column(Modifier.weight(1f)) { Text(m.fromName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium); Text("→  ${m.toName}", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold) }
                    }
                    HorizontalDivider(Modifier.padding(start = 42.dp), color = MaterialTheme.colorScheme.outline.copy(alpha = 0.16f))
                }
            }
        }
    }
}

@Composable private fun Hint(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
@Composable private fun SoftGroup(content: @Composable () -> Unit) = Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.38f), content = content)
@Composable private fun SoftDivider() = HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outline.copy(alpha = 0.24f))
@Composable private fun IconBadge(icon: ImageVector, size: Dp, corner: Dp, iconSize: Dp = 22.dp) =
    Box(Modifier.size(size).clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)), contentAlignment = Alignment.Center) { Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(iconSize)) }

// Opaque container: a translucent elevated card shows its own shadow through the content.
@Composable private fun PanelCard(compact: Boolean = false, content: @Composable ColumnScope.() -> Unit) =
    Card(shape = RoundedCornerShape(if (compact) 16.dp else 18.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)) { Column(Modifier.fillMaxWidth().padding(if (compact) 14.dp else 16.dp), content = content) }

@Composable private fun SectionTitle(title: String, subtitle: String) { Text(title, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium); Hint(subtitle) }

@Composable private fun OptionRow(title: String, description: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, compact: Boolean, enabled: Boolean) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium); Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = if (compact) 2 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis) }
        Spacer(Modifier.width(12.dp)); Switch(checked, onCheckedChange, enabled = enabled)
    }

@Composable private fun MessageCard(icon: ImageVector, title: String, message: String, error: Boolean, onDismiss: (() -> Unit)? = null) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Card(colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.10f)), shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.Top) {
            Icon(icon, null, tint = color); Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = color, fontWeight = FontWeight.Bold)
                // Long failure lists scroll inside the card instead of pushing the preview away.
                Text(message, Modifier.padding(top = 3.dp).heightIn(max = 180.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
            }
            onDismiss?.let { IconButton(it, Modifier.size(32.dp)) { Icon(Icons.Rounded.Close, "关闭", Modifier.size(18.dp)) } }
        }
    }
}

@Composable private fun ReportCard(report: OperationReport) {
    val msg = buildString {
        append("已完成 ${report.completedDirectories} 个目录，共改名 ${report.renamedFiles} 个文件。\n执行用时 ${report.elapsedMs / 1000}.${(report.elapsedMs % 1000).toString().padStart(3, '0')} 秒")
        if (report.failures.isNotEmpty()) append("\n失败：${report.failures.joinToString("\n")}")
        if (report.warnings.isNotEmpty()) append("\n提示：${report.warnings.joinToString("\n")}")
    }
    MessageCard(if (report.isSuccess) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, if (report.isSuccess) "操作完成" else "操作部分完成", msg, !report.isSuccess)
}
