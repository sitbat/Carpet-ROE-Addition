# Carpet ROE Addition

为 Minecraft Java 26.3 专用服务端提供 ROE 的 Carpet 规则，包括方块实体更新项移除优化、AMS 音符盒加载票持久化和真人登录名额。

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

Linux 或 macOS 用 `./gradlew` 替换 `.\gradlew.bat`。`build` 执行 `ArrayList` 差分测试并产出 `build/libs/carpet-roe-addition-0.1.4+mc26.3.jar`。若使用本地的官方 Carpet 26.3 JAR，可传入 `-PcarpetJar=<路径>`。`verificationJar` 产出专用于隔离实机的探针 JAR，部署时只需发行 JAR。

隔离 Fabric 对照覆盖活塞与 B36、TNT 复制、热切换和保存重启。ROE 世吞存档逐刻对照和 Apple M6 性能仍待验证。 [验证记录](VERIFICATION.md) · [隔离服复现方法](verification/README.md)
