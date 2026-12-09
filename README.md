# Carpet ROE Addition

Minecraft Java 26.3 专用服务端的 Carpet 扩展，提供方块实体优化、AMS 区块加载票保存、假人管理、检查点和 Peek 容器提示。

> [!WARNING]
> 使用本模组可能导致服务端崩溃、世界损坏或存档数据丢失，也可能丢失机器运行状态和假人状态。
> 安装或升级前，请在独立位置保留一份可单独恢复的全量备份，包含完整世界和服务端配置。用副本演练开服、停服及回档。

## 安装

需要 Java 25、Fabric Loader 0.20.1 或更高版本，以及 Carpet 26.3。把 Carpet 和 Carpet ROE Addition 的发行 JAR 放进服务端 `mods/`。客户端无需安装 Carpet ROE Addition。各规则所需的可选依赖见规则手册。

## 规则索引

| 规则 | 用途 |
| --- | --- |
| [`fastBlockEntityTickerRemoval`](docs/rules.md#方块实体更新项移除优化) | 减少清理失效方块实体更新项时的数组搬运 |
| [`persistentAmsNoteBlockTickets`](docs/rules.md#保存-ams-音符盒加载票) | 随世界保存 AMS 音符盒加载票 |
| [`excludeFakePlayersFromPlayerLimit`](docs/rules.md#假人不占玩家名额) | 登录人数上限只计入真人 |
| [`commandRealPlayer`](docs/rules.md#离线物品栏会话) | 访问指定离线玩家的物品栏和末影箱 |
| [`checkpointRestart`](docs/rules.md#检查点重启) | 计划停服后恢复支持的机器和假人状态 |
| [`checkpointReplaceStop`](docs/rules.md#让普通停服使用检查点) | 让普通停服使用检查点 |
| [`peekCompatibility`](docs/rules.md#peek-容器提示兼容) | 随区块和容器变化同步潜影盒与饰纹陶罐提示 |
| [`asyncMacSystemReportHardware`](docs/rules.md#macos-报告硬件预热) | 为 macOS 服务端报告后台采集显卡和实体内存信息 |
| [`villagerTradeOnly`](docs/rules.md#村民交易模式) | 热切村民交易模式和触发方块管理命令 |
| [`commandGuiInventorySync`](docs/rules.md#command-gui-服务端功能) | 热切假人库存同步、取货和管理命令 |
| [`commandGuiRuleCatalog`](docs/rules.md#command-gui-服务端功能) | 向 Command-GUI 提供 Carpet 规则目录和开服默认值 |

## 手册

- [规则手册](docs/rules.md)
- [计划停服与检查点重启](docs/checkpoint-restart.md)
- [Prime Backup 备份与回档](docs/prime-backup-checkpoint.md)

## 构建与验证

在仓库根目录使用 Java 25 运行 `./gradlew build verificationJar`。Windows PowerShell 下使用 `.\gradlew.bat build verificationJar`。构建会运行 `ArrayList` 差分测试。发行 JAR 位于 `build/libs/`，带 `-verification` 后缀的是隔离服探针。可用 `-PcarpetJar=<路径>` 指定本地 Carpet JAR。

[仓库指南](AGENTS.md) · [隔离服复现方法](verification/README.md) · [验证记录](VERIFICATION.md)
