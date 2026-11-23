# Carpet ROE Addition

适用于 Minecraft Java 26.3 专用服务端，依赖 Fabric Loader 0.20.1、Java 25 和 Carpet 26.3。把发行 JAR 和 Carpet 放进服务端 `mods/`。客户端无需安装本模组。

## 规则

**方块实体更新项移除优化**（`fastBlockEntityTickerRemoval`）位于原生 `/carpet` 的 `[ROE]` 分类，默认关闭。规则名称和说明以中文显示，命令使用原规则名。设置会在下一次世界更新前生效。

```text
/carpet list ROE
/carpet fastBlockEntityTickerRemoval
/carpet fastBlockEntityTickerRemoval true
/carpet fastBlockEntityTickerRemoval false
/carpet setDefault fastBlockEntityTickerRemoval true
/carpet removeDefault fastBlockEntityTickerRemoval
```

普通切换仅影响本次运行。`setDefault` 将设置写入 Carpet 原生配置 `<world>/carpet.conf`，`removeDefault` 恢复默认关闭。若此前通过 0.1.0 的独立配置持久开启，请在升级后执行 `/carpet setDefault fastBlockEntityTickerRemoval true`。

每个服务端维度在构造时安装同一张活跃列表。开关只改变后续删除使用的算法，列表对象、引用顺序、重复项、已有迭代器和 pending 均沿用原值。启用后通过单个可移动间隙当场移除当前条目。关闭后首次普通删除按需整理间隙，再逐项搬运。存档仍由原版的区块和实体序列化流程负责。除了构造阶段的活跃列表安装，本模组不注入 `Level.tickBlockEntities()`。

Whiteout 的 `mc117075` 会把即时删除变成延迟批量删除。要验证或使用原版的即时删除语义，须关闭该 Whiteout 选项。若构造时已经检测到其他模组提供的非 `ArrayList` 活跃列表，Carpet ROE Addition 会记录告警并沿用该列表。

## 构建和测试

使用 Java 25。

```powershell
.\gradlew.bat build
.\gradlew.bat modelBenchmark --args="8192 1000"
.\gradlew.bat verificationJar
```

Linux 或 macOS 用 `./gradlew` 替换 `.\gradlew.bat`。`build` 执行 `ArrayList` 差分测试并产出 `build/libs/carpet-roe-addition-0.1.2+mc26.3.jar`。若使用本地的官方 Carpet 26.3 JAR，可传入 `-PcarpetJar=<路径>`。`verificationJar` 产出专用于隔离实机的探针 JAR，部署时只需发行 JAR。

[验证记录](VERIFICATION.md) · [隔离服复现方法](verification/README.md)
