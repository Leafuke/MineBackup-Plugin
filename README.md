# MineBackupPlugin

MineBackupPlugin 是 Spigot 和 Paper 的 MineBackup 联动插件。4.0.1 使用 Minecraft 联动 v3 协调世界保存、备份项目、还原和 Sidecar 重启。

## 安装

1. 下载与服务端匹配的依赖。可以使用提供 Minecraft 联动 v3 的一代 MineBackup 主程序，或使用二代 FolderRewind 和提供 v3 的 MineRewind 插件。将主世界目录配置为项目来源，并启用主程序联动。[MineBackup 发布页](https://github.com/Leafuke/MineBackup/releases) · [FolderRewind 下载页](https://folderrewind.top/download/) · [MineRewind 发布页](https://github.com/Leafuke/FolderRewind-Plugin-Minecraft/releases)
2. 在世界所在的机器上运行主程序与本机 KnotLink 服务。插件使用回环端口 `6372` 接收信号、`6376` 发起查询。[KnotLink 服务发布页](https://github.com/KnotLink-Protocol/KnotLinkService/releases)
3. 将 `MineBackupPlugin-4.0.1.jar` 放入 `plugins`，启动 Minecraft 服务端并检查 `plugins/MineBackupPlugin/config.yml`。插件验证服务器当前加载的主世界存储目录，再用它匹配项目。
4. 执行 `/mb status` 检查联动。未固定项目时，插件跳过已确认离线的实例，自动绑定唯一匹配主世界的在线项目。多个项目匹配时，请管理员用 `/mb status fix` 选定目标。固定项目失联时保留原选择，可启动原备份软件、改选其他项目，或用 `/mb status ask` 解除固定并重新匹配。

旧版桌面端点可通过只读方式诊断。目录、备份、还原和云任务需要已验证的 v3 端点和相应能力。KnotLink 不可用时插件仍可运行，本地 `/mb save` 和 `/mb status` 可用。

在线备份要求后端与服务端一起保证捕获期间的写入边界。当前通用 Bukkit 平台提供本地保存，但在收到需要严格冻结世界写入的步骤时会拒绝该次热备份。离线备份可在世界停止后通过主程序执行。

### Minecraft 与 Java

发布单个 Java 21 字节码 JAR，默认使用 Spigot 1.21.1 API 构建。目标服务端范围为 Minecraft 1.21.1 至 26.3。1.21.x 服务端使用 Java 21，26.x 使用 Java 25。逐版本的实际运行结果见[人工验收记录](docs/MANUAL-ACCEPTANCE.md)。

## 命令与权限

| 命令 | 作用 |
| --- | --- |
| `/mb help [主题]` | 显示有权使用的命令，可按主题筛选。单独输入 `/mb` 也可打开帮助。 |
| `/mb status` | 显示联动、固定项目、操作与 Sidecar 状态。 |
| `/mb status fix [<choice> [<scope>]]` | 列出候选项或固定本服务器的备份目标。 |
| `/mb status ask` | 解除固定并重新匹配。存在多个匹配时等待管理员选择。 |
| `/mb save` | 保存玩家及已加载的世界。 |
| `/mb backup [备注]` | 请求备份当前世界。需要严格写冻结时按平台能力返回结果。 |
| `/mb restore [备份引用]` | 还原选中版本，省略参数时使用最新版本。 |
| `/mb confirm`、`/mb stop` | 提交或取消仍在倒计时中的还原。 |
| `/mb list configs`、`/mb list folders <项目引用>` | 浏览已选后端的项目和来源。 |
| `/mb list backups [current [页码]]` | 浏览当前世界的备份。 |
| `/mb list backups <项目引用> <来源引用>` | 查询指定来源的备份列表。 |
| `/mb target backup <项目引用> <来源引用> [备注]` | 为明确指定的来源创建备份。 |
| `/mb checkout [分支名或 ID]` | 查看分支，或预览有能力的 FolderRewind 项目的分支切换。 |
| `/mb cloud upload [备份引用]` | 浏览可上传版本，或上传已选定的精确备份。 |
| `/mb cloud sync-history` | 合入当前项目的云历史元数据。 |
| `/mb cloud status <后端域 UUID> <操作 UUID>` | 查询原云任务的回执。 |
| `/mb auto start <分钟> [backup\|remind]` | 启动备份或提醒计划，默认 `backup`。 |
| `/mb auto status`、`/mb auto stop` | 查看或停止当前计划。 |
| `/mb reload` | 重新加载插件配置。 |

带空格的文件夹、文件名和参数可以双引号包围。双引号与反斜杠可用 `\` 转义。分支和云命令取决于目标能力，分支切换在确认预览后提交。还原和分支切换都作用于当前世界。云服务和凭据在主程序内配置。

命令采用 `minebackup.command.*` 前缀下的细粒度权限，默认 OP 可用。旧节点 `minebackup.command` 为 3.x 已有命令保留兼容授权，细粒度显式拒绝优先。新功能对应以下节点后缀。按实际授权查看 `/mb help`。

| 功能 | 权限后缀 |
| --- | --- |
| 固定或解除固定、浏览当前世界备份 | `status.fix`、`list.current` |
| 分支切换 | `checkout` |
| 云上传、同步历史、补查云回执 | `cloud.upload`、`cloud.sync-history`、`cloud.status` |
| 提醒计划、查看自动化状态 | `auto.remind`、`auto.status` |

有查询权限的玩家可点击云任务消息里的「查询任务」，悬停查看完整指令。控制台会显示可复制的查询命令。查询云回执还需要对应任务的上传或历史同步权限，且限定为当前绑定的目标和后端域。

## 配置

全局设置位于 `plugins/MineBackupPlugin/config.yml`。4.0.1 继续读取 `config-version: 2`，缺少的新增键使用默认值。较早的 v1 文件会备份为 `config-v1-backup-时间.yml`，然后生成 v2 配置。编辑后用 `/mb reload` 应用。

```yaml
general:
  broadcast-operations: true

localization:
  default-language: zh_cn
  follow-player-locale: true

auto-backup:
  mode: BACKUP
  interval-minutes: 0
```

`broadcast-operations` 控制可选操作广播。控制台使用默认语言。启用 `follow-player-locale` 时按玩家客户端语言发送消息，提供 `zh_cn` 和 `en_us`。自动化间隔为零时关闭，`REMIND` 只提醒玩家，`BACKUP` 按计划提交备份请求。

## 还原与重启

`dedicated-restore.mode` 默认为 `SIDECAR`。停服前插件预检脚本、完成保存并确认 Sidecar 就绪。Sidecar 等待父 JVM 退出和世界文件释放，后端确认结果可安全重开并授予许可后启动一次脚本。结果待核对时保持离线，按原操作回执诊断。脚本启动后，等服务器可以接受连接时由玩家手动重连。[专用服务端还原](docs/DEDICATED-RESTORE.md)

## 构建

```text
./gradlew clean build --no-daemon
```

验证其他 Spigot API 时使用指定版本的 Java 运行 wrapper。编译出的插件类始终以 Java 21 为目标。

| Spigot API | Gradle 使用的 JDK |
| --- | ---: |
| `1.21.1-R0.1-SNAPSHOT`（默认） | 21 |
| `1.21.11-R0.1-SNAPSHOT` | 21 |
| `26.1.2-R0.1-SNAPSHOT` | 25 |
| `26.2-R0.1-SNAPSHOT` | 25 |
| `26.3-R0.1-SNAPSHOT` | 25 |

使用 `-PspigotApiVersion=26.3-R0.1-SNAPSHOT` 选择对应行。Windows 使用 `gradlew.bat`。发布使用默认 API 构建的单个 JAR。[架构说明](docs/ARCHITECTURE.md) · [第三方来源](THIRD-PARTY-NOTICES.md)
