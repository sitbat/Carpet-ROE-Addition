# 性能与字节码验证

本页记录 0.1.0 的性能和字节码实验。当前版本的功能验收及运行方法分别见 [逐版本验证记录](../VERIFICATION.md) 和 [隔离服复现方法](README.md)。

实测使用 Windows、Ryzen 9 9950X3D、Zulu OpenJDK 25.0.3，Java 堆设为 `-Xms768m -Xmx2048m`，`-XX:ActiveProcessorCount=8`。六个实例分别从同一份本地超平坦世界复制启动，按基线、规则关闭、规则开启的顺序运行。服务端只监听本机回环接口，测试期间没有连接线上 ROE。

发行 JAR `carpet-roe-addition-0.1.0+mc26.3.jar` 的测试 SHA-256 为 `65065b4e0eb86f1a8f74af3730e56f85f68e8081ca9a55092143d5cf583eb5a9`。性能矩阵中的测试探针 JAR 固定为 `df74138be5045f876e79851054bf899ef65dd9a8df1d941404e8aaa3a3b06c08`，使用 `src/verification` 的 `normal` 和 `deletion` 场景。

| 组件 | 版本 |
| --- | --- |
| Minecraft Java / Fabric Loader | 26.3 / 0.20.1 |
| Fabric API | 0.165.2+26.3 |
| Carpet / Carpet TIS Addition | 26.3+v260915 / 1.83.3 |
| Lithium | 0.26.3+mc26.3 |
| C2ME | 0.4.2-alpha.0.116+26.3 |
| ServerCore | 1.5.20+26.3 |

## Fabric 服务端实测

通过原版 `tick sprint` 连续执行游戏刻，在每个游戏刻内计时。普通场景有 4,096 个持续回调的探针 ticker，预热 500 刻后测 5,000 刻。大量删除场景在同一组持续 ticker 后每刻追加 8,192 个已失效探针，预热 300 刻后测 2,400 刻。探针断言每刻完成 4,096 次持续回调。

| 场景 | 基线平均 / P95 MSPT | 规则关闭平均 / P95 MSPT | 规则开启平均 / P95 MSPT |
| --- | ---: | ---: | ---: |
| 普通 | 0.0191 / 0.0398 | 0.0187 / 0.0402 | 0.0184 / 0.0366 |
| 大量删除 | 0.8779 / 0.9341 | 0.8825 / 0.9415 | 0.0743 / 0.1086 |

基线未安装 Carpet ROE Addition，其他模组和探针与两组规则测试相同。规则关闭时安装同一列表类型并使用即时搬运。大量删除场景中，开启相对基线减少 0.8036 ms/tick，约 91.5%。普通场景的三组结果都在约 0.019 ms/tick，单组单次测量无法判断这些微小差距是否可复现。

## JFR 与 GC

按探针记录的首尾测量刻截取 JFR，启动、预热和关服不计入。表中分母是服务端主线程 `jdk.ExecutionSample` 数量，分子是带 `Level.tickBlockEntities` 的数量。

| 场景 | 基线 | 规则关闭 | 规则开启 |
| --- | ---: | ---: | ---: |
| 普通 ticker 栈 / 主线程 | 2 / 7 | 2 / 9 | 1 / 7 |
| 大量删除 ticker 栈 / 主线程 | 188 / 196 | 190 / 201 | 6 / 16 |
| GC 次数 / 暂停（两种场景均相同） | 0 / 0 ms | 0 / 0 ms | 0 / 0 ms |

大量删除基线显式采到两次 `ArrayList.fastRemove`，关闭规则采到一次自定义列表的 `removeAt`，开启时六个 ticker 栈中有五个采到间隙移动或 `removeAt`。基线和关闭组多数样本落在 `Level.tickBlockEntities` 的循环回跳位置。此 Windows HotSpot 录制未在测量窗口中显式采到 `System.arraycopy` 帧，无法从 JFR 单独给出数组复制帧降幅。开启组的测量窗口约 188 ms，样本量较小。六组 GC 暂停次数另与 JVM GC 日志核对，仅代表上述测量窗口。

## Java 搬运模型

独立模型使用 8,192 个活跃条目，每组预热 500 轮并测 1,000 轮。两种运行顺序使用相同的删除位置序列，访问顺序校验和一致。每轮搬运数仅统计已有引用的移动，不含追加、清空槽位和扩容。耗时为独立 Java 循环的微秒数。

| 场景 | 删除数/轮 | ArrayList → 间隙列表 搬运数/轮 | ArrayList → 间隙列表 平均耗时（μs，两种顺序） | 两者分配量 |
| --- | ---: | ---: | --- | ---: |
| 稳定 | 0 | 0 → 0 | 14.20–30.20 → 12.51–15.06 | 32 B/轮 |
| 稀疏删除 | 81 | 331,886 → 8,015 | 22.68–22.69 → 18.03–20.39 | 376 B/轮 |
| 密集删除 | 2,048 | 8,388,302 → 6,141 | 232.32–232.43 → 53.13–53.41 | 8,240 B/轮 |

把同样的计数方法应用到 Fabric 大量删除场景。预热后，探针每次都从尾部追加的 8,192 项中按出现位置删除。`ArrayList` 每刻搬运 `8,191 + … + 1 = 33,550,336` 个引用，间隙列表每刻最多因首次删除搬运 8,192 个引用。后续删除直接扩大间隙。这组数字来自探针顺序和算法推导。

## 变换后的 `Level`

对相同兼容模组组合、基线与开关状态的 Mixin 导出类执行 `javap`。归一化常量池下标和生成的 Mixin 处理器编号后，`Level.tickBlockEntities()` 的指令、分支位置及调用符号逐项一致。构造函数中的新注入先检查 `ServerLevel`，然后读取并安装活跃列表。`Iterator.remove()` 仍位于同一个 ticker 清理分支。

## Carpet 规则持久化

在 0.1.0 的同一隔离实例运行 `carpet-roe setDefault fastBlockEntityTickerRemoval true`，控制台确认写入默认值，`world/carpet-roe.conf` 包含 `fastBlockEntityTickerRemoval true`。重启后查询同名规则，控制台返回 `current value: true (modified value)`。0.1.1 起改用 Carpet 原生命令和 `carpet.conf`。

## 复测

先在项目根目录运行 `./gradlew verificationJar`，Windows 使用 `.\gradlew.bat verificationJar`。使用 [run_server.py](run_server.py) 将已配置好的 Fabric 26.3 服务端文件和指定的模组复制到一个新目录。为三组传入同一离线世界的路径 `--initial-world`，使用六个固定依赖版本以及同一个探针 JAR。基线省略发行 JAR，关闭组仅加入发行 JAR。原始 0.1.0 矩阵的开启组使用 `--rule carpet-roe.conf fastBlockEntityTickerRemoval true`。复测 0.1.1 或更新版本时，开启组改用 `--rule carpet.conf fastBlockEntityTickerRemoval true`，并记录实际测试的 JAR 和版本。

大量删除组附加参数如下。普通组将 `scenario`、`warmup`、`ticks` 改为 `normal`、`500`、`5000`。

```text
--java-arg=-Dcarpet.roe.verify.scenario=deletion
--java-arg=-Dcarpet.roe.verify.warmup=300
--java-arg=-Dcarpet.roe.verify.ticks=2400
--after-start "tick sprint 10000" "-"
--wait-for "ROE verification start"
--wait-for "ROE verification complete"
--jfr
```

用 `python verification/inspect_ticks.py <测试目录>/roe-verification.tsv` 计算平均、P95 和测量窗口。再将该窗口传给 `python verification/summarize_jfr.py <测试目录>/profile.jfr --start-ms <起始> --end-ms <结束>`。用 `python verification/compare_tick_bytecode.py <基线 Level.class> <各实验 Level.class>` 比较各目录下 `.mixin.out/class/net/minecraft/world/level/Level.class`。

这组服务端结果来自本地合成负载。世吞检查点的逐刻对照已单独记录，Apple M6 的 MSPT、分配与 JFR 复测仍待验证。 [世吞验收](../VERIFICATION.md#世吞与服务端兼容回归)
