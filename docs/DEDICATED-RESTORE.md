# 专用服务端还原与分支切换

## 设置

配置位于 `plugins/MineBackupPlugin/config.yml`。

```yaml
dedicated-restore:
  mode: SIDECAR
  restart-script: ""
  sidecar-start-timeout-seconds: 5
  world-release-timeout-seconds: 8
  operation-timeout-seconds: 3600
```

使用 `DISABLED` 可关闭此流程。脚本路径可以是绝对路径，也可相对于服务器的工作目录。留空时，工作目录里需要恰好有一个匹配的脚本。Windows 支持 `start.bat`、`start.cmd`、`run.bat` 或 `run.cmd`，Unix 支持 `start.sh` 或 `run.sh`。

Sidecar 用 `cmd.exe /c` 执行 Windows 批处理，用 `/bin/sh` 执行 Unix shell 文件。其他显式文件必须可执行。脚本应启动一个服务器实例。若使用托管面板，请关闭 JVM 退出即重启功能，由 Sidecar 控制重启时点。

## 交接与重启

1. 确认当前固定的 v3 项目、操作权限、来源覆盖和重启配置。还原请求可以在倒计时内确认或取消。分支切换需要确认精确的预览。
2. 后端授予保存退出步骤时，插件先保存所有在线玩家和已加载世界，记录每个世界的释放探测路径，再启动独立 JVM 中的 Sidecar。
3. 子进程查询同一后端操作并验证身份，写入就绪标记。父进程提交交接后踢出玩家并调用 Bukkit 正常停服。
4. Sidecar 等待父 JVM 退出，并连续三次确认记录的世界路径均已释放。之后确认原操作的释放步骤。若主程序重启，通过同一后端域核对原操作。
5. 磁盘结果明确且后端授予当前重开的许可后，Sidecar 在锁内记录本次启动并至多执行一次脚本。脚本启动后，由新 JVM 验证实际世界和新会话。
6. 等服务器可以接受连接后，玩家手动重新加入。

开始写盘的后端范围由预览显示。分开保存的维度或其他加载世界可能不在绑定目录中。全服一起保存和关闭，但后端只修改本次绑定所覆盖的数据。

## 交接记录与恢复

记录位于 `plugins/MineBackupPlugin/restart/v3/<handoff-id>/`，与世界文件分开。

| 文件 | 用途 |
| --- | --- |
| `handoff.json` | 原操作、后端、步骤、世界探测证据和脚本参数。 |
| `ready.json`、`committed.json`、`aborted.json` | 就绪、提交和中止记录。 |
| `sidecar.lock`、`launch.json` | 子进程所有权和脚本启动记录。 |
| `result.json` | 本次交接或脚本启动结果。 |
| `bound.json` | 新会话绑定后的确认记录。 |

`/mb status` 可查看保留的 Sidecar 状态。普通启动会读取已有记录，脚本启动由原交接所有者管理。旧 3.x 的属性文件可用于诊断历史还原。

- `RESTART_STARTED` 表示创建了脚本进程。实际启动情况看新服务器日志。
- `RESTART_FAILED` 时检查脚本，在后端确认世界可安全打开后手动启动。
- `UNCERTAIN` 时保持离线，按原后端域及操作编号核对写盘、回滚和恢复状态。

## Paper 诊断

Paper 自带的 `org.joml` 在 Java 25 下可能输出 `sun.misc.Unsafe::objectFieldOffset` 弃用日志。若遇到 Paper 的插件手动保存告警，依据日志时间线区分本插件调用和其他世界写入。插件执行保存时会暂时停用对应世界的自动保存。

遇到 `Corrupt regionfile header detected` 时，请暂停写入，保留 Paper 的 `.backup`、相关 `.mca`、归档、交接记录和后端日志。先在副本核对归档，再决定回滚或采用 Paper 保存的修复结果。结合释放步骤与文件差异定位不一致发生在哪一阶段。[人工验收](MANUAL-ACCEPTANCE.md)
