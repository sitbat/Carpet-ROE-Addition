# 检查点重启操作手册

`checkpointRestart` 是默认关闭的实验性规则。拥有原版停服权限的管理员可以在完整游戏刻结束时保存受支持的机器运行状态，正常关闭服务器，再从同一份世界存档冷启动。

> [!WARNING]
> 实验性检查点可能导致服务器崩溃、世界存档损坏或数据丢失。机器的时序、假人的动作与物品栏、加载器及其他模组状态都可能恢复不完整。使用前先独立保存一份完整的服务器备份，包含世界、配置和相关模组的数据，再在与正式服环境相同的隔离副本上演练停服、恢复和故障处理。

计划停服把启动时会读取的检查点标记写在当前世界中。Prime Backup 联动在服务器运行时捕获独立的文件视图，将待恢复数据保存在备份点内。回档时可选按原生方式加载世界，或从同一备份点恢复受支持的运行状态。 [Prime Backup 在线检查点与回档](prime-backup-checkpoint.md)

## 计划停服

1. 用 Carpet 保存开服默认值。若有在线的普通假人，服务器需安装 Gugle Carpet Addition（GCA），并为同一世界持久开启假人驻留。

   ```text
   /carpet setDefault checkpointRestart true
   /carpet setDefault fakePlayerResident true
   ```

   只在有 GCA 且需要恢复普通假人时执行第二条。关服前会核对驻留的开服默认值，并检查存档后 `<world>/serverconfig/guglecarpetaddition/residents.json` 中的假人名单。

2. 执行 `/checkpointRestart check` 查看当前状态。游戏内预检通过时显示方块和流体的待执行更新数，受阻时列出原因和处理方法，容量超限时显示容量下限。控制台也会报告待执行更新数和容量下限。预检期间服务器照常模拟，世界、假人和加载票保持原状态。预检通过只代表当前没有可确定的阻塞，实际停服仍会保存世界并读回检查点验证。
3. 执行 `/checkpointRestart stop`。排队回执之后还需等待检查点写入。游戏内收到写入成功并开始停服的消息后，等待进程正常退出。通过控制台或 RCON 发令时也应看服务端日志，写入成功的英文回执为 `Checkpoint saved; stopping the server`。若命令报告失败，按提示处理，详细原因可在服务端日志查看，此时服务端继续运行。
4. 从同一份世界存档和匹配的依赖启动服务端。模拟与假人动作会暂停，主线程继续加载区块与常驻假人。依赖全部就绪后自动恢复，并消费检查点文件。开服时会自动读取已有的检查点，即使此时规则为关闭。

新版检查点按维度和区块保存计划刻，复用类型表并紧凑存储位置、触发时间、优先级和顺序。预检的容量下限只计入计划刻列本身，每项 29 字节。64 MiB 配额还涵盖结构、类型表、其他运行状态及 NBT 解析开销。目标标记路径已占用时，停服在写临时文件或保存世界前拒绝，发布前还会再次核对路径。

关服前会读回临时文件并校验计划刻。读回校验、世界保存和批次核对都成功后，服务端才会发布检查点。检查点会检查本次刷盘中的原版区块及 SavedData 写入错误。发现写入失败时，服务器继续运行，修复存储路径后可重试。一次原版保存中的其他文件可能已写入，以服务端报出的具体失败路径为准。

## 让普通停服使用检查点

在运行中执行 `/carpet checkpointRestart true` 和 `/carpet checkpointReplaceStop true`，从下一次普通 `stop` 生效。用以下命令保存为当前世界的开服默认值。

```text
/carpet setDefault checkpointRestart true
/carpet setDefault checkpointReplaceStop true
```

规则沿用原版停服权限，适用于控制台、游戏内和 RCON。若只开启了 `checkpointReplaceStop`，普通 `stop` 会拒绝并提示开启 `checkpointRestart`。一个已排队的检查点停服按接受时的决定执行。再发停服命令或 `/checkpointRestart vanillaStop` 会收到已排队的提示。关掉 `checkpointReplaceStop` 后，新发出的普通 `stop` 走原版流程。`/checkpointRestart stop` 仍可显式发起检查点停服。

需要跳过本次检查点时，执行 `/checkpointRestart vanillaStop`。恢复已暂停时，普通 `stop`、MCDR 的同组命令以及 `vanillaStop` 都沿用恢复期间的存档保护，保留原检查点。重启后继续尝试恢复原保存批次。

### MCDReforged

普通 MCDR 停服命令可接入 Carpet ROE Checkpoint Stop，支持 MCDReforged 2.15.7 和 2.16.2。先为 Minecraft 安装包含 `checkpointReplaceStop` 和停服协议的 Carpet ROE JAR。把 `roe_checkpoint_stop.py` 放进 MCDR 的 `plugins/`，执行 `!!MCDR plugin load roe_checkpoint_stop.py`，或启动 MCDR 自动加载。插件使用 MCDR 已有的 `vanilla_handler` 和标准输入输出，适用于该 handler 的 `stop` 命令。MCDR 版本或内置入口失配时，插件记录诊断并保留 MCDR 自带行为。 [Carpet ROE Checkpoint Stop](../mcdr/roe_checkpoint_stop.py)

| 原有命令 | JVM 正常退出后 |
| --- | --- |
| `!!MCDR server stop` | MCDR 保持运行 |
| `!!MCDR server restart` | MCDR 启动一个新 JVM，由同一世界消费检查点 |
| `!!MCDR server stop_exit` | MCDR 退出 |

每次操作先向当前 JVM 发出只读兼容探测。5 秒内收到匹配回执后，插件才发出停服请求。探测超时会结束本次任务，Minecraft 继续运行。确认已安装带停服协议的 JAR 后可直接重试。也可显式卸载配套插件。

发出停服请求后，明确拒绝会立即结束此次 MCDR 任务，并把原因写到 MCDR 日志中。修复后可以直接重发原命令。等待期间，先发出的任务保持有效，重复发出的停服或重启会收到提醒。30 秒仍无正式回执时，结果显示为未知，并继续等待。可用 `!!MCDR status` 查看 JVM 状态，在 Minecraft 控制台查阅检查点日志。进程先退出而缺少对应的正式回执时，此次插件任务结束。异常退出由 MCDR 和 CrashRestart 处理。

插件可用 `!!MCDR plugin unload roe_checkpoint_stop` 卸载。探测中卸载会结束本次任务。已发出停服时卸载会清除本次 MCDR 后续动作，Java 仍可能完成此前收到的停服请求。重载前先等当前任务结束。若只需要让游戏、控制台或 RCON 的 `stop` 写检查点，可单独使用 Minecraft 规则。

## 启动时的状态

恢复期间玩家暂时无法登录，主线程仍可处理控制台和 RCON 命令。用 `status` 可查看当前是空闲、正在准备、等待区块或假人，还是因错误暂停。等待满 60 秒会记录一次警告，随后每秒检查依赖，区块或假人晚到后仍会自动恢复。恢复完成的服务端日志回执为 `Checkpoint restored; resuming world simulation`。

| 场景 | 控制台操作 |
| --- | --- |
| 查看正在等待什么或当前报错 | `checkpointRestart status` |
| 已处理待恢复任务的问题，需要立即重新检查 | `checkpointRestart retry`，适用于已经完成准备的检查点 |
| 加载途中需要先关闭服务端 | 用普通 `stop` 退出，保留原检查点供后续启动 |
| 确定放弃本次续跑 | `checkpointRestart cancel` 会删除检查点并从当前世界状态恢复普通模拟 |

恢复阶段的 `save-all flush` 会被拒绝，避免覆盖用于本次恢复的世界数据。若检查点无法读取、保存批次不符，或检查点已经消费，服务器会保持暂停、保留标记并显示报错。需要继续原计划刻时，用普通 `stop` 退出，再启动含原配检查点的完整世界副本。

## 能继续的状态

- 已覆盖的状态包括待执行方块事件、活动区块内的计划方块刻和流体刻、移动活塞进度、实体和方块实体的运行顺序、世界随机状态，以及幻翼、巡逻队和猫的原版生成计时。
- 普通假人支持徒步和单独乘坐矿车，能继续 Carpet 操作、挖掘、持续使用物品和物品冷却。检查点保留假人随机状态及 GCA 已排队的自动换工具，背包与潜影盒补货随物品栏状态恢复。
- Carpet ORG Addition 1.46.0 的物品分类动作可续跑。其他 ORG 动作、睡眠、已抛出钓鱼钩、打开容器和暂不支持的乘客关系会让检查点停服报出假人和原因。`/realplayer` 离线物品栏会话需要完成安全合并或保存待处理记录，检查点停服才能继续。 [离线物品栏冲突处理](rules.md#离线物品栏会话)
- 检查点临时加载票在恢复后提供约 200 游戏刻的过渡。长期运行依靠常驻假人、持久化加载器或原版强加载。其他模组仅保存在内存中的自定义状态需要由对应模组提供恢复机制。

## 存档边界

如需留存可续跑的计划停服点，保留同一次关服的完整世界目录，其中包括 `<world>/data/roe-restart-checkpoint.dat`。`checkpointReplaceStop` 关闭时，普通 `stop` 走原版保存流程。进程异常退出时，可恢复的内容取决于最后成功写入的存档。

新版写入格式 3，NBT 读取配额为 64 MiB。同一次检查点停服会在 `level.dat` 和检查点中写入唯一保存批次。开服时先核对批次、维度和游戏刻，再安装临时加载票或恢复运行状态。成功恢复后会在世界 `data` 目录保留 `roe-restart-checkpoint-consumed-<批次 UUID>.dat` 消费记录。批次校验依赖同次保存的 `level.dat`，从备份续跑时应恢复停服后、首次启动前的完整世界副本。

已有格式 1、2 标记仍按原有的游戏刻和维度校验恢复。两种格式的读取配额分别为 160 MiB 和 64 MiB。两种格式未记录保存批次，处理旧标记时应核对它与同一次关服的完整存档。回退前使用与旧版匹配的存档副本。

AMS 音符盒加载票使用各维度的原版 `chunk_tickets.dat`，可单独使用。Prime Backup 回档后的加载票和机器续跑受对应测试组合、备份点及恢复模式约束。 [AMS 规则说明](rules.md#保存-ams-音符盒加载票) · [Prime Backup 在线检查点与回档](prime-backup-checkpoint.md)

[检查点验收结果](../VERIFICATION.md) · [破基岩机微时序标准](../VERIFICATION.md#破基岩机微时序验收标准)
