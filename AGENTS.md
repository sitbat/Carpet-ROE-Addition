# Carpet ROE Addition 仓库指南

这是 Minecraft Java 26.3 的服务端 Carpet 扩展。版本与构建依赖以 [gradle.properties](gradle.properties)、[build.gradle](build.gradle) 和 [Fabric 元数据](src/main/resources/fabric.mod.json) 为准。使用 Java 25 和仓库自带的 Gradle Wrapper。

## 从哪里改

| 改动 | 入口 |
| --- | --- |
| 新增规则、默认值或选项 | [CarpetRoeSettings.java](src/main/java/dev/roe/carpet/addition/CarpetRoeSettings.java) |
| 规则显示名称、说明、命令注册与生命周期 | [CarpetRoeAddition.java](src/main/java/dev/roe/carpet/addition/CarpetRoeAddition.java) |
| 方块实体更新列表 | [BlockEntityTickerList.java](src/main/java/dev/roe/carpet/addition/collection/BlockEntityTickerList.java)、[LevelMixin.java](src/main/java/dev/roe/carpet/addition/mixin/LevelMixin.java) |
| AMS 音符盒加载票 | [AmsNoteBlockTickets.java](src/main/java/dev/roe/carpet/addition/AmsNoteBlockTickets.java)、[TicketTypeMixin.java](src/main/java/dev/roe/carpet/addition/mixin/TicketTypeMixin.java)、[TicketStorageMixin.java](src/main/java/dev/roe/carpet/addition/mixin/TicketStorageMixin.java) |
| 玩家名额与登录交接 | [PlayerListMixin.java](src/main/java/dev/roe/carpet/addition/mixin/PlayerListMixin.java) |
| 正版档案、离线物品栏和命令权限 | [realplayer 包](src/main/java/dev/roe/carpet/addition/realplayer) |
| 检查点写入、冷启动与区块或假人恢复 | [checkpoint 包](src/main/java/dev/roe/carpet/addition/checkpoint)、[CheckpointServerMixin.java](src/main/java/dev/roe/carpet/addition/mixin/CheckpointServerMixin.java) |
| Mixin 启用列表、发行包与探针入口 | [发行 Mixin 配置](src/main/resources/carpet-roe-addition.mixins.json)、[探针源码](src/verification) |

## 实现约束

- 新增规则时，一起核对规则名、默认值、`ROE` 分类、菜单文案和规则手册。用 Carpet 原生 `setDefault` 管理开服默认值。热切测试要覆盖开启、关闭及再次开启。
- 修改方块实体优化时，保留原版回调顺序、迭代删除位置和存档行为。涉及 Mixin 或可选模组时，用对应版本的 JAR 验证实际入口。
- AMS 加载票保存和检查点恢复是两套机制。改动检查点先检查完整游戏刻边界、恢复前冻结、保存被拒后的运行状态和已有标记能否读取。机器回归按同一游戏刻内的事件顺序比较。
- 离线物品栏会话用正版 UUID 查找存档，仅合并物品、装备和末影箱，保留真人下线位置。改动存档、权限或登录交接时，验证失败路径与正向流程。
- 公开文档和提交记录使用通用示例。测试在离线世界副本和回环监听的隔离服进行，提交前核对日志和夹具内的账号、主机、路径及存档内容是否适合分发。部署和操作线上服务遵循当前任务授权。

## 构建和验收

```text
./gradlew --version
./gradlew build verificationJar
```

Windows PowerShell 使用 `.\gradlew.bat`。确认 Gradle 使用 Java 25。已有本地 Carpet JAR 时可传入 `-PcarpetJar=<路径>`，离线构建同时需要已缓存的 Gradle 和构建依赖。常规 `build` 会运行 `differentialTest`。JAR 位于 `build/libs/`，服务端使用无 `-verification` 后缀的发行包。

- [README](README.md) 是项目入口。[规则手册](docs/rules.md) 面向服务器管理员，写规则用途、权限、命令与兼容条件。
- [检查点操作手册](docs/checkpoint-restart.md) 维护计划停服、开服等待和存档恢复流程。[Prime Backup 联动手册](docs/prime-backup-checkpoint.md) 维护在线捕获、独立备份组及两种回档模式。
- [隔离服复现方法](verification/README.md) 维护可运行的夹具命令。[验证记录](VERIFICATION.md) 保留版本、测试环境、结果与适用范围。

新增规则按规则分别验证和提交。推送按当前任务授权执行，完成后核对本地和远端提交。
