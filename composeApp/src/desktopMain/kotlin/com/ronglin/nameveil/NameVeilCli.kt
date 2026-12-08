package com.ronglin.nameveil

import com.ronglin.nameveil.core.*
import java.nio.file.*

object NameVeilCli {
    const val VERSION = APP_VERSION
    private val passwordCommands = setOf("password", "show-password", "recover-password")

    suspend fun run(args: Array<String>, gateway: DesktopStorageGateway): Int {
        val first = args.firstOrNull()?.lowercase()
        if (first == null || first == "help" || args.any { it == "--help" || it == "-h" }) { printHelp(); return 0 }
        if (first in setOf("--version", "version")) { println("NameVeil $VERSION"); return 0 }
        return try {
            val opts = parseOptions(args.drop(1))
            val loc = gateway.locationFor(Path.of(opts.dir))
            val engine = RenameEngine(gateway, gateway, opts.workers)
            val mode = when (first) {
                "protect", "transform" -> OperationMode.Transform
                "restore", "recover", in passwordCommands -> OperationMode.Restore
                else -> throw IllegalArgumentException("未知命令：${args.first()}。使用 --help 查看帮助。")
            }
            val plan = engine.createPlan(loc, mode, if (mode == OperationMode.Transform) readPassword(opts) else "", opts.recursive, opts.keepExt)
            if (first in passwordCommands) {
                println(plan.passwords.singleOrNull() ?: throw IllegalArgumentException(if (plan.passwords.isEmpty()) "所选目录中没有可读取的配置密码" else "所选目录包含多组不同密码，请分别选择对应目录找回"))
                return 0
            }
            val action = if (plan.mode == OperationMode.Transform) "隐匿" else "恢复"
            println("NameVeil $VERSION · $action 预览\n目录：${plan.location.displayPath}\n涉及目录：${plan.directories.size}，文件：${plan.mappings.size}\n")
            plan.skipped.forEach { println("跳过：$it") }
            plan.mappings.take(100).forEach { println("${it.directoryPath}: ${it.fromName} -> ${it.toName}") }
            if (plan.mappings.size > 100) println("……其余 ${plan.mappings.size - 100} 条未显示")
            if (opts.dryRun) { println("\n仅预览：未修改任何文件。"); return 0 }
            if (!opts.yes) {
                val c = System.console() ?: throw IllegalArgumentException("非交互环境执行时必须显式添加 --yes；可先使用 --dry-run 检查。")
                if (c.readLine("\n确认执行？输入 yes 继续：")?.trim()?.lowercase() != "yes") { println("已取消，未修改任何文件。"); return 0 }
            }
            var lastDir = 0
            val report = engine.execute(plan) { p ->
                if (opts.progress && p.completedDirectories != lastDir) { lastDir = p.completedDirectories; println("[$lastDir/${p.totalDirectories}] ${p.currentDirectory}") }
            }
            println("\n完成目录：${report.completedDirectories}，改名文件：${report.renamedFiles}")
            report.warnings.forEach { println("警告：$it") }; report.failures.forEach { println("失败：$it") }
            if (report.isSuccess) 0 else 1
        } catch (e: Exception) {
            System.err.println("错误：${e.message ?: e::class.simpleName}"); 2
        }
    }

    private fun parseOptions(args: List<String>): CliOptions {
        var dir: String? = null; var rec = true; var keepExt = false; var workers = automaticWorkers()
        var prog = true; var dry = false; var yes = false; var pw: String? = null; var pwEnv = "NAMEVEIL_PASSWORD"; var i = 0
        fun next(flag: String) = args.getOrNull(++i) ?: throw IllegalArgumentException("$flag 后缺少参数")
        while (i < args.size) {
            when (val a = args[i]) {
                "--no-recursive" -> rec = false; "--recursive" -> rec = true; "--keep-extension" -> keepExt = true
                "--no-progress" -> prog = false; "--dry-run" -> dry = true; "--yes", "-y" -> yes = true
                "--threads" -> workers = when (val c = next("--threads")) {
                    "auto" -> automaticWorkers(); "off" -> 1
                    else -> c.toIntOrNull()?.takeIf { it in 1..MAX_WORKERS } ?: throw IllegalArgumentException("--threads 需要 auto、off 或 1–$MAX_WORKERS")
                }
                "--password" -> pw = next("--password"); "--password-env" -> pwEnv = next("--password-env")
                else -> {
                    if (a.startsWith('-')) throw IllegalArgumentException("未知选项：$a")
                    if (dir != null) throw IllegalArgumentException("只能指定一个目录")
                    dir = a
                }
            }
            i++
        }
        return CliOptions(dir ?: throw IllegalArgumentException("缺少要处理的目录"), rec, keepExt, workers, prog, dry, yes, pw, pwEnv)
    }

    private fun readPassword(opts: CliOptions): String {
        opts.password?.let { require(it.isNotEmpty()) { "密码不能为空" }; return it }
        System.getenv(opts.passwordEnv)?.takeIf { it.isNotEmpty() }?.let { return it }
        val console = System.console() ?: throw IllegalArgumentException("当前环境无法安全读取密码；请设置 ${opts.passwordEnv}，或使用 --password（不推荐）。")
        val chars = console.readPassword("配置密码：") ?: throw IllegalArgumentException("未读取到密码")
        return try { String(chars).also { require(it.isNotEmpty()) { "密码不能为空" } } } finally { chars.fill('\u0000') }
    }

    private fun printHelp() = println(
        """
        NameVeil $VERSION — 完全离线的批量文件名隐匿/恢复工具
        用法：NameVeil <protect|restore|password> <目录> [选项]  |  NameVeil --gui
        选项：
          --dry-run              只生成预览，不修改文件
          --yes, -y              非交互确认执行
          --no-recursive         只处理指定目录，不扫描子目录
          --keep-extension       保留扩展名（会降低对后缀扫描的规避效果）
          --threads <auto|off|N> 自动、串行或指定并发数（1–$MAX_WORKERS）
          --no-progress          隐藏终端执行进度
          --password-env <名称>  隐匿时从环境变量读取密码，默认 NAMEVEIL_PASSWORD
          --password <密码>      隐匿时直接传入密码（不推荐）；恢复自动使用配置中保存的密码
          --help, -h / --version 显示帮助 / 版本
        """.trimIndent(),
    )

    private data class CliOptions(
        val dir: String, val recursive: Boolean, val keepExt: Boolean, val workers: Int,
        val progress: Boolean, val dryRun: Boolean, val yes: Boolean, val password: String?, val passwordEnv: String,
    )
}
