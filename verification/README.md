# 隔离服逐刻验证

验证探针位于 `src/verification`。用 Java 25 构建发行 JAR、探针 JAR 并运行 ArrayList 差分测试。

```powershell
.\gradlew.bat build verificationJar
```

将准备好的 Fabric 26.3 / Loader 0.20.1 服务端目录、使用默认 Carpet 规则的初始超平坦世界和各模组 JAR 路径设为下面的 PowerShell 变量。启动脚本将选定文件复制到新目录，所有测试组从同一份离线世界复制。请让 `$Scratch` 指向存放日志与临时世界的目录。下面的命令适用于 0.1.2，历史性能结果使用 0.1.0。[性能与字节码验证](PERFORMANCE.md)

```powershell
$Prepared = 'D:\path\to\prepared-fabric-server'
$InitialWorld = 'D:\path\to\initial-flat-world'
$Scratch = 'D:\path\to\scratch'
$Dependencies = @(
    'D:\path\to\mods\fabric-api-0.165.2+26.3.jar'
    'D:\path\to\mods\fabric-carpet-26.3+v260915.jar'
    'D:\path\to\mods\carpet-tis-addition-v1.83.3-mc26.3.jar'
    'D:\path\to\mods\lithium-fabric-0.26.3+mc26.3.jar'
    'D:\path\to\mods\c2me-fabric-mc26.3-0.4.2-alpha.0.116.jar'
    'D:\path\to\mods\servercore-fabric-1.5.20+26.3.jar'
)
$Probe = (Resolve-Path 'build/libs/carpet-roe-addition-0.1.2+mc26.3-verification.jar').Path
$Roe = (Resolve-Path 'build/libs/carpet-roe-addition-0.1.2+mc26.3.jar').Path
$Mods = @(foreach ($Jar in $Dependencies + @($Probe)) { '--mod'; $Jar })
$Wait = @('--wait-for', 'ROE verification start', '--wait-for', 'ROE verification complete')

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

`trace` 包含两次伸出和收回、冻结和解冻，以及一次点燃和爆炸。`dupe` 按两次按钮，探针断言两次都生成并爆炸，结束时 TNT 方块还留在装置上。`switch` 在运行中通过原生 `/carpet fastBlockEntityTickerRemoval` 发出五次开关命令，并检查活跃列表和 pending 列表的对象、元素引用和已有迭代器位置。重启用的 `checkpoint` 在第 32 个记录刻后冻结，最后一行应同时含有 B36 和仍在倒计时的 TNT。

用 `--restart` 重启每份 checkpoint 实例。探针等待区块和实体加载，在确认 TNT 与 B36 都存在后解冻并开始对比。

```powershell
foreach ($Mode in @('baseline', 'off', 'on', 'switch')) {
    $Run = Join-Path $Scratch "checkpoint-$Mode"
    python -B verification/run_server.py --run-dir $Run --restart @Wait `
        --java-arg=-Dcarpet.roe.verify.scenario=resume --java-arg=-Dcarpet.roe.verify.warmup=0 `
        --java-arg=-Dcarpet.roe.verify.ticks=125 --java-arg=-Dcarpet.roe.verify.output=roe-resume.tsv
    if ($LASTEXITCODE -ne 0) { throw "Resume verification failed for $Run" }
}
```

用 `compare_traces.py` 对比逐刻状态和完整有序事件。每条状态记录只去除墙钟和耗时字段，保留游戏刻、探针回调数、区域方块状态哈希、B36 状态与 TNT 状态。事件包括方块写入、邻居更新、活塞和 TNT，保留原始顺序。工具先检查场景确实触发了预期行为，再输出双方的记录数、事件计数和规范化 SHA-256。探针的控制台验证结果独立于轨迹摘要。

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

逐刻探针在测试区的指定活塞输入、TNT 点燃和爆炸处固定随机种子，减少各 JVM 中后台活动造成的起始随机状态差异。点燃和爆炸仍调用真实游戏代码，种子控制仅存在于探针 JAR。测试覆盖隔离装置的可观察行为。ROE 原世吞的推进、折返和独立 M6 性能复测需要 ROE 的初始存档及对应输入。
