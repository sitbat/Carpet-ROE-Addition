# Carpet ROE Addition

为 Minecraft Java 26.3 专用服务端提供 Carpet 规则，包括方块实体更新项移除优化、AMS 音符盒加载票持久化、真人登录名额、离线物品栏会话和检查点重启。

## 安装与使用

需要 Fabric Loader 0.20.1、Java 25 和 Carpet 26.3。把发行 JAR 和 Carpet 放进服务端 `mods/`。客户端无需安装本模组。

**方块实体更新项移除优化**（`fastBlockEntityTickerRemoval`）默认关闭，可在原生 `/carpet` 的 `[ROE]` 分类查看。开关在下一次世界更新前生效。

```text
/carpet list ROE
/carpet fastBlockEntityTickerRemoval
/carpet fastBlockEntityTickerRemoval true
/carpet fastBlockEntityTickerRemoval false
/carpet setDefault fastBlockEntityTickerRemoval true
/carpet removeDefault fastBlockEntityTickerRemoval
```

普通切换仅影响本次运行。`setDefault` 将设置写入 Carpet 原生配置 `<world>/carpet.conf`，`removeDefault` 恢复默认关闭。若此前通过 0.1.0 的独立配置持久开启，请在升级后执行 `/carpet setDefault fastBlockEntityTickerRemoval true`。

### 保存 AMS 音符盒加载票

`persistentAmsNoteBlockTickets` 默认关闭，适用于 Carpet AMS Addition 的音符盒区块加载器，包括音符盒上方放骨块的配置。使用原版区块票据存档保留加载区块、等级和剩余游戏刻。开服后原红石时钟接着续票，停止续票时按原时长到期。

```text
/carpet persistentAmsNoteBlockTickets true
/carpet persistentAmsNoteBlockTickets false
/carpet setDefault persistentAmsNoteBlockTickets true
/carpet removeDefault persistentAmsNoteBlockTickets
```

普通开关立即影响下一次保存。打开时，已生效的音符盒加载票也会写入存档。关闭时，当前加载票按原时长继续计时，而下一次保存会按 AMS 自身的持久化设置写入。

要让重启和回档自动恢复，请在备份之前用 `setDefault` 开启。Prime Backup 执行 `save-all flush` 后备份整个 `world`，回档会一起还原 Carpet 设置和各维度的 `chunk_tickets.dat`。补丁安装前的备份缺少由本规则补存的加载票，需要在回档后重新触发。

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

账号名通过官方档案服务解析，目标需要有对应正版 UUID 的本服玩家存档。假人在执行命令的坐标和维度生成。真人在线或正在进入服务器时，召唤会被拒绝。

取物需要安装 Gugle Carpet Addition 并启用 `openFakePlayerInventory`。`openFakePlayerEnderChest` 控制潜行右键时打开末影箱。专用会话可以拿放物品、装备及末影箱内容，GCA 面板的动作按钮被禁用。

自动存档和会话结束只将物品变更合并回目标存档。真人登录时，服务器先回收假人并保存物品，再从真人原来的下线维度、坐标和朝向进服。存档写入异常会记到服务端日志并阻止此次交接。

### 检查点重启

`checkpointRestart` 默认关闭，可通过 Carpet 热切换。拥有原版停服权限的管理员可以在完整游戏刻结束时冻结模拟、写入检查点并正常关服。

```text
/carpet setDefault checkpointRestart true
/checkpointRestart stop
```

随后从同一存档目录启动服务端。恢复期间主线程继续处理区块和常驻假人加载，游戏模拟及假人动作保持暂停。检查点随世界存档保存，包含待执行的方块事件、活动区块内的计划方块刻和流体刻、移动活塞进度、实体和方块实体的运行顺序、世界随机状态及假人动作状态。区块和假人全部就绪后自动继续。临时加载票在恢复后提供约 200 刻的过渡时间，持续运行仍由常驻假人、持久化加载器或原版强加载提供加载范围。

检查点保留幻翼、巡逻队和猫的原版生成计时，避免开服时提前尝试生成并额外消耗世界随机数。

在线的普通假人需要用 `/carpet setDefault fakePlayerResident true` 为世界持久开启 Gugle Carpet Addition 的驻留功能。检查点停服前会核对开服默认值和保存后的 GCA 驻留名单。检查点支持徒步和单独乘坐矿车的假人，保留 Carpet 操作进度、挖掘目标和进度、持续使用物品、原版物品冷却以及假人的随机状态。GCA 尚待执行的自动换工具会在恢复后继续处理，背包和潜影盒补货随物品栏状态恢复。

Carpet ORG Addition 1.46.0 的物品分类动作可以续跑。运行其他 ORG 动作、睡眠、已抛出钓鱼钩、查看容器或处于暂不支持的乘客关系时，检查点停服会报出假人和原因，服务器继续运行。`/realplayer` 临时物品栏会话按正常停服流程收回。

等待恢复时，可用 `/checkpointRestart status` 查看尚未就绪的依赖。等待超过 60 秒会记录一次警告，之后每秒继续检查，依赖就绪即自动恢复。已准备好的恢复任务可用 `/checkpointRestart retry` 立即重新检查。管理员可用 `/checkpointRestart cancel` 丢弃这次检查点并恢复普通模拟。回档续跑需要把这次检查点和同次关服产生的世界存档一起备份。普通 `stop` 仍走原版保存流程，进程异常退出后的恢复范围取决于最后一次成功写入的世界存档。其他模组仅保存在内存里的自定义状态需要各自提供跨进程恢复。

破基岩机在每个游戏刻内的事件顺序纳入检查点重启验收。 [微时序验收标准](VERIFICATION.md#破基岩机微时序验收标准)

## 实现与兼容性

每个服务端维度在构造时安装一张支持热切换的活跃 ticker 列表。启用后，通过可移动间隙当场按位置删除当前条目。关闭后首次普通删除会按需整理间隙，再逐项搬运。切换只改算法开关，保持列表对象和条目顺序。方块实体 tick、pending 合并与存档沿用原版流程。

Whiteout 的 `mc117075` 会把即时删除变成延迟批量删除。要验证或使用原版的即时删除语义，须关闭该 Whiteout 选项。若构造时已经检测到其他模组提供的非 `ArrayList` 活跃列表，Carpet ROE Addition 会记录告警并沿用该列表。

## 构建与验证

使用 Java 25。

```powershell
.\gradlew.bat build
.\gradlew.bat modelBenchmark --args="8192 1000"
.\gradlew.bat verificationJar
```

Linux 或 macOS 用 `./gradlew` 替换 `.\gradlew.bat`。`build` 执行 `ArrayList` 差分测试并产出 `build/libs/carpet-roe-addition-0.1.10+mc26.3.jar`。若使用本地的官方 Carpet 26.3 JAR，可传入 `-PcarpetJar=<路径>`。`verificationJar` 产出专用于隔离实机的探针 JAR，部署时只需发行 JAR。

隔离 Fabric 对照覆盖活塞与 B36、TNT 复制、热切换、保存重启和世吞检查点。Apple M6 上的负载性能仍待验证。 [验证记录](VERIFICATION.md) · [隔离服复现方法](verification/README.md)
