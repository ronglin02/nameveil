<p align="center">
  <img src="brand/nameveil-icon-generated.png" width="144" alt="NameVeil icon" />
</p>

<h1 align="center">NameVeil · 名隐</h1>

<p align="center">完全离线、可预览、可恢复的跨平台文件名隐匿工具</p>

[1.2.2 更新日志](CHANGELOG.md)

NameVeil 支持 Android、Windows、Linux 桌面，以及没有 GUI 的 Linux 服务器。它把目录中的文件改成无扩展名的 20 位随机名称，并把恢复配置保存在文件所在目录；复制完整目录到另一台客户端后即可继续恢复。

```text
旅行照片.jpg        → 8hm6IIZ7JEL6fw7eQgK8
合同最终版.pdf      → 2FbM9ZsR6cN1kL4pQ7xA
```

## 适用边界

NameVeil 用于规避仅根据原文件名或 `.jpg`、`.pdf` 等扩展名工作的简单扫描逻辑。

> [!IMPORTANT]
> NameVeil 不修改文件内容，因此不是内容加密工具。读取文件头、MIME、媒体元数据或完整内容的软件仍可能识别文件类型。需要对抗内容扫描时，应使用成熟的加密容器或磁盘加密。

运行时完全离线。用于恢复文件名的配置随目录保存。界面偏好保存在当前设备，复制文件夹时只需带上目录内的恢复配置。

## 单一配置格式

项目只支持一种固定格式：

| 文件 | 用途 |
| --- | --- |
| `NAMEVEIL` | 已完成操作的正式配置 |
| `NAMEVEIL.pending` | 正在执行时的事务配置；意外中断后用于恢复 |

每个实际包含文件的目录保存自己的配置，复制整个目录树时恢复信息会自然随文件一起移动。

固定外层格式：

```json
{
  "format": "nameveil-config",
  "version": 1,
  "recoveryPassword": "用户输入的密码",
  "kdf": "PBKDF2-HMAC-SHA256",
  "iterations": 100000,
  "salt": "...",
  "cipher": "AES-256-GCM",
  "nonce": "...",
  "ciphertext": "..."
}
```

文件名映射位于 AES-256-GCM 密文中，不会直接出现在配置文本里。PBKDF2 明确使用 UTF-8 密码字节，因此中文密码也能在 Android、Windows 和 Linux 之间恢复。

隐匿预览只生成映射并检查名称。确认执行后，每个目录先加密、写入恢复清单，再开始改名。新清单使用 10 万轮 PBKDF2，这是现有 v1 客户端接受的最低值。恢复预览需要解密清单，已有清单按其中记录的轮数读取，包括此前的 31 万轮。

## 密码找回与“君子模式”

配置中的 `recoveryPassword` 是刻意保留的明文字段，因此恢复时无需输入密码：

- GUI：恢复预览会自动读取配置中的密码，并填入密码框；随后切换到「隐匿文件名」即可直接复用。若所选目录使用了多组密码，则不会自动填入，界面会提示重新输入。
- 「设置 → 记住密码」默认开启，在本机设置中明文保存最近使用的密码，重启应用后仍会自动填入；关闭开关会立即清除已保存的密码。
- CLI：`NameVeil restore <目录>` 不需要密码；`NameVeil password <目录>` 可显示配置中的密码。

这意味着 NameVeil 的密码用于降低误操作和让配置保持结构化，**不用于对抗能读取配置文件的人**。AES-GCM 的价值是让普通文本扫描看不到原文件名并检测配置损坏，而不是提供真正的保密性。

如果连 `NAMEVEIL` 配置也丢失，随机文件名与原名之间的映射将无法找回，所以复制或备份时必须包含该文件。

## GUI 使用

1. 打开应用，默认进入「恢复文件名」。需要生成随机名时，切换到「隐匿文件名」。
2. 选择目录；Android 已授予所有文件访问权限时使用应用内目录选择器（可随时切换到系统选择器），否则使用系统目录授权页；桌面端使用系统目录选择器。
3. 隐匿时输入密码，恢复时无需输入。Android、Windows 和 Linux 桌面共用默认收起的「设置」，展开可调整记住上次目录（默认开启，支持直接路径与 SAF 持久化授权）、记住密码（默认开启）、子目录、扩展名、外观（跟随系统 / 日间 / 夜间）和多线程。Android 端还会显示默认开启的「所有文件访问模式」开关，已授权时直接走本地文件系统高速改名（跳过 SAF 逐文件媒体扫描），首次未授权或手动关闭时自动回退 SAF 兼容模式，且随时可通过该开关重新请求权限。
4. 生成预览，核对所有文件名映射。
5. 二次确认后执行。

「设置 → 多线程」控制同时处理的目录数；同一目录内的文件按顺序改名（文件系统本身会串行化同目录的改名，并发只会增加开销）。「自动」按可用处理器数选取 1–4，「单线程」逐个目录处理，「手动」可输入 1–16，初始值为 4。结果页显示从执行开始到结束的用时。

执行进度和结果在应用内显示。Android 切换应用后，已确认的任务可在进程存活期间继续。系统回收进程时任务会中断。

三端会记住上述设置。Windows 默认保存至 `%APPDATA%\NameVeil\settings.json`，Linux 默认保存至 `$XDG_CONFIG_HOME/NameVeil/settings.json`（未设置该变量时为 `~/.config/NameVeil/settings.json`，与当前工作目录无关），Android 使用应用本机偏好。

桌面端可在「设置 → 设置文件」中：

- **更改位置**：选择任意目录，设置会保存为该目录下的 `NameVeil-settings.json`，旧文件随之删除；默认目录中只保留一行指向新位置的 `location` 文件。
- **删除设置文件**：先弹窗列出将要删除的每一项，确认后才执行。只会删除 NameVeil 自己创建并带有 NameVeil 标记的设置文件、`location` 指向文件、NameVeil 临时文件，以及已经变空的默认 `NameVeil` 文件夹。不会递归删除，不会跟随符号链接，你自选目录及其中的其他文件始终保留。删除后，本次运行中的修改不再保存，选择保存位置即可重新启用。

默认递归处理并移除扩展名。“保留扩展名”会降低对后缀扫描的规避效果，因此标记为不推荐。

## 无 GUI Linux / CLI

```bash
NameVeil --help
```

隐匿需要密码，推荐通过环境变量输入，避免进入 shell 历史或进程列表（恢复无需密码）：

```bash
export NAMEVEIL_PASSWORD='your password'
```

```bash
# 只预览
NameVeil protect /data/archive --dry-run

# 隐匿
NameVeil protect /data/archive --yes

# 显示配置中保存的密码
NameVeil password /data/archive

# 恢复
NameVeil restore /data/archive --yes
```

| 选项 | 作用 |
| --- | --- |
| `--dry-run` | 只输出预览，不修改文件 |
| `--yes` / `-y` | 非交互确认；脚本或服务环境必须显式使用 |
| `--no-recursive` | 只处理指定目录 |
| `--keep-extension` | 保留扩展名，不推荐 |
| `--threads auto\|off\|N` | 自动、串行或指定 1–16 路并发，如 `--threads 4` |
| `--no-progress` | 隐藏终端的逐目录执行进度，仍输出最终结果。无图形会话使用终端输出。 |
| `--password-env NAME` | 隐匿时的密码环境变量，默认 `NAMEVEIL_PASSWORD` |
| `--password VALUE` | 隐匿时直接传入密码，不推荐 |
| `--gui` | 明确启动桌面 GUI |

## 事务安全

每个目录独立执行：

1. 扫描文件并完成缺失项、重复项和目标名冲突检查。有问题的目录在预览中列为「将被跳过」，不会阻塞其他目录。
2. 在当前目录写入包含全部映射的 `NAMEVEIL.pending`，并强制落盘（fsync）后才开始改名。
3. 逐个改名。如果一项失败，回滚本目录已改名的文件，并重新列出目录核对文件名；只有核对通过才删除 pending 配置，否则保留它供恢复。
4. 全部成功后将 pending 提交为 `NAMEVEIL`。

多个目录按所选并发数并行处理。恢复时直接改回原名；全部改完并核对目录后才删除配置。若 `NAMEVEIL.pending` 无法读取（写入过程中断）且目录中没有疑似已改名的文件，恢复会只清理这份损坏的配置。当前名与原名重叠的配置不是 NameVeil 生成的，会被拒绝且不改动任何文件。

## 平台要求

| 平台 | 要求 | 产物 |
| --- | --- | --- |
| Android | Android 8.0 / API 26 或更高 | 签名 APK |
| Windows | 64 位 Windows | MSI 或自带运行时的应用目录 |
| Linux 桌面/服务器 | 64 位 Linux；CLI 不要求图形会话 | DEB 或自带运行时的应用目录 |

开发环境需要 JDK 17；Android 构建需要 Android SDK Platform 35。Gradle 版本由仓库内 Wrapper 管理。

## 本地开发与构建

```powershell
# 桌面 GUI
./gradlew.bat :composeApp:run

# 测试
./gradlew.bat desktopTest

# Android debug APK
./gradlew.bat :composeApp:assembleDebug

# Windows MSI
./gradlew.bat :composeApp:packageMsi

# Windows 免安装目录（完整目录需要一起复制）
./gradlew.bat :composeApp:createDistributable
```

Linux：

```bash
./gradlew :composeApp:run --args="--help"
./gradlew :composeApp:packageDeb
```
