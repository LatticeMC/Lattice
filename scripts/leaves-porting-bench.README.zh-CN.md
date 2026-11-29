# Leaves 移植性能基准

这些工具直接调用生产实现，使用同一 driver 和前置 baseline classes jar，在独立 JVM 中交替运行 baseline/candidate。它们测量局部耗时和线程分配，不提供整服 MSPT 或生产负载权重。

## 准备与正确性

在仓库根目录使用构建所需的 JDK。新增 feature patch 后，先通过官方任务重新生成源码，再执行 parity；不要直接修改生成目录。

```powershell
$env:JAVA_HOME = 'C:/Program Files/Dragonwell/dragonwell-21.0.12.0.12+8-GA'
.\gradlew.bat :lattice-server:setupMacheSources --rerun --console=plain
.\gradlew.bat :lattice-server:applyMinecraftPatches --console=plain
.\gradlew.bat -I lattice-server/src/test/gradle/leaves-porting.init.gradle :lattice-server:leavesPortingParity --console=plain
```

baseline 必须在应用候选前，从实际已编译生产 classes 捕获。`snapshot` 输出目录中应有约一万项 class，不能用只包含少数目标类的 jar 替代完整 baseline。脚本不会自动切分支、复制源码仓库或推送。

```powershell
py -3 scripts/leaves-porting-bench.py --java-home $env:JAVA_HOME snapshot build/reports/leaves-before-change/baseline.jar
```

本次任务的 baseline 保存在 `build/reports/leaves-porting-20261129/baseline-full.jar`，包含任务开始时已有修改；它的 SHA-256 为 `02625b49435684824d059fb1e61d27ab080a938dfdca566d168f4c9bfd4a61b3`。已有本地归档不由 Git 分发；新实验应自行保存对应基线，不能将当前优化后的 classes 标成旧基线。

## 运行

所有结果目录必须不存在。默认每域至少预热 750 ms；general、酿造至少 20 批，装备、火焰至少 10 批。显式 `--warmup` 会关闭时间下限。默认三对 JVM 采用 AB/BA 交替次序，避免固定顺序带来的偏差。

```powershell
py -3 scripts/leaves-porting-bench.py --java-home $env:JAVA_HOME compare --baseline build/reports/leaves-before-change/baseline.jar --output build/reports/leaves-attribute-new --case attribute --pairs 3 --samples 11 --rounds 1000000
```

general driver 支持 `attribute`、`mob-counts`、`class-map`、`cube`、`explosion`、`ender`、`dragon` 前缀，逗号可组合多个前缀；默认 `all`。cold class-map 会预构造夹具，建议 `--rounds 100000`，不要统一提高到百万轮挤爆 512 MiB heap。Dragon 是重操作，deep 域可用一万轮；driver 按 case scale 换算实际操作数，日志记录最终 operations。

独立 driver 使用以下参数，其他 runner 参数相同：

| 内容 | `--init-script`（前缀 `lattice-server/src/test/gradle/`） | `--classpath-task` | `--main` | `--property-prefix` |
|---|---|---|---|---|
| 装备 | `leaves-equipment-benchmark.init.gradle` | `:lattice-server:leavesEquipmentTrackingClasspath` | `net.minecraft.world.entity.LeavesEquipmentTrackingBenchmark` | `leavesEquipBench` |
| 酿造 | `leaves-brewing-benchmark.init.gradle` | `:lattice-server:leavesBrewingClasspath` | `net.minecraft.world.level.block.entity.LeavesBrewingIdleBenchmark` | `leavesBrewingBench` |
| 火焰 | `leaves-fire-benchmark.init.gradle` | `:lattice-server:leavesFireClasspath` | `net.minecraft.world.level.block.LeavesFireIgniteOddsBenchmark` | `leavesFireBench` |

装备有稳定、256 实体轮转、变化频率、count/component/换栈和全局构造/写入场景。酿造支持 `empty`、`bottles-only`、`ingredient-no-mix`、`active-brew`、`bottle-change`、`ingredient-wakeup`；火焰支持 `air`、`sparse-fuel`、`dense-fuel`、`waterlogged`、`chunk-boundary`、`capture`、`unloaded`。酿造、火焰 `--case` 使用一个确切名称或 `all`。

## 证据与限制

- 每次 compare 编译后、所有 measured JVM 启动前，将实际 classpath 目录的 class 统一冻结到 `candidate-classes.jar`。归档与逐 class SHA 使用同一份字节，结束后再核对 baseline/candidate SHA。目录必须位于依赖 archive 之前，脚本拒绝会改变类优先级的 classpath。
- `summary.json` 记录 JVM、case/rounds/samples、runner/driver/init/patch SHA 和汇总；每个 JVM 另存实际命令、原始 CSV 与日志。跨 JVM checksum 必须一致，否则失败。
- 汇总先取 JVM 内样本中位数，再取对应 JVM 的 candidate/baseline 比率中位数。比率范围是最小/最大配对比，不是置信区间；两个绝对中位数相除不一定等于配对比。
- Windows CPU 计时粒度可令短操作显示零。单对象或 count 往返也可能被 JIT 消除，不能据极小 ns 或比率宣称零成本；装备另有 256 实体轮转场景。
- Ender 不可见 loaded API 不含磁盘 I/O；Dragon 只重放下降 Y 搜索，不含 17×17 chunk 前扫；火焰使用数组后端世界；装备使用真实比较、无监听器事件管理和数据包构造，但不含网络发送。每个 driver 日志提供具体边界。
- 收益因值域变化时，应报告所有相关域。实际方法频率采集见 [装备与属性 census](../test-plugin/equipment-bench/README.zh-CN.md)，其本地世界结果不能推断生产占比；instrumentation CPU/MSPT 不能用于收益比较。

本次完整实施与逐域裁决位于本地 `docs/task/Leaves-Portable-Optimizations-Porting-001.md`。爆炸 Optional 和 CubePointRange 候选已撤回，通用 parity 与基准仍保留供后续回放。
