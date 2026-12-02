# Carpet ROE Addition

为 Minecraft Java 26.3 专用服务端提供七条 Carpet 规则，涵盖方块实体更新、区块加载、假人、计划重启和 Peek 容器提示。

## 安装与使用

使用 Fabric Loader 0.20.1 或更高版本、Java 25 和 Carpet 26.3。把发行 JAR 和 Carpet 放进服务端 `mods/`。客户端无需安装本模组。

| 规则 | 用途 | 额外依赖 |
| --- | --- | --- |
| [`fastBlockEntityTickerRemoval`](#方块实体更新项移除优化) | 减少清理失效方块实体更新项时的数组搬运 | 无 |
| [`persistentAmsNoteBlockTickets`](#保存-ams-音符盒加载票) | 随世界保存 AMS 音符盒加载票 | Carpet AMS Addition |
| [`excludeFakePlayersFromPlayerLimit`](#假人不占玩家名额) | 登录人数上限只计入真人 | 无 |
| [`commandRealPlayer`](#离线物品栏会话) | 访问指定离线玩家的物品栏和末影箱 | Gugle Carpet Addition |
| [`checkpointRestart`](#检查点重启) | 在计划关服后恢复支持的机器运行状态 | 恢复普通假人时需要 Gugle Carpet Addition |
| [`checkpointReplaceStop`](#让普通停服使用检查点) | 让原版 `stop` 使用检查点，保存失败时继续运行 | `checkpointRestart`，MCDR 内置停服命令可用配套插件 |
| [`peekCompatibility`](#peek-容器提示兼容) | 同步玩家当前瞄准的潜影盒提示和饰纹陶罐内容 | 客户端安装 Peek |

七条规则均默认关闭。用 `/carpet list ROE` 查看规则。直接修改规则只影响本次运行，`setDefault` 写入当前世界的 `carpet.conf`，`removeDefault` 移除持久设置并恢复规则默认值。下面以方块实体优化为例。

```text
/carpet fastBlockEntityTickerRemoval
/carpet fastBlockEntityTickerRemoval true
/carpet fastBlockEntityTickerRemoval false
/carpet setDefault fastBlockEntityTickerRemoval true
/carpet removeDefault fastBlockEntityTickerRemoval
```

### 方块实体更新项移除优化

`fastBlockEntityTickerRemoval` 的开关在下一次世界更新前生效。若从使用独立配置的 0.1.0 升级，请用 `/carpet setDefault fastBlockEntityTickerRemoval true` 迁移原来的开启设置。

### 保存 AMS 音符盒加载票

`persistentAmsNoteBlockTickets` 默认关闭，适用于 Carpet AMS Addition 的音符盒区块加载器，包括音符盒上方放骨块的配置。使用原版区块票据存档保留加载区块、等级和剩余游戏刻。开服后原红石时钟接着续票，停止续票时按原时长到期。

```text
/carpet persistentAmsNoteBlockTickets true
/carpet persistentAmsNoteBlockTickets false
/carpet setDefault persistentAmsNoteBlockTickets true
/carpet removeDefault persistentAmsNoteBlockTickets
```

普通开关立即影响下一次保存。打开时，已生效的音符盒加载票也会写入存档。关闭时，当前加载票按原时长继续计时，而下一次保存会按 AMS 自身的持久化设置写入。

要在备份还原后恢复 AMS 加载票，请在备份前用 `setDefault` 开启，并确保备份包含保存后的世界、`carpet.conf` 和各维度的 `chunk_tickets.dat`。使用 Prime Backup 时，核对所用配置会先执行 `save-all flush` 并备份整个世界目录。旧备份中未保存的票需要在还原后重新触发。

### 假人不占玩家名额

`excludeFakePlayersFromPlayerLimit` 默认关闭。开启后，登录时按真人数量比较 `server.properties` 的 `max-players`。Carpet 的 `/player <名字> spawn` 和 `/player <名字> shadow` 产生的假人都不占名额。规则热切后立即用于后续登录检查。

```text
/carpet excludeFakePlayersFromPlayerLimit true
/carpet excludeFakePlayersFromPlayerLimit false
/carpet setDefault excludeFakePlayersFromPlayerLimit true
/carpet removeDefault excludeFakePlayersFromPlayerLimit
```

### 离线物品栏会话

`commandRealPlayer` 默认关闭，可选 `false`、`true`、`ops`、`0`、`1`、`2`、`3`、`4`。召唤、右键访问、物品操作和收回使用同一套 Carpet 命令权限。`true` 和 `0` 允许普通玩家操作。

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

### 检查点重启

`checkpointRestart` 是可热切换的实验性规则。拥有原版停服权限的管理员可以在完整游戏刻结束时写入检查点并正常关服。

```text
/carpet setDefault checkpointRestart true
/checkpointRestart check
/checkpointRestart stop
```

`check` 只读汇总当前停服阻塞和计划刻容量下限。游戏内按顺序提示停服排队、写入结果，并在失败时给出可操作的原因。实际停服会保存并读回检查点，核对检查点与世界的同次保存批次。有在线普通假人时，还需先用 `/carpet setDefault fakePlayerResident true` 持久开启 GCA 驻留。从同一存档启动后，模拟保持暂停，区块和常驻假人就绪后自动继续。恢复期间用控制台的 `checkpointRestart status` 查看等待项。 [检查点操作手册和故障处理](docs/checkpoint-restart.md)

### 让普通停服使用检查点

同时开启 `checkpointRestart` 和 `checkpointReplaceStop` 后，有原版停服权限的控制台、游戏管理员和 RCON 可以照常执行 `stop`。写入并校验检查点成功后服务端才退出。检查点拒绝时，服务端继续运行。用 `/checkpointRestart vanillaStop` 可以显式执行一次普通停服。

使用 MCDReforged 管理服务端时，将 [配套插件](mcdr/roe_checkpoint_stop.py) 放入 MCDR 的 `plugins/`。用原来的 `!!MCDR server stop`、`!!MCDR server restart` 和 `!!MCDR server stop_exit` 发起操作。 [启用规则、MCDR 版本和故障处理](docs/checkpoint-restart.md#让普通停服使用检查点)

### Peek 容器提示兼容

`peekCompatibility` 默认关闭。开启后，在 Minecraft Java 26.3 专用服务端为 Fabric Peek 客户端更新放置后的潜影盒盒盖和饰纹陶罐提示。饰纹陶罐需要在客户端的 `config/peek/peek.properties` 中开启 `show_decorated_pot_hint`。原版会在区块初始同步时发送陶罐内容，本规则补发瞄准期间的内容变化。物品栏内的提示沿用 Peek 客户端自身功能。 [Peek 26.3 发行版本](https://modrinth.com/mod/peek/versions?g=26.3) · [Peek 配置](https://modrepo.de/minecraft/peek/wiki/configuration)

```text
/carpet peekCompatibility true
/carpet peekCompatibility false
/carpet setDefault peekCompatibility true
/carpet removeDefault peekCompatibility
```

同一连接可热切。服务端每五个玩家刻检查一次当前瞄准且已发送的区块内的目标，并按原版交互距离和 `mayInteract` 判定。潜影盒须能开盖并通过锁检查。饰纹陶罐限生存和创造模式。两种方块均跳过尚未展开的战利品表。若领地模组从其他入口限制互动，请先确认其权限能通过 `mayInteract` 或下文的 Servux 策略反映，再启用规则。

服务端安装 Servux 时，本规则同时要求其 `entity_data` provider 已启用，且该玩家通过该 provider 的权限检查。它沿用 Servux 已有的权限等级及权限后端覆盖（如 LuckPerms），不需要安装 Servux 客户端。无法读取已安装 Servux 的权限接口时，补发同步停用并记录服务端告警。Servux 权限适用于本规则补发的数据，陶罐的首次区块同步由原版管理。服务端仅安装 Carpet 和 Carpet ROE Addition 即可独立使用。装有原版 Peek 服务端时，本规则停用补发。

提示数据通过单玩家原版方块实体包发送。普通客户端也能照常加入，满足条件时会收到相同的数据。关闭规则后停止补发，已经收到的数据可能仍被客户端保留。清理潜影盒提示会等玩家退出当前容器界面，以免影响 Peek 客户端的菜单。

## 实现与兼容性

每个服务端维度在构造时安装一张支持热切换的活跃 ticker 列表。启用后，通过可移动间隙当场按位置删除当前条目。关闭后首次普通删除会按需整理间隙，再逐项搬运。切换只改算法开关，保持列表对象和条目顺序。方块实体 tick、pending 合并与存档沿用原版流程。

Whiteout 的 `mc117075` 会把即时删除变成延迟批量删除。要验证或使用原版的即时删除语义，须关闭该 Whiteout 选项。若构造时已经检测到其他模组提供的非 `ArrayList` 活跃列表，Carpet ROE Addition 会记录告警并沿用该列表。

## 构建与验证

使用 Java 25，在仓库根目录运行 Gradle Wrapper。

```powershell
.\gradlew.bat build verificationJar
```

Linux 或 macOS 用 `./gradlew` 替换 `.\gradlew.bat`。`build` 执行 `ArrayList` 差分测试，并在 `build/libs/` 生成 `carpet-roe-addition-<版本>+mc26.3.jar`。`verificationJar` 生成隔离服用的 `-verification.jar` 探针，部署时使用发行 JAR。可用 `-PcarpetJar=<路径>` 指定本地官方 Carpet JAR。

[仓库接手指南](AGENTS.md) · [隔离服复现方法](verification/README.md) · [逐版本验证记录](VERIFICATION.md)
