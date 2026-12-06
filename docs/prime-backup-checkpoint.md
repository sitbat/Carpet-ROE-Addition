# Prime Backup 备份与回档手册

适用组合为 Minecraft Java 26.3、Java 25、Fabric Loader 0.20.1、Carpet、Carpet ROE 和改造版 Prime Backup `1.14.0+roe.3`。联动回档使用 MCDReforged 2.16.2 的 Vanilla Handler 和带请求 ID 的停服应答。独立的停服接管插件曾在 MCDReforged 2.15.7 验证。

> [!WARNING]
> 回档会用所选时间点的文件替换当前存档。启用、升级或回档可能出现服务器崩溃、存档损坏、数据丢失，或机器与假人状态无法恢复。正式操作前请把当前世界和 PB 库各备一份独立完整副本，保存在回档不会覆盖的位置，并在可丢弃的副本上完整演练备份与恢复。

**使用 C2ME 时先在隔离服验收。** 在线采集只支持经过核对的 C2ME 发行包和已接入保存流程的模组。遇到未知模组、写盘失败或无法确认同一时间点的数据时，本次备份会失败，已有备份点继续保留。详见 [固定版 C2ME 在线备份](#固定版-c2me-在线备份)。

## 在隔离服安装

使用与当前 Carpet ROE 配套的 PB 安装包。维护者可从 0.1.14 的 PB 源码包应用配套增量补丁。 [底稿与打包说明](../mcdr/prime-backup-nonblocking-6.md)

1. 关闭隔离服的 Minecraft 和 MCDReforged。将 Carpet ROE JAR 放进 Minecraft 的 `mods/`，同一 `mod id` 只保留一个版本。把随包提供的 Prime Backup `.pyz` 放进 MCDReforged 的 `plugins/`，同一 `prime_backup` 插件 ID 只保留一个版本。使用 MCDReforged 自己的 Python 环境安装源码包中的 `requirements.txt`。
2. 在 PB 的 `config/prime_backup/config.json` 中合并下方字段。保持原有时间策略，示例使用两小时间隔。新组会建在 `storage_root/roe_groups/`。隔离服使用独立的 `storage_root` 和 Minecraft 工作目录。
3. 要在运行中做托管备份，在 Minecraft JVM 的 `-jar` 前加 `-Dcarpet.roe.onlineCheckpoint=true`。要创建可续跑的备份，在 PB 开启 `roe_groups.online_checkpoint`，再执行 `/carpet setDefault checkpointRestart true` 和 `/carpet setDefault checkpointBackup true`。 `checkpointBackup` 默认关闭，也可以用 `/carpet checkpointBackup true` 临时开启。即便 PB 的 `online_checkpoint` 关闭，在线普通托管备份也用同一个安全暂存入口。加载额外模组时，只有经过同版本写盘审查、确认不会在此保存边界之外改动世界目录的模组，才按安装环境添加到 `-Dcarpet.roe.onlineCheckpoint.auditedMods=<顶层模组ID,顶层模组ID>`。
4. 在隔离服等第一轮计划备份完成，在 `!!pb list` 找到该点的数字，再用 `!!pb show 128` 核对状态。下文的 `128` 都请换成列表中实际显示的编号。分别验证可续跑和仅存档的结果，再选同一可续跑点做两种回档。把保存与复制时间、文件规模、模组版本和联动结果记入验收记录。安装兼容的 GCA 并持久化 `/carpet setDefault fakePlayerResident true`，才可捕获在线假人的检查点。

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

- `!!pb list` 用数字显示定时托管点、手动托管点和历史备份。列表中的详情和回档按钮使用同一编号。`◆` 表示该点带有检查点，可选择检查点回档。`!!pb show 128` 查看该点状态和位置。托管点的详情也给出组内原生 PB ID，离线提取时会用到它。
- `!!pb back 128` 查看该托管点可用的回档方式。`!!pb back 128 normal` 按普通方式加载世界。`!!pb back 128 checkpoint` 请求恢复该点捕获的机器执行状态。两种回档沿用 `!!pb confirm`、倒计时和 `!!pb abort`。
- 一个可续跑备份包含同一游戏刻的世界和检查点。关闭任一开关后，PB 直接获取普通安全快照。检查点采集失败时，PB 另取一次普通安全快照，成功后按原定时或手动任务入库，占一个编号和一个保留名额。普通采集也失败时，本次不产生新点。已有检查点仍可按原有条件回档。
- `!!pb make 备注` 创建手动托管点。手动和定时的新正式点合计最多 24 个。每次创建完成并通过校验后，才让最早可以清理的点到期。手动点不占定时组六个成功位置，当前组的底层基准即使从列表到期也会保留到不再需要。
- Minecraft 完全停止后仍可用 `!!pb make` 创建普通托管点。PB 先核对 MCDReforged 的停止状态和 `level-name`，阻止 Minecraft 在暂存期间启动，并持有独占 `session.lock`。文件比对成功后才释放启动限制和开始后台存储。正在停服、目录归属不明或文件锁被占时会拒绝。
- `!!pb tag 128 protected set true` 添加人工保护，`!!pb tag 128 protected clear` 解除。受保护点计入 24 个名额。24 个点均受保护时，备份会报告满额并在捕获前结束。`!!pb retention preview` 可只读查看占用、实际下一个到期候选的编号以及旧库和临时保护的处理范围。
- `!!pb back 42` 继续使用历史数字 ID。旧库的定时与常规自动清理由托管选项暂停。历史备份保留在旧库，预览供评估接管，启用新功能不会自动接管或删除历史。回档前临时备份位于原生 PB 库，检查点及普通回档均可创建。原生 `prune.temporary_backup` 可以单独设置，1.14.0 默认最多 10 份、最长 30 天，实际清理在所配置的原生周期运行。
- `show`、`back` 和 `tag` 可用 `latest` 或 `~n`，按时间从托管点和原生正式点中选取。旧托管别名 `g1.2` 和 `m1` 仍可用于这三个入口，补全会提供数字 ID。历史点沿用 `!!pb back 42`，带模式的 `!!pb back 42 normal` 会拒绝。原生回档可能读取备份中的旧启动标记。需要清理旧标记时，先提取到独立副本并核对内容。
- 单点删除、导出和数据库删文件仍只接收原生备份的数字 ID。它们会明确拒绝托管数字和已经到期的托管数字。`!!pb delete_range` 只处理符合条件的原生点。
- 外部导入和临时点转正式需要使用独立的原生库。这两个入口在托管模式下会明确提示，避免另行创建绕开 24 点上限的正式恢复点。

## 固定版 C2ME 在线备份

此流程使用 Minecraft 26.3、固定 C2ME `0.4.2-alpha.0.116` 和配套 Prime Backup `1.14.0+roe.3.nonblocking.6`。使用 ScalableLux 时也会核对已验证的发行文件。保持安装的模组版本和保存设置与隔离验收一致。

在 Minecraft 的 JVM 参数中添加 `-Dcarpet.roe.onlineCheckpoint.fixedC2me=true`，然后在 PB 的 `roe_groups` 配置中将 `nonblocking_online_capture` 设为 `true`。要创建可续跑备份，保留 `online_checkpoint: true` 并启用 Carpet 的 `checkpointRestart` 和 `checkpointBackup`。PB 继续使用单一世界目录目标和原有数字编号。未知模组的保存路径必须完成审查，旧版 `auditedMods` 选项无法为固定版 C2ME 补上缺失的保存证据。

主线程在一个完整游戏刻的边界采集运行状态，随后恢复游戏刻。后台把这次采集与密封底稿拼成独立世界，再由 PB 压缩和入库。采集仍会有一次短顿，时长随活跃区块、实体和机器负载变化。隔离回档时，服务器会等待目标区块、加载票和支持的假人恢复就绪，再继续下一个游戏刻。

启用固定版联动后，Minecraft 会在启动时将一份私有世界底稿放到工作目录下的 `roe-native-baselines/`。启动耗时和额外磁盘占用取决于世界大小。安排第一次实际回档前，在隔离服核对底稿大小、成功出点和两种回档结果。

`capture_limit_ms` 控制主线程采集预算。`capture_reply_timeout_sec` 是 PB 等待 Java 完成后台暂存的总时限，可按实测世界体量调整，范围为 1 至 300 秒。延长回执等待时限不延长主线程采集预算。

在世界的 `.roe-datapack-backups/<目录>/<归档>.zip` 中已有的数据包历史会随启动基线保留。运行中更新这些归档后，下一次在线检查点需要重建启动基线。

在线检查点支持经过核对的 `fzsd_score.sc`（`1.1-beta.1-fabric-26.3-fix.2`）。该应用须由固定版本 Carpet 自动加载。检查点保留应用的全局数据和假人类型巡检剩余刻数，回档时在模拟恢复前装回。普通回档按脚本的原生启动流程读取备份里的队伍缓存。若玩家连接或退出还有一刻内的应用任务待处理，采集会等这些任务执行，再尝试取得完整检查点。

带有该应用状态的检查点使用格式 4，回档时须使用支持该格式的 Carpet ROE。其他 Scarpet 应用、附加的事件处理程序或异步任务仍须具备独立的恢复支持。

完全停服后仍可用 `!!pb make` 创建普通的数字备份点。

关闭托管联动时，配套 PB 的在线普通备份仍会完整暂存 Carpet Org 的常驻假人恢复目录。遇到档案改名会在同一任务内重试。一次成功仍使用原来的编号、备注、定时标签和保留设置。

如果使用 Carpet CuO 的 `/chunk remove` 或 `/chunk regen` 直接修改区块，这两条命令照常执行。此后的固定版 C2ME 在线备份会暂停出点，直到 Minecraft 正常重启并建立新底稿。之前的备份点仍可查询和回档。

### Syncmatica 蓝图

支持固定 Syncmatica 0.3.20 的存储布局。在线托管备份同时保存投影记录和该刻已被引用的蓝图。上传或投影编辑尚未完成、蓝图缺失、原生文件名和内容校验不一致时，这一次备份会拒绝发布。

`!!pb back 128 normal` 和 `!!pb back 128 checkpoint` 都会检查该点引用的蓝图。回档在 Minecraft 停止后只向服务端的 `syncmatics/` 补齐缺失蓝图，已有相同内容会直接复用。同名文件内容不同会阻止回档。无关蓝图和历史备份沿用原有管理方式。

### 回档中断

如果 PB 报告发现上次回档的恢复目录，请保持 Minecraft 停止。保留日志指明的目录，并核对其中的 `trash_bin/` 和 `retained/`。里面可能有回档前的原始世界和保留文件。PB 下一次回档会保留这些文件并提示处理。确认恢复或另存可用世界副本后，再移走恢复目录并重试原编号。

## 从 roe.2 升级及保留编号

1. 停止 Minecraft 和 MCDReforged。将 PB 的配置、原生库、`roe_groups/catalog-v2.db` 和完整的各组目录作为同一套 `storage_root` 制作停服副本。世界目录另存一份。先对这套隔离副本更换插件并启动。
2. 启用 `roe_groups` 后，首次打开托管目录会按原入库顺序为仍保留的 roe.2 正式点分配数字。用 `!!pb list` 和 `!!pb show` 核对原生旧号指向的点，再用原 `gN.S` 或 `mN` 查询并记录新数字。重启后再对照编号和时间。
3. 新数字与原生库共用 SQLite 的自增高水位。原生回档前保护点也从这套序列取号。迁移、任务中断和到期清理会留下空号，已分配的数字不回收。

托管目录和原生库的编号记录成对保存。迁移后在同一卷内移动完整存储根时，需要保留原数据库文件。将主库复制为新文件、替换主库，或使两边的编号记录不一致，都会让这版插件和配套 CLI 拒绝打开编号库。主库启用数字编号后，`!!pb database reassign_backup_id` 会拒绝重排。

请保留最新的完整存储根，使用独立副本提取存档。若把两边同时原位覆盖为同一份旧快照，软件只能读到快照当时的编号记录，无法得知之后发过的号。需要回退旧插件时，请在升级前的完整副本上演练。

命令行工具 `python PrimeBackup-v1.14.0+roe.3.pyz -d <目录>` 单独打开一个 PB 库。打开有效配对的主库时，只列出原生记录，`show`、`back`、`export` 和 `extract` 会拒绝托管编号。要离线提取托管点，请打开对应的独立组目录。

## 离线搬走单组并恢复

存储目录形如 `pb_files/roe_groups/group-7/`。一个组根里保存 PB 数据库 `prime_backup.db`、PB 的 `blobs/` 和启用 chunking 时的 `packs/` 以及组标记。组间没有共享 blob 或 pack。活跃组还会增加备份，已经写完六次的组也可能因保留策略发生精确过期。停止 MCDReforged 后完整复制组目录，或使用底层能够覆盖整个组目录的原子快照。只复制 SQLite 数据库或任选部分 blob 不能独立恢复。

```text
python PrimeBackup-v1.14.0+roe.3.pyz -d /copy/group-7 list
python PrimeBackup-v1.14.0+roe.3.pyz -d /copy/group-7 show 2
python PrimeBackup-v1.14.0+roe.3.pyz -d /copy/group-7 extract 2 . -r -o /empty/restored-world
```

这里的 `2` 是复制组内的原生 PB 数字 ID。`list` 查询组内仍存的原生编号，`show 2` 的 `roe_group_v1` 标签中 `public_id` 字段是此点在原实例的数字编号，如 `128`。先在原实例用 `!!pb show 128` 记下组名及原生 ID，或用单组的 `list` 和 `show` 反查，再按组内原生 ID 提取。离线提取会保留备份内的惰性检查点文件，Minecraft 仅在受控检查点回档将它与同批 `level.dat` 校验并安装有效标记后才执行续跑。普通模式会清理恢复世界中的检查点文件。不要手动激活来源不明或批次不匹配的标记。

## 正式服前的只读核对

取得该实例的实际文件系统类型、世界树大小和静态模组清单。检查 Minecraft 工作目录与 `level-name`，确认无符号链接或 junction 将文件指向另一个可写目录。核对可能在保存线程之外更新数据的模组、旁路同步任务、地图工具和外部写入程序。对 GCA、AMS、TIS、ORG 等额外版本逐个核对，同一 ID 的不同实现不能沿用一次测试的结论。

固定版 `0.4.2-alpha.0.116` 的隔离实测中，底层记录区域写入错误时，原版保存指令仍可能回报成功。启用固定版在线模式时，ROE 核对地形、实体、兴趣点和额外模组文件的保存情况。安装版本或存储路径不同、未完成的写入，以及无法证实的世界文件都会阻止发布。 [C2ME 固定版发布记录](https://www.curseforge.com/minecraft/mc-mods/c2me/files/9450177)

本实现使用经过校验的普通文件复制。测试 NTFS 卷的 64 KiB 块克隆调用返回 Win32 错误 1。VSS 提供方的只读查询需要管理员权限，本次没有触发卷快照。APFS 的逐文件 clonefile 可降低复制成本，仍需证实整个世界批次在应用侧已排空写入。可行的正式验收环境应使用同宿主、同文件系统、同模组和相近体量的独立副本。用持续写入的机器与区块负载检查暂停分布、超时、阶段失败和冷启动对照，再决定采用容量能够覆盖的普通暂存或接入专用快照。 [Microsoft ReFS 与 NTFS 能力对照](https://learn.microsoft.com/en-us/windows-server/storage/refs/refs-overview) · [Windows 卷影副本](https://learn.microsoft.com/en-us/windows/win32/vss/shadow-copies-and-shadow-copy-sets) · [Apple APFS 克隆和快照](https://developer.apple.com/documentation/foundation/about-apple-file-system)

此前的 `1.14.0+roe.1` 候选没有新版托管目录。曾用该候选建组的测试目录可用 PB 原生 CLI 单组提取。`1.14.0+roe.2` 的 `catalog-v2.db` 可按[升级说明](#从-roe2-升级及保留编号)在完整副本上迁移。

## 来源与构建

Prime Backup 衍生源码基于 TISUnion Prime Backup v1.14.0，保留 LGPL-3.0 和原版权信息，配套制品含对应的完整源码。在 PB 源码目录运行 `python -m pip install -r requirements.txt` 后，用 `python -m mcdreforged pack -o ./package` 重新生成插件。Carpet ROE 可用 Java 25 执行本仓库的 `./gradlew build verificationJar` 构建，服务器安装发行 JAR。 [Prime Backup v1.14.0 上游发布](https://github.com/TISUnion/PrimeBackup/releases/tag/v1.14.0)

[规则使用指南](rules.md) · [计划停服与重启手册](checkpoint-restart.md) · [隔离服复现方法](../verification/README.md)
