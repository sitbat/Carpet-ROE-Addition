# Carpet ROE Addition 验证记录

目标为 Minecraft Java 26.3 专用服务端，Fabric Loader 0.20.1、Java 25 和 Carpet 26.3。实机环境还装有 Fabric API 0.165.2+26.3、Lithium 0.26.3、C2ME 0.4.2-alpha.0.116、ServerCore 1.5.20、Carpet TIS Addition 1.83.3。基线、关闭、开启与热切换组均从同一份隔离超平坦世界复制。详见 [运行方法](verification/README.md) 和 [性能与字节码数据](verification/PERFORMANCE.md)。

## 0.1.7 检查点重启

用同一份 Minecraft 26.3 隔离存档运行两次连续对照和两次检查点重启。夹具为单层自动破基岩机，启用 GCA 常驻假人。假人骑矿车，每刻尝试放置活塞，开机端由音符盒触发。

| 组别 | 关服时的机器状态 | 开机后第 264 刻 |
| --- | --- | --- |
| 两次连续对照 | 持续运行 | 6,280 块基岩剩余 6,270 块 |
| 第 37 刻检查点 | 19 个移动活塞、2 枚已点燃 TNT | 同样 10 个目标变为空气，方块状态摘要相同 |
| 第 168 刻检查点 | 73 个移动活塞、8 枚已点燃 TNT | 同样 10 个目标变为空气，方块状态摘要相同 |

- 第 37 刻关服后，恢复后的前 20 刻与对照组的方块状态、移动活塞、计划刻计数、矿车位置与速度、假人动作状态和 TNT 引信相符。独立对照启动的 TNT 随机方向和实体 UUID 会变化。
- 在同时启用 C2ME 0.4.2-alpha.0.116、Lithium 0.26.3 和 Carpet TIS Addition 1.83.1 的另一份隔离存档中，重新执行第 37 刻关服。该场景包含 Lithium 休眠的方块实体更新项。恢复后的前 20 刻和第 264 刻的结果同样匹配。
- 跨两个区块的同刻同优先级中继器与水计划刻，重启前后的实际派发顺序一致。手工损坏检查点后，开服保持冻结，普通停服保留该文件。下次开服显式 `cancel` 后恢复计数。
- 第 168 刻关服后，将含检查点的完整世界复制到另一台隔离服。逐文件核对哈希后启动，副本自动恢复，到第 264 刻破除相同的 10 块基岩。原备份继续保留。
- 同时启用 C2ME 0.4.2-alpha.0.116、Lithium 0.26.3 和 Carpet AMS Addition v26.4-beta.3，真实骨块音符盒加载器在无玩家、无原版强加载的区块中通过检查点关服和恢复，继续运行至少 1,200 游戏刻。
- 独立 TNT 夹具中，重启后的首个模拟刻由原版巡逻队和幻翼生成逻辑额外消耗了随机数。TNT 的动作和爆炸时刻匹配，爆炸后的方块分布出现差异。上述运行对照覆盖第一层红石机器，整机五层和所有随机行为仍需各自验证。

### 破基岩机微时序验收标准

1. 用实际破基岩机的第一层做对照。从同一份起始存档复制连续运行组和检查点重启组，保持模组配置和输入一致。分别在开机后第 37 刻和第 168 刻执行检查点关服。每次从关服前的状态开始对齐，连续比较恢复后的每个游戏刻，直到开机后第 264 刻。
2. 在事件实际发生时记录游戏刻、刻内序号、事件位置或对象和关键状态。覆盖机器相关的邻居更新、活塞事件的入队与执行、移动活塞推进、方块和流体计划刻的派发、矿车移动、假人使用动作，以及 TNT 点燃和爆炸。对照组和重启组使用同一套探针。
3. 通过条件是每个游戏刻内的事件数量、顺序和影响机器运行的关键状态一致，且第 264 刻破除的基岩位置和测试区域方块状态一致。比较时可排除墙钟时间等日志元数据。发现差异时记录第一处差异的游戏刻、刻内序号、位置或对象，以及两组事件的内容。

**当前状态为待验收。** 已有实机证据覆盖第 37 刻关服后 20 个游戏刻的末尾状态，以及两个关服点在第 264 刻的运行结果。独立夹具已验证部分事件的派发顺序。实机从恢复首刻到第 264 刻的完整有序事件记录仍待采集和比对。

## 0.1.6 下线命令验证

隔离服通过 `/realplayer <玩家名> kill` 关闭正在打开的 GCA 界面、保存物品并收回假人。存档被外部修改时拒绝收回，目标为已登录的真人时拒绝执行。兼容别名 `despawn` 也通过了保存和收回验证。

## 0.1.5 离线物品栏会话验证

使用本地 TCP 客户端和 Carpet、Gugle Carpet Addition、Carpet AMS Addition、Carpet TIS Addition、Carpet Org Addition 做隔离测试。测试档案由隔离服提供，模拟官方 UUID 与名称对应关系，未查询真实账号。

- 启用假人前缀和两个离线 UUID 规则后，普通假人正常使用前缀和离线 UUID。物品栏会话使用档案指定的 UUID，并在命令来源的主世界坐标和朝向生成。
- 缺少正版档案、缺少玩家存档和重复 UUID 都被拒绝。以 `ops` 启用时，普通玩家无法点开背包或末影箱，管理员可通过 GCA 界面转移物品。假人的 GCA 动作按钮和普通 `/player` 控制被拦截，热撤销权限会关闭已打开的界面。
- 自动存档和手动收回后，对比玩家 NBT，存档只发生物品变更。存档时光标上的物品正确进入操作者背包，两份存档合计保留一份。真人登录会关闭正在查看的界面并结束假人会话，真人使用最新物品和原来的下界坐标及朝向。
- 临时会话不会写入 GCA 常驻或假人列表，普通假人继续正常保存。损坏的主存档、无法解码的物品及会话期间被外部替换的存档均保留原文件。
- 假人名额规则及 AMS 加载票的热切、重启和回档验证重新通过。

## 0.1.4 假人名额验证

在 `max-players=2` 的 26.3 隔离服上，用两个 Carpet `/player <名字> spawn` 假人和本地 TCP 客户端测试实际进服。

- 对照组和规则默认关闭组均拒绝真人进服。热开启后，两名真人和两名假人同时在线，第三名真人收到原版满员提示。
- 将一名真人设为 `shadow` 后释放一个名额。补位的真人离线后，原账号可以重连接管自己的 shadow，重新计入真人名额。
- 热关闭时，已在线的真人继续运行。开启和关闭均立即影响后续登录。`setDefault` 将启用状态写入 `world/carpet.conf`。
- 重新通过了 0.1.3 规则的热切、正常重启和备份回档隔离服测试。

## 0.1.3 AMS 音符盒加载票验证

隔离服使用 Carpet AMS Addition v26.4-beta.3。音符盒上方一格放骨块，加载范围为 3×3，时长为 300 游戏刻。撤销搭建时的 `forceload` 后，用装置所在区块的计分器验证其是否继续 tick。

- 热开启后立即执行 `save-all flush`，已存在的音符盒票写入原版 `chunk_tickets.dat`，记录剩余 297 刻。热关闭再保存，票从该文件移除，原票继续运行直到超时。
- 采用 Prime Backup 的 `save-off`、`save-all flush` 和 `save-on` 顺序，随后用 Prime Backup v1.14.0 创建备份并恢复到关闭了时钟的世界。恢复后的票据存档和 `carpet.conf` 与备份时一致。隔离服开机后全程无人上线，无强制加载，计分器在 1,280 刻内从 1,145 增至 2,427，超过四次原票时长，音符盒仍在续票。
- 运行中的装置只执行正常 `stop` 再重启，区块继续运行超过 680 刻。将同一备份里的规则设为关闭再开服，旧票未加载区块，随后保存清掉了对应记录。
- 未安装 AMS 时，原版强制加载照常保存和恢复。AMS v26.3.1 自带的音符盒票持久化在 ROE 规则关闭时仍然有效。

## 0.1.2 中文菜单验证

隔离服在默认 `en_us` 和切换到 `zh_cn` 后，均通过 `/carpet list ROE` 验证中文名称，并在规则详情看到中文说明和 `[ROE]` 分类。两种语言下都验证了双向热切换。`Level.tickBlockEntities()` 的规范化字节码与基线一致。 [控制台记录](verification/evidence/native-0.1.2.log)

## 0.1.1 原生 Carpet 命令验证

隔离服确认 `/carpet` 显示 `[ROE]`，`/carpet list ROE` 列出该规则，默认关闭。原生命令运行中双向切换成功，`setDefault` 写入 `world/carpet.conf`，重启后仍读取为 `true`。与无 ROE 基线相比，五次热切换组和启动即开启组的 130 刻快照及 294 条有序事件均完全一致，`Level.tickBlockEntities()` 的规范化字节码也一致。 [控制台与对照摘要](verification/evidence/native-0.1.1.log)

下文保留 0.1.0 的完整逐刻与性能验证记录。两版使用相同的活跃 ticker 列表实现。

## 列表差分与模组接口

- Java 25 `ArrayList` 对照通过。64,000 次带固定种子的随机操作外，还覆盖真实 tick 流程的模型、同刻读取、相同引用的多个位置、重新绑定、冻结清理、pending 下刻合并、异常前已提交的删除、现存迭代器、批量操作和热切换。TIS 使用的 `Collections.reverse` 和定种子的 `Collections.shuffle` 均纳入对照。
- 已检索官方 26.3 服务端 JAR 的字段引用。原版 `Level` 按 `List` 添加、合并、遍历并即时删除，`ServerLevel` 用大小和遍历输出诊断。Lithium 对 ticker 的相关注入针对区块侧 Map、区块判定和休眠过滤。C2ME 对区块判定和注册时机的相关路径使用主线程完成晋升。ServerCore 统计以 `Iterable` 读活跃列表，TIS 用 `List` 做有序流遍历与重排。 [Minecraft 26.3 发布 JAR](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-3) [Lithium](https://github.com/CaffeineMC/lithium/blob/mc26.3-0.26.3/common/src/main/java/net/caffeinemc/mods/lithium/mixin/world/block_entity_ticking/chunk_tickable/LevelMixin.java) [C2ME](https://github.com/RelativityMC/C2ME-fabric/blob/9ce74c82/c2me-rewrites-chunk-system/src/main/java/com/ishland/c2me/rewrites/chunksystem/common/statuses/ServerAccessible.java) [ServerCore](https://github.com/Wesley1808/ServerCore/blob/2a51347352a083578e29cbce782d481958d8c046/common/src/main/java/me/wesley1808/servercore/common/utils/statistics/Statistics.java) [TIS Addition](https://github.com/TISUnion/Carpet-TIS-Addition/blob/v1.83.3/src/main/java/carpettisaddition/commands/manipulate/container/controller/AbstractEntityListController.java)
- 用 Mixin 导出并比较变换后的 `Level.class`。排除常量池索引和 Mixin 自动编号后，`tickBlockEntities()` 的指令、分支目标和符号调用与同模组栈的无 ROE 基线一致。导出的构造器在服务端安装了 `BlockEntityTickerList`。

## 逐刻对照与数据边界

隔离服探针逐刻记录 B36 坐标、移动方向、完成度、携带方块、实际活塞 tick、`handleNeighborChanged` 调用顺序、区域内方块状态摘要，以及 TNT 的点燃、位置、速度、引信和爆炸。比较脚本排除墙钟与计时值，直接比较每刻快照和有序事件。探针对点燃和爆炸入口固定随机种子以复现相同输入。生产 JAR 的列表与生命周期代码不调用游戏随机源。

| 场景 | 每组快照 | 每组有序事件 | 结果 |
| --- | ---: | ---: | --- |
| 活塞推进、回拉、冻结与 TNT | 130 | 294 | 两次基线、关闭、开启和热切换组一致 |
| 实际 TNT 复制装置 | 245 | 1,550 | 同五组一致，每组两次点燃、两次爆炸，结束时源 TNT 保留 |
| 活动状态保存前 | 32 | 151 | 基线、开启和热切换组一致，结束时有两个 B36 和一枚已点燃 TNT |
| 正常保存并重启后 | 125 | 100 | 同三组一致，B36 从读档状态继续落地，已点燃 TNT 继续倒计时并爆炸 |

热切换组在活跃列表非空且 pending 含有条目的刻检查了两个列表的数据。两张列表的对象引用、各位置 ticker 引用和已有迭代器均与切换前一致。普通夹具还在冻结期间切换。`setDefault` 独立验证写入 `carpet-roe.conf`，保存后重启仍显示 `true`。原始快照、有序事件及热切换与持久化的关键日志见 [验证数据](verification/evidence)。[TNT 复制夹具原型](https://juxmc.ru/wiki/redstone/tnt-duper/)

## 本地性能

同一 Fabric 模组栈中，普通场景的三组均约 0.019 MSPT。每刻删除 8,192 个合成 ticker 的场景中，规则开启后平均从 0.8779 降至 0.0743 MSPT，P95 从 0.9341 降至 0.1086 ms。独立 Java 模型、JFR 抽样和 GC 窗口详见 [性能记录](verification/PERFORMANCE.md)。

## 仍待验证

本地夹具验证覆盖活塞推进与回拉、邻居通知、TNT 复制及爆炸，以及活动 B36 和 TNT 的保存重启。实际世吞运行和折返的逐刻验收、Apple M6 上的负载性能仍待验证。
