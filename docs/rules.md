# Carpet ROE 规则手册

规则适用于 Minecraft Java 26.3 专用服务端。各节列出用途、依赖、权限和操作方法。

## 查看和设置规则

规则均默认关闭。用 `/carpet list ROE` 查看规则。直接修改规则只影响本次运行，`setDefault` 写入当前世界的 `carpet.conf`，`removeDefault` 移除持久设置并恢复规则默认值。下面以方块实体优化为例。

```text
/carpet fastBlockEntityTickerRemoval
/carpet fastBlockEntityTickerRemoval true
/carpet fastBlockEntityTickerRemoval false
/carpet setDefault fastBlockEntityTickerRemoval true
/carpet removeDefault fastBlockEntityTickerRemoval
```

## 方块实体更新项移除优化

`fastBlockEntityTickerRemoval` 的开关在下一次世界更新前生效。若从使用独立配置的 0.1.0 升级，请用 `/carpet setDefault fastBlockEntityTickerRemoval true` 迁移原来的开启设置。

在 Carpet ROE Addition 的维度更新列表中，启用后按当前位置移除当前条目。关闭后首次普通删除会按需整理内部间隙，再按原版顺序搬运条目。切换只调整移除方法，方块实体更新、待处理条目合并和存档沿用原版流程。

Whiteout 的 `mc117075` 会把即时删除变成延迟批量删除。要验证或使用原版的即时删除语义，须关闭该 Whiteout 选项。若构造时已经检测到其他模组提供的非 `ArrayList` 活跃列表，Carpet ROE Addition 会记录告警并沿用该列表。

## 保存 AMS 音符盒加载票

`persistentAmsNoteBlockTickets` 默认关闭，适用于 Carpet AMS Addition 的音符盒区块加载器，包括音符盒上方放骨块的配置。使用原版区块票据存档保留加载区块、等级和剩余游戏刻。开服后原红石时钟接着续票，停止续票时按原时长到期。

```text
/carpet persistentAmsNoteBlockTickets true
/carpet persistentAmsNoteBlockTickets false
/carpet setDefault persistentAmsNoteBlockTickets true
/carpet removeDefault persistentAmsNoteBlockTickets
```

普通开关立即影响下一次保存。打开时，已生效的音符盒加载票也会写入存档。关闭时，当前加载票按原时长继续计时，而下一次保存会按 AMS 自身的持久化设置写入。

要在备份还原后恢复 AMS 加载票，请在备份前用 `setDefault` 开启，并确保备份包含保存后的世界、`carpet.conf` 和各维度的 `chunk_tickets.dat`。旧备份中未保存的票需要在还原后重新触发。使用 Prime Backup 的普通备份流程时，核对配置会先执行 `save-all flush` 并备份整个世界目录。 [Prime Backup 备份与回档手册](prime-backup-checkpoint.md)

## 假人不占玩家名额

`excludeFakePlayersFromPlayerLimit` 默认关闭。开启后，登录时按真人数量比较 `server.properties` 的 `max-players`。Carpet 的 `/player <名字> spawn` 和 `/player <名字> shadow` 产生的假人都不占名额。规则热切后立即用于后续登录检查。

```text
/carpet excludeFakePlayersFromPlayerLimit true
/carpet excludeFakePlayersFromPlayerLimit false
/carpet setDefault excludeFakePlayersFromPlayerLimit true
/carpet removeDefault excludeFakePlayersFromPlayerLimit
```

## 离线物品栏会话

`commandRealPlayer` 统一控制召唤、右键访问、物品操作和收回。默认值 `false` 关闭权限，`true` 和 `0` 允许普通真人玩家操作。`1` 至 `4` 对应原版最低权限等级，`ops` 与 `2` 使用同一权限检查。

```text
/carpet setDefault commandRealPlayer ops
/realplayer ExamplePlayer spawn
/realplayer ExamplePlayer kill
```

`kill` 保存物品变更后让假人下线。`despawn` 也是同一操作的别名。

游戏内会用简短中文提示召唤结果、会话保存或待合并物品的处理结果。召唤需要等待官方档案查询，最终结果会发给原命令发起者。控制台和 RCON 沿用英文回执。

账号名通过官方档案服务解析，目标需要有对应正版 UUID 的本服玩家存档。假人在执行命令的坐标和维度生成。真人在线或正在进入服务器时，召唤会被拒绝。

召唤需要安装 Gugle Carpet Addition。启用 GCA 的 `openFakePlayerInventory` 后，右键访问物品栏，`openFakePlayerEnderChest` 控制潜行右键时打开末影箱。会话可拿放物品、装备及末影箱内容，GCA 面板的动作按钮被禁用。

自动存档和会话结束只将物品变更合并回目标存档。真人登录时，服务器先回收假人并保存物品，再从真人原来的下线维度、坐标和朝向进服。存档写入异常会记到服务端日志并阻止此次交接。

玩家 `.dat` 在会话运行期间被替换时，服务器保留外部文件，并把未落盘的物品变更写入 `<world>/data/roe-realplayer-pending/<UUID>.dat`。待处理记录包含原物品、会话物品、账号 UUID 和版本标识。会话仍在线时，`kill` 会报告冲突。关服后，待处理记录会阻止同账号重新开启会话、真人登录或以相同 UUID 生成普通 Carpet 假人，直到管理员处理。GCA 2.12.10+build.105 的 `/bot load` 和驻留恢复也会在解析 UUID 后检查同一记录，拒绝原因写入服务端日志。如果待处理记录出现时，非托管假人已经用该 UUID 在线，原版保存仍会跳过该假人的玩家文件、统计和进度。

管理员可在关闭玩家和会话后处理记录。命令使用原版服务端所有者权限，独立于 `commandRealPlayer` 的配置。

```text
/realplayerRecovery <UUID> inspect
/realplayerRecovery <UUID> apply <revision>
/realplayerRecovery <UUID> archive <revision>
```

`inspect` 显示待处理文件和当前修订 UUID。服务器会验证原物品和提议中的物品、槽位及字段类型。记录损坏时，保留玩家文件及待处理记录，管理员可离线取证和处理。若当前玩家存档的物品仍与记录中的原物品相同，且归档状态可核对，`apply` 会合并记录里的物品并归档。若归档曾中断，只有在确认物品已经写入时才可重试并补归档。可安全升级的旧玩家文件也可套用，升级会改变非物品字段时需手工合并。

若当前物品已发生其他变化，先备份玩家存档及待处理记录，再离线核对记录的 `base_items` 和 `proposed_items` 并手工合并。确认处理完毕后执行 `archive`。已归档的记录保存在同目录的 `archive` 下。其余玩家数据由当前 `.dat` 保留，包括下线位置。

检查点停服需要先完成物品保存或待处理记录写入。两者都失败时，关服会被拒绝，原会话继续运行。普通 `stop` 也会尝试写入待处理记录。如果存储故障使保存和保护都失败，普通关服会在日志说明并继续退出。强制终止进程时只能依靠此前成功写入的记录。

从备份还原或手工修改玩家存档前，请先停服，避免外部工具在服务端校对并替换文件的同时写入。

## 检查点重启

`checkpointRestart` 是可热切换的实验性规则。拥有原版停服权限的管理员可以在完整游戏刻结束时写入检查点并正常关服。直接用 `/carpet checkpointRestart true` 或 `false` 可切换本次运行是否接受新的检查点停服请求。

```text
/carpet setDefault checkpointRestart true
/checkpointRestart check
/checkpointRestart stop
```

`check` 只读汇总当前停服阻塞和计划刻容量下限。游戏内按顺序提示停服排队、写入结果，并在失败时给出可操作的原因。实际停服会保存并读回检查点，核对检查点与世界的同次保存批次。有在线普通假人时，还需先用 `/carpet setDefault fakePlayerResident true` 持久开启 GCA 驻留。从同一存档启动后，模拟保持暂停，区块和常驻假人就绪后自动继续。恢复期间用控制台的 `checkpointRestart status` 查看等待项。 [检查点操作手册和故障处理](checkpoint-restart.md)

配合 Prime Backup 可以从已验证的在线备份点选择检查点回档。设置方法和可续跑条件在独立手册中说明。 [Prime Backup 备份与回档手册](prime-backup-checkpoint.md)

## Prime Backup 检查点备份

`checkpointBackup` 默认关闭，可热切换。配套 Prime Backup 的 `roe_groups.online_checkpoint`、Carpet 的 `checkpointRestart` 和此规则都开启后，PB 才尝试在备份中附加机器运行状态。

```text
/carpet checkpointBackup true
/carpet checkpointBackup false
/carpet setDefault checkpointBackup true
```

关闭后，新任务创建普通备份。已有检查点的回档仍沿用原有条件。 [Prime Backup 备份与回档手册](prime-backup-checkpoint.md)

## 让普通停服使用检查点

同时开启 `checkpointRestart` 和 `checkpointReplaceStop` 后，有原版停服权限的控制台、游戏管理员和 RCON 可以照常执行 `stop`。写入并校验检查点成功后服务端才退出。检查点被拒绝时，服务端继续运行。用 `/checkpointRestart vanillaStop` 可以执行一次普通停服。

```text
/carpet setDefault checkpointRestart true
/carpet setDefault checkpointReplaceStop true
/checkpointRestart vanillaStop
```

直接用 `/carpet checkpointReplaceStop false` 可让此后发出的普通 `stop` 回到原版流程。已经排队的停服按收到命令时的决定执行。

使用 MCDReforged 管理服务端时，把配套插件放入 MCDR 的 `plugins/`。用原来的 `!!MCDR server stop`、`!!MCDR server restart` 和 `!!MCDR server stop_exit` 发起操作。 [配套插件](../mcdr/roe_checkpoint_stop.py) · [启用规则、MCDR 版本和故障处理](checkpoint-restart.md#让普通停服使用检查点)

## Peek 容器提示兼容

`peekCompatibility` 默认关闭。开启后，Minecraft Java 26.3 服务端按 Peek 的区块追踪方式同步放置后的潜影盒与饰纹陶罐。客户端的陶罐提示由 `config/peek/peek.properties` 中的 `show_decorated_pot_hint` 控制。物品栏内的提示沿用 Peek 客户端自身功能。 [Peek 配置](https://modrepo.de/minecraft/peek/wiki/configuration)

```text
/carpet peekCompatibility true
/carpet peekCompatibility false
/carpet setDefault peekCompatibility true
/carpet removeDefault peekCompatibility
```

潜影盒数据随首次区块同步发送。容器状态变化时，服务端通过原版方块实体包向追踪该区块的玩家推送更新。陶罐首次数据由 Minecraft 提供，放入物品等内容变更会触发更新。所有追踪该区块的玩家均可接收这些包，包括普通客户端。

热切会影响之后的区块同步和容器事件。玩家已经追踪的静态容器会在下次变动或重新加载区块时收到对应数据。规则关闭后，客户端已收到的数据可保留至区块卸载。服务端已安装原版 Peek 时，由原版 Peek 负责同步。

## macOS 报告硬件预热

`asyncMacSystemReportHardware` 默认关闭，仅在 macOS 专用服务端生效。开启时后台采集显卡和物理内存信息。快照就绪后，Minecraft 报告按原有格式写入这两组数据。JVM 内存、虚拟内存与交换空间、磁盘余量和进程指标仍在生成报告时读取。

```text
/carpet asyncMacSystemReportHardware true
/carpet asyncMacSystemReportHardware false
/carpet setDefault asyncMacSystemReportHardware true
/carpet removeDefault asyncMacSystemReportHardware
```

采集期间或采集失败时，报告沿用原版读取路径，因此仍可能等待 macOS 的硬件探测。关闭规则后，之后的报告恢复原版读取。重新开启时会复用本次 JVM 已采集成功的快照，未采到则再尝试一次。开服默认值在 Carpet 加载世界配置后生效。

同时安装 Antideath 时，使用这条规则需关闭它的 `disableSystemReportRecordHardware`。

## 村民交易模式

`villagerTradeOnly` 默认关闭。规则开启后，权限等级 2 或以上的管理员可以执行和补全 `/villagerTradeOnly`，在线玩家的命令列表会随开关刷新。

```text
/carpet villagerTradeOnly true
/villagerTradeOnly add minecraft:gold_block
/villagerTradeOnly list
/villagerTradeOnly remove minecraft:gold_block
/carpet villagerTradeOnly false
```

用 `/carpet setDefault villagerTradeOnly true` 设为开服时启用。登记表默认空白，适用于同一存档的所有维度，并随世界保存。关规则后村民恢复完整 AI，重新开启时沿用已登记方块。

服务端按村民所在方块格正下方一格的方块 ID 判断。命中后，先用原版逻辑停止已经运行的行为，随后跳过感知、寻路、睡觉和繁殖等 Brain 更新。已经睡下的村民由原版逻辑自然醒来，醒着时再进入交易模式。重力、推挤、交易窗口和成交继续沿用原版。关规则或离开登记方块后，在下一次 AI 更新恢复完整行为。

成年在职村民每 20 游戏刻按 FGA 26.3 的工作日程和原版每日限额检查补货。正常进入工作时段依赖村民已经记住工作站。补货检查沿用 FGA 的口径，可以在远离工作站时执行。 [FGA 26.3 补货实现](https://github.com/halfkite/Carpet-FGA-Addition/blob/b7449056ab5bf9cc42f130884b91cc10e0fe8055/src/main/java/carpet/fga/VillagerTradeOnlyManager.java#L250-L279)

`add` 补全已安装的方块，`remove` 补全已登记的 ID，也可移除此前安装过的模组方块。

登记方块应铺在交易区。铁傀儡农场、繁殖机和依赖走动或睡觉的机器应让村民站在名单之外的方块上，以便始终运行原版 AI。

## Command-GUI 服务端功能

两条规则均默认关闭。启用需要服务端安装 Minecraft 26.3 对应的 Fabric API。客户端继续使用 26.3 版 Command-GUI。在线开关后，重新打开对应面板即可。

```text
/carpet commandGuiInventorySync true
/carpet commandGuiInventorySync false
/carpet commandGuiRuleCatalog true
/carpet commandGuiRuleCatalog false
```

`commandGuiInventorySync` 提供已确认假人的在线和离线库存同步、取货召集和 `/inventorysync` 管理命令。查看权限沿用服务端配置。全新配置默认允许普通玩家查看。取货使用发起玩家已有的 Carpet 召唤、原版传送和已安装 Org 的批量召回权限。有类型取货协议的客户端会收到取货黑名单，名单按区分大小写的完整游戏 ID 生效。聊天中的原生指令仍由各自的权限和规则控制。

服务开启后即开始预热库存，即使当时没有玩家在线。首次扫描完成后，当前名册内的库存可立即用于后续订阅，实际变化继续按现有同步设置增量发送。名册或访问配置变更后会重新建立基线。取货触发的刷新会核对名册内的在线库存和离线存档。离线文件戳未变化时复用已有结果，新增、变动或删除的存档会更新索引，再返回完整库存。手动强刷会重新读取离线存档，取货前会再次核实选中的假人。

每刻最多结算 32 份离线结果。`offlineApplyPerTick` 限制其中实际写入或移除索引的结果数量，默认 2。未变化的结果和无需移除索引的缺失文件只占用总额度。磁盘工作线程继续负责读取和解压，主线程按完成顺序应用结果。

管理员可用 `/inventorysync status` 检查首次扫描及请求状态。`baselineReady` 表示已有完整基线，`scanForced` 区分正在进行的强制读取，`scanTotal` 和 `scanRemaining` 显示扫描总数与剩余项，`fastSubscribes` 统计直接使用已有基线的订阅，`lastFirstPartMs` 和 `lastResponseMs` 分别记录最近请求开始发包和发送结束的耗时。

```text
/inventorysync status
/inventorysync reload
/inventorysync trust <UUID> <假人游戏ID>
/inventorysync untrust <UUID>
/inventorysync blacklist list
/inventorysync blacklist add Stockroom_7
/inventorysync blacklist remove Stockroom_7
```

`commandGuiRuleCatalog` 为有权限的玩家提供规则的当前值、内置默认值和世界已保存的开服值。规则面板的修改仍经原版 Carpet 权限和 `/carpet` 指令处理。

从独立服务迁移时，停服换上新版 Carpet ROE。移出服务端的 `command-gui-inventory-sync` 和 `command-gui` JAR，按需启用对应规则。任一旧 JAR 仍在时，对应服务继续由它负责，Carpet ROE 会告知冲突。沿用以下数据文件。

- `config/command-gui-inventory-sync.json` 保存查看权限、扫描预算与导入账户。
- `config/command-gui-inventory-sync-supply-blacklist.json` 保存取货黑名单。
- `world/command-gui-inventory-sync/known-bots.json` 保存世界的可信假人名册。该文件随世界进入 Prime Backup，库存规则关闭时也可捕获。 格式特殊的历史游戏 ID 会保留在名册中，其余符合当前格式的假人可以照常参与库存同步和取货。
