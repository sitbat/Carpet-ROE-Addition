# 隔离服逐刻验证

本目录提供 ticker 列表验证探针、隔离服启动脚本和轨迹比较工具。 [仓库指南](../AGENTS.md) · [规则手册](../docs/rules.md) · [逐版本验证记录](../VERIFICATION.md)

## 准备环境

在项目根目录使用 Java 25 和 Python 3.9 或更新版本。`build` 会运行 Java `ArrayList` 差分测试，`verificationJar` 会打包 `src/verification` 中的探针。

```powershell
.\gradlew.bat build verificationJar
```

Linux 或 macOS 使用 `./gradlew`。下文从 `gradle.properties` 读取版本号，定位发行 JAR 和 `-verification.jar`。运行服务端探针时才加入后者。性能记录使用的历史版本和依赖另见 [性能与字节码验证](PERFORMANCE.md)。

准备一个已经完成安装的 Minecraft Java 26.3、Fabric Loader 0.20.1 服务端目录。`run_server.py` 从这个目录读取以下文件。

```text
server.jar
fabric-server-mc.26.3-loader.0.20.1-launcher.1.1.2.jar
.fabric/server/26.3-server.jar
.fabric/server/fabric-loader-server-0.20.1-minecraft-26.3.jar
libraries/
```

将路径替换为本地目录和 JAR。逐刻矩阵的各组从同一份停服超平坦世界复制，并以默认 Carpet 规则为起点。选择一个存放临时世界和日志的目录。首次运行的具体 `--run-dir` 必须是新目录。接受 Minecraft EULA 后使用 `--accept-eula`。

```powershell
$Prepared = 'D:\path\to\prepared-fabric-server'
$InitialWorld = 'D:\path\to\initial-flat-world'
$Scratch = 'D:\path\to\scratch'
$Carpet = 'D:\path\to\mods\fabric-carpet-26.3+v260915.jar'
$Dependencies = @(
    'D:\path\to\mods\fabric-api-0.165.2+26.3.jar'
    $Carpet
    'D:\path\to\mods\carpet-tis-addition-v1.83.3-mc26.3.jar'
    'D:\path\to\mods\lithium-fabric-0.26.3+mc26.3.jar'
    'D:\path\to\mods\c2me-fabric-mc26.3-0.4.2-alpha.0.116.jar'
    'D:\path\to\mods\servercore-fabric-1.5.20+26.3.jar'
)
$Versions = Get-Content -Raw gradle.properties | ConvertFrom-StringData
$BuildTag = "$($Versions.mod_version)+mc$($Versions.minecraft_version)"
$Probe = (Resolve-Path "build/libs/carpet-roe-addition-$BuildTag-verification.jar").Path
$Roe = (Resolve-Path "build/libs/carpet-roe-addition-$BuildTag.jar").Path
$Mods = @(foreach ($Jar in $Dependencies + @($Probe)) { '--mod'; $Jar })
$Wait = @('--wait-for', 'ROE verification start', '--wait-for', 'ROE verification complete')
```

脚本复制指定的 JAR 和世界，生成只监听 `127.0.0.1` 的服务端配置。省略 `--initial-world` 会生成新的超平坦世界。`--java` 可指定 Java 25 可执行文件。`--after-start <命令> <日志片段>` 在开服后执行控制台命令，片段用 `-` 时直接执行下一步。`--wait-for` 按控制台文本等待探针完成，`--timeout` 默认 180 秒。初次启动生成 `console.log`，`--restart` 复用原目录的世界、模组和规则，生成 `console-restart.log`。

## Ticker、红石及原版保存重启

```powershell
function Run-Trace($Case, $TickCount, $Mode) {
    $Scenario = $Case
    $ArgsForMode = @()
    if ($Mode -ne 'baseline') { $ArgsForMode += @('--mod', $Roe) }
    if ($Mode -eq 'on') {
        $ArgsForMode += @('--rule', 'carpet.conf', 'fastBlockEntityTickerRemoval', 'true')
    }
    if ($Mode -eq 'switch') { $ArgsForMode += '--java-arg=-Dcarpet.roe.verify.switch=true' }
    if ($Case -eq 'checkpoint') {
        $Scenario = 'trace'
        $ArgsForMode += '--java-arg=-Dcarpet.roe.verify.checkpoint=true'
    }
    $Run = Join-Path $Scratch "$Case-$Mode"
    python -B verification/run_server.py --run-dir $Run --initial-world $InitialWorld `
        --prepared-server $Prepared --accept-eula @Mods @ArgsForMode @Wait `
        "--java-arg=-Dcarpet.roe.verify.scenario=$Scenario" `
        --java-arg=-Dcarpet.roe.verify.warmup=100 "--java-arg=-Dcarpet.roe.verify.ticks=$TickCount" `
        --after-start 'tick sprint 10000' '-'
    if ($LASTEXITCODE -ne 0) { throw "Verification failed for $Run" }
}

foreach ($Mode in @('baseline', 'off', 'on', 'switch')) {
    Run-Trace 'trace' 130 $Mode
    Run-Trace 'dupe' 245 $Mode
    Run-Trace 'checkpoint' 32 $Mode
}
```

| 场景 | 记录刻数 | 要验证的行为 |
| --- | ---: | --- |
| `trace` | 130 | 两次活塞伸出和收回、冻结与解冻，以及一次 TNT 点燃和爆炸 |
| `dupe` | 245 | 两次按钮输入各产生一枚 TNT 并爆炸，结束时保留源 TNT 方块 |
| `checkpoint` | 32 | `trace` 的保存前片段，最后一刻同时存在移动活塞 B36 与仍在倒计时的 TNT |
| `resume` | 125 | 从同一存档重启，首刻同时存在 B36 与 TNT，两者在结束前完成运动或爆炸 |

`baseline` 只安装探针与依赖。`off` 安装规则默认关闭的发行 JAR，`on` 持久开启 `fastBlockEntityTickerRemoval`。`trace` 和 `dupe` 的 `switch` 组各通过原生 `/carpet fastBlockEntityTickerRemoval` 发出五次开关命令，并检查活跃列表和 pending 列表的对象、元素引用与已有迭代器位置。`checkpoint` 片段只执行保存点之前的切换。

该矩阵的 `checkpoint` 是探针在第 32 刻发出的冻结指令，随后由启动脚本发送原版 `stop` 保存。用 `--restart` 重启各组实例，探针等待区块和实体加载，确认 TNT 与 B36 都存在后解冻并记录后续状态。

```powershell
foreach ($Mode in @('baseline', 'off', 'on', 'switch')) {
    $Run = Join-Path $Scratch "checkpoint-$Mode"
    python -B verification/run_server.py --run-dir $Run --restart @Wait `
        --java-arg=-Dcarpet.roe.verify.scenario=resume --java-arg=-Dcarpet.roe.verify.warmup=0 `
        --java-arg=-Dcarpet.roe.verify.ticks=125 --java-arg=-Dcarpet.roe.verify.output=roe-resume.tsv
    if ($LASTEXITCODE -ne 0) { throw "Resume verification failed for $Run" }
}
```

用 `compare_traces.py` 对比每组的逐刻状态和完整有序事件。快照保留测量窗口内的相对游戏刻、探针回调数、区域方块状态哈希、B36 与 TNT 状态。规范化 SHA-256 忽略墙钟时间和计时字段。方块写入、邻居更新、活塞和 TNT 事件按原始顺序比较。工具会先验证各场景应有的现象，再报告快照和事件行数、事件类型计数以及差异首行。`--hot-switch-log` 独立检查五次热切换的控制台证据。

```powershell
foreach ($Case in @('trace', 'dupe', 'checkpoint', 'resume')) {
    $Directory = $Case
    $Filename = 'roe-verification.tsv'
    $SwitchLog = @()
    if ($Case -eq 'resume') {
        $Directory = 'checkpoint'
        $Filename = 'roe-resume.tsv'
    }
    if ($Case -in @('trace', 'dupe')) {
        $SwitchLog = @('--hot-switch-log', (Join-Path $Scratch "$Case-switch/console.log"))
    }
    $Traces = @(foreach ($Mode in @('baseline', 'off', 'on', 'switch')) {
        Join-Path $Scratch "$Directory-$Mode/$Filename"
    })
    python -B verification/compare_traces.py $Case @Traces @SwitchLog
    if ($LASTEXITCODE -ne 0) { throw "Trace comparison failed for $Case" }
}
```

初次测量输出 `roe-verification.tsv` 和 `roe-verification.tsv.events.tsv`，重启测量输出 `roe-resume.tsv` 和 `roe-resume.tsv.events.tsv`。逐刻探针在测试区的指定活塞输入、TNT 点燃和爆炸处固定随机种子，减少各 JVM 中后台活动造成的初始随机差异。点燃和爆炸仍调用真实游戏代码，种子控制只用于探针。

没有安装服务端时，也可以直接复核 [仓库中的历史轨迹](evidence)。以下命令运行 `trace` 的五组历史轨迹和对应热切换日志。

```powershell
python -B verification/compare_traces.py trace `
    verification/evidence/trace/baseline.tsv verification/evidence/trace/baseline2.tsv `
    verification/evidence/trace/off.tsv verification/evidence/trace/on.tsv `
    verification/evidence/trace/switch.tsv --hot-switch-log verification/evidence/trace/hot-switch.log
```

## 检查点命令冒烟测试

用同一个启动脚本和两次独立 JVM 进程验证 `/checkpointRestart check` 和 `/checkpointRestart stop`。以下用例新建一份空超平坦世界，检查当前预检能通过、计划停服写入标记，以及下一次启动自动恢复并消费标记。它沿用上面设置的 `$Prepared`、`$Scratch`、`$Carpet` 和 `$Roe`，只需 Fabric、Carpet 和发行 JAR。

```powershell
$Run = Join-Path $Scratch 'checkpoint-command'
$Marker = Join-Path $Run 'world/data/roe-restart-checkpoint.dat'
python -B verification/run_server.py --run-dir $Run --prepared-server $Prepared --accept-eula `
    --mod $Carpet --mod $Roe --rule carpet.conf checkpointRestart true `
    --after-start 'checkpointRestart check' 'Checkpoint preflight passed for current state' `
    --after-start 'checkpointRestart stop' 'Checkpoint saved; stopping the server'
if ($LASTEXITCODE -ne 0 -or -not (Test-Path $Marker)) { throw 'Checkpoint stop failed' }

python -B verification/run_server.py --run-dir $Run --restart `
    --wait-for 'Checkpoint restored; resuming world simulation'
if ($LASTEXITCODE -ne 0 -or (Test-Path $Marker)) { throw 'Checkpoint recovery failed' }
```

## Peek 容器提示

在回环隔离服使用 Minecraft Java 26.3、Fabric Loader 0.20.1、Carpet 和待测 JAR。服务端先仅装 Carpet 和待测 JAR。准备两个客户端追踪同一区块，其中一人背向容器。Peek 客户端需在 `config/peek/peek.properties` 中开启 `show_decorated_pot_hint` 才显示陶罐提示。另用同一套环境安装原版 Peek `1.6.2+26.3` 作同步对照。

1. 建立装有物品的潜影盒和陶罐。保持 `peekCompatibility` 关闭，检查首次区块数据。开启规则并让两名玩家重新进入区块，核对初始潜影盒物品和原版陶罐数据。
2. 修改潜影盒物品，检查两名追踪玩家都收到原版方块实体更新包。重复提交相同数据，检查重复包。移除最后一件物品，确认客户端盒内状态清空。
3. 对陶罐进行普通右键放入和数据修改，检查两名追踪玩家各收到一份更新，且均包含物品与陶片数据。将其中一人移出区块追踪范围，核对后续更新的接收者。
4. 在同一连接中按开启、关闭、再次开启的顺序作真实容器修改，核对各阶段同步。加入原版 Peek 服务端，检查 Carpet ROE 的同步让位。用 `carpet setDefault peekCompatibility true` 验证规则的持久化设置。

## 性能与专用夹具

- `run_server.py --jfr` 生成 `profile.jfr`，启动脚本同时生成 `gc.log` 并导出变换后的 `.mixin.out/class/net/minecraft/world/level/Level.class`。用 `inspect_ticks.py` 提取计时窗口，再用 `summarize_jfr.py` 汇总该窗口的 JFR 数据。用 `compare_tick_bytecode.py` 比较变换后的 ticker 方法。性能运行参数和历史结果见 [性能与字节码验证](PERFORMANCE.md)。
- 世吞和破基岩机逐事件验收、完整模组栈、GCA/ORG 假人、AMS 多维度续票以及 MCDR 启停使用各自的隔离存档、模组版本和专用夹具。实际覆盖范围和剩余场景见 [验证记录](../VERIFICATION.md#测试范围)。
