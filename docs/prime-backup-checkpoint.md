# Prime Backup 备份与回档手册

适用组合为 Minecraft Java 26.3、Java 25、Fabric Loader 0.20.1、Carpet、Carpet ROE 和改造版 Prime Backup `1.14.0+roe.2`。联动回档使用 MCDReforged 的 Vanilla Handler 和带请求 ID 的停服应答。整套 PB 流程在 MCDReforged 2.16.2 上实测，2.15.7 已验证的是独立的停服接管插件。

> [!WARNING]
> 回档会用所选时间点的文件替换当前存档。启用、升级或回档可能出现服务器崩溃、存档损坏、数据丢失，或机器与假人状态无法恢复。正式操作前请把当前世界和 PB 库各备一份独立完整副本，保存在回档不会覆盖的位置，并在可丢弃的副本上完整演练备份与恢复。

**使用 C2ME 的服务器请保留现有备份方案。** 当前改造版在载入 C2ME 时会拒绝在线托管捕获，开启分组后定时备份可能无法产生新的恢复点。先用对应模组栈的隔离副本验证，再切换自动备份。详见[正式服前的只读核对](#正式服前的只读核对)。

## 在隔离服安装

1. 关闭隔离服的 Minecraft 和 MCDReforged。将 Carpet ROE JAR 放进 Minecraft 的 `mods/`，同一 `mod id` 只保留一个版本。把随包提供的 Prime Backup `.pyz` 放进 MCDReforged 的 `plugins/`，同一 `prime_backup` 插件 ID 只保留一个版本。使用 MCDReforged 自己的 Python 环境安装源码包中的 `requirements.txt`。
2. 在 PB 的 `config/prime_backup/config.json` 中合并下方字段。保持原有时间策略，示例使用两小时间隔。新组会建在 `storage_root/roe_groups/`。隔离服使用独立的 `storage_root` 和 Minecraft 工作目录。
3. 要在运行中做托管备份，在 Minecraft JVM 的 `-jar` 前加 `-Dcarpet.roe.onlineCheckpoint=true`。要从备份点续跑，再执行 `/carpet setDefault checkpointRestart true`。即便 PB 的 `online_checkpoint` 关闭，在线普通托管备份也用同一个安全暂存入口。加载额外模组时，只有经过同版本写盘审查、确认不会在此保存边界之外改动世界目录的模组，才按安装环境添加到 `-Dcarpet.roe.onlineCheckpoint.auditedMods=<顶层模组ID,顶层模组ID>`。
4. 在隔离服等第一轮计划备份完成，从 `!!pb list` 和 `!!pb show g1.1` 核对状态。分别验证可续跑和仅存档的结果，再选同一可续跑点做两种回档。把保存与复制时间、文件规模、模组版本和联动结果记入验收记录。安装兼容的 GCA 并持久化 `/carpet setDefault fakePlayerResident true`，才可捕获在线假人的检查点。

```json
{
  "enabled": true,
  "storage_root": "./pb_files",
  "backup": {
    "source_root_use_mcdr_working_directory": true,
    "targets": ["world"]
  },
  "scheduled_backup": {
    "enabled": true,
    "interval": "2h",
    "crontab": null
  },
  "restore": {
    "create_pre_restore_backup": true,
    "countdown_sec": 10
  },
  "roe_groups": {
    "enabled": true,
    "online_checkpoint": true,
    "capture_limit_ms": 2500,
    "capture_reply_timeout_sec": 15,
    "restore_stop_timeout_sec": 120
  }
}
```

把 `world` 换成 `server.properties` 的 `level-name`。在线捕获要求 PB 只选择这个目录。使用 `ignore_patterns` 时保留地形、实体、POI、玩家数据、加载票、世界规则和两端批次文件。示例为隔离演练留出 2.5 秒捕获预算，正式设置结合宿主和存档大小实测确定。主线程同步采集、世界刷盘、POI 排空和同步文件操作都可能超过预算，这些步骤无法中途安全终止。达到期限会拒绝发布当前视图。文件复制和检查受期限约束，PB 扫描、去重、压缩和组内写盘在游戏主线程离开捕获后进行。托管路径保留已有 autosave 和冻结状态。旧版 PB 的 `server.turn_off_auto_save` 配置继续服务于原生非托管创建。

## 定时备份和回档

- `!!pb list` 同时列出托管备份和传统的数字 ID 备份。`!!pb show g1.2` 查看某个定时点和组内原生 PB ID，`!!pb show m1` 查看手动托管点。
- `!!pb back g1.2` 查看此点可用的回档方式。`!!pb back g1.2 normal` 按原生世界加载。`!!pb back g1.2 checkpoint` 请求恢复该点的机器执行状态，支持状况由该点捕获结果决定。两条恢复命令沿用 `!!pb confirm`、倒计时和 `!!pb abort`。
- 检查点捕获失败时会尝试生成独立的普通暂存视图。视图验证成功，才生成显示为「仅存档」的点。视图也无法可靠取得时，这次任务失败，原可恢复点和定时编号继续有效。检查点回档在恢复文件之前验证所选点，选中点无效时保留当前世界。
- `!!pb make 备注` 创建手动托管点。手动和定时的新正式点合计最多 24 个。每次创建完成并通过校验后，才让最早可以清理的点到期。手动点不占定时组六个成功位置，当前组的底层基准即使从列表到期也会保留到不再需要。
- Minecraft 完全停止后仍可用 `!!pb make` 创建普通托管点。PB 先核对 MCDReforged 的停止状态和 `level-name`，阻止 Minecraft 在暂存期间启动，并持有独占 `session.lock`。文件比对成功后才释放启动限制和开始后台存储。正在停服、目录归属不明或文件锁被占时会拒绝。
- `!!pb tag g1.2 protected set true` 添加人工保护，`!!pb tag g1.2 protected clear` 解除。也可保护 `m1`。受保护点计入 24 个名额。24 个点均受保护时，备份会报告满额并在捕获前结束。`!!pb retention preview` 可只读查看占用、实际下一个到期候选以及旧库和临时保护的处理范围。
- `!!pb back 42` 继续使用历史数字 ID。旧库的定时与常规自动清理由托管选项暂停。历史备份保留在旧库，预览供评估接管，启用新功能不会自动接管或删除历史。回档前临时备份位于原生 PB 库，检查点及普通回档均可创建。原生 `prune.temporary_backup` 可以单独设置，1.14.0 默认最多 10 份、最长 30 天，实际清理在所配置的原生周期运行。
- `show latest`、`back latest` 和对应的 `~n` 从两个目录里一起查找。只有原生数字点支持的操作，例如原生删除、导出和数据库删文件，要求显式数字 ID。历史数字点使用 `!!pb back 42` 原生行为，`!!pb back 42 normal` 会明确拒绝，其中的旧启动标记可能被原生回档读取。需要清理旧标记时，先提取到独立副本并核对内容。
- 外部导入和临时点转正式需要使用独立的原生库。这两个入口在托管模式下会明确提示，避免另行创建绕开 24 点上限的正式恢复点。

## 离线搬走单组并恢复

存储目录形如 `pb_files/roe_groups/group-7/`。一个组根里保存 PB 数据库 `prime_backup.db`、PB 的 `blobs/` 和启用 chunking 时的 `packs/` 以及组标记。组间没有共享 blob 或 pack。活跃组还会增加备份，已经写完六次的组也可能因保留策略发生精确过期。停止 MCDReforged 后完整复制组目录，或使用底层能够覆盖整个组目录的原子快照。只复制 SQLite 数据库或任选部分 blob 不能独立恢复。

```text
python PrimeBackup-v1.14.0+roe.2.pyz -d /copy/group-7 list
python PrimeBackup-v1.14.0+roe.2.pyz -d /copy/group-7 extract 2 . -r -o /empty/restored-world
```

这里的 `2` 是复制组内的原生 PB 数字 ID。列表可用于查询仍存在哪些恢复点。离线提取会保留备份内的惰性检查点文件，Minecraft 仅在受控检查点回档将它与同批 `level.dat` 校验并安装有效标记后才执行续跑。普通模式会清理恢复世界中的检查点文件。不要手动激活来源不明或批次不匹配的标记。

## 正式服前的只读核对

取得该实例的实际文件系统类型、世界树大小和静态模组清单。检查 Minecraft 工作目录与 `level-name`，确认无符号链接或 junction 将文件指向另一个可写目录。核对可能在保存线程之外更新数据的模组、旁路同步任务、地图工具和外部写入程序。对 GCA、AMS、TIS、ORG 等额外版本逐个核对，同一 ID 的不同实现不能沿用一次测试的结论。

载入 C2ME 时，两种在线托管捕获都会拒绝。固定版 `0.4.2-alpha.0.116` 的隔离实测中，底层已记录区域写入错误，原版保存指令仍回报成功。单独关闭 `ioSystem.replaceImpl` 会停用替换的 I/O 后端，异步卸载保存依然存在，隔离验证仍维持拒绝。替代配置改变 I/O 路径，实际性能影响未量化。后续验证需要排空并追踪异步队列，确认地形、实体和 POI 的落盘失败都能阻止发布。 [C2ME 固定版发布记录](https://www.curseforge.com/minecraft/mc-mods/c2me/files/9450177)

本实现使用经过校验的普通文件复制。测试 NTFS 卷的 64 KiB 块克隆调用返回 Win32 错误 1。VSS 提供方的只读查询需要管理员权限，本次没有触发卷快照。APFS 的逐文件 clonefile 可降低复制成本，仍需证实整个世界批次在应用侧已排空写入。可行的正式验收环境应使用同宿主、同文件系统、同模组和相近体量的独立副本。用持续写入的机器与区块负载检查暂停分布、超时、阶段失败和冷启动对照，再决定采用容量能够覆盖的普通暂存或接入专用快照。 [Microsoft ReFS 与 NTFS 能力对照](https://learn.microsoft.com/en-us/windows-server/storage/refs/refs-overview) · [Windows 卷影副本](https://learn.microsoft.com/en-us/windows/win32/vss/shadow-copies-and-shadow-copy-sets) · [Apple APFS 克隆和快照](https://developer.apple.com/documentation/foundation/about-apple-file-system)

此前的 `1.14.0+roe.1` 候选没有新版托管目录。曾用旧候选建组的测试目录仍可用 PB 原生 CLI 单组提取。用 `1.14.0+roe.2` 验收时为它准备新的托管存储目录，原版数字历史可保留并以只读预览确认数量。

## 来源与构建

Prime Backup 衍生源码基于 TISUnion Prime Backup v1.14.0，保留 LGPL-3.0 和原版权信息，配套制品含对应的完整源码。在 PB 源码目录运行 `python -m pip install -r requirements.txt` 后，用 `python -m mcdreforged pack -o ./package` 重新生成插件。Carpet ROE 可用 Java 25 执行本仓库的 `./gradlew build verificationJar` 构建，服务器安装发行 JAR。 [Prime Backup v1.14.0 上游发布](https://github.com/TISUnion/PrimeBackup/releases/tag/v1.14.0)

[规则使用指南](rules.md) · [计划停服与重启手册](checkpoint-restart.md) · [隔离服复现方法](../verification/README.md)
