# Leaf / Lattice 整服对照工具

`run_comparison.py` 在新建的 `build/reports` 子目录冻结保存世界、统一配置、三组服务端和测试插件，再从同一快照恢复每个串行 JVM。A=Leaf，B=完整 Lattice，C=仅移除 0182 的 Lattice。运行数据不是源码副本；不切分支、不修改参考服务器目录。

依赖 Python 3.12、PyYAML、Dragonwell 21，以及先构建好的 `test-plugin:jar`、`test-plugin:activationBenchClasses` 和 bot runtime classpath 文件。运行 `python run_comparison.py freeze --help` 查看必须提供的输入路径，`run --campaign <冻结目录> --batch <新目录名>` 执行正式对照。原模板只明列复制 world/config/cache/libraries；插件仅使用本次构建的测试插件，AuthMe、TrChat、Chunky 和 Multiverse 不进入运行。

正式顺序为 `ABC ACB BAC BCA CAB CBA`，每组 6 个独立 JVM。默认负载预热 600 tick，各稳定/变化窗口 settle 200 tick、正式 400 tick。可以在 pilot 使用 `--orders B A C --warmup-ticks 600 --settle-ticks 40 --measurement-ticks 80` 验证兼容性；这种结果不是正式性能结论。工具在每个 JVM 前核验冻结输入；修改工具、bot 代码、产物或配置后必须重新 freeze 到新目录。

每轮加载保存的 2000 村民真实 POI，重新加区块票据；`brainpoibench attach` 不改实体、记忆或方块。额外准备 512 个固定网格装备 zombie，关闭 AI/重力/碰撞并保持存活。统一激活范围 0，确保实体进入活动 tick；16 个普通协议客户端中 8 个分布村民区、8 个观察装备区。关闭自然生成、昼夜、天气、random tick 和自动保存；本工具衡量受控计算与网络工作，不覆盖世界生成或持久化吞吐。

`equipmentworkload start stable` 每 tick 只推进负载计数；`churn` 按 fixture index%16 轮转，每 tick 变更 32 个实体。种类按 index%3 固定：真实内部 ItemStack 原地改 count、原地切换 CUSTOM_NAME，以及预建栈替换。三种第一次均产生真实变化，计数只在操作成功后增加；变更频率是压力条件，不是生产发生率。两个窗口单独报告，不能混合加权掩盖回退。

bot 只有在登录、GAME 状态、初始位置和 settle 均通过后输出 `ACTIVATION_BENCH_READY` 并 flush。runner 在窗口后创建 `bots-stop.request`；bot 的可选 `--stop-file` 在检查健康后响应，最终再次核验健康，正常写出 JSON 并退出。提前停止报告 `stopRequested=true` 和 `heldForRequestedSeconds=false`，不能当作驻留满 600 秒。最终校验客户端身份与目标位置；断线或 packet failure 不因 stop 请求变成成功。

验收要求 POI 计数、有效记忆和活动区块、实体年龄增量、每 tick 负载次数与三种变更计数闭合；客户端正常结束，服务端正常退出后才写成功结果。任一失败保留 `failure.json`、日志及部分数据并停止批次。工具只停止自己 Popen 创建的进程。RCON 的短回执必须小于 4000 字符，接近分包上限时明确失败。

指标定义见 `test-plugin/activation-bench/SchedulingBench.md`。逐 tick CSV 用于复算 MSPT 与尾延迟；CPU、主线程分配和 GC 取相同正式窗口累计差，不支持或倒退即拒收。进程 CPU 包括其他 JVM 线程；主线程分配不包含其他线程。GC 保留零值，用配对差值而非删除零值后求比率。其他指标按 block 内 B/A、B/C 比率，跨 JVM 求几何均值和 bootstrap 区间；JVM 是统计单位，不把 tick 当作独立重复。主指标为主线程 CPU，2% 为预登记回退幅度；还须检查进程 CPU、尾延迟和分配取舍。

主比较使用共同 Paper/Spigot/Purpur 配置，统一 JDK/堆/视距/worker/激活范围，禁用 DAB 和补偿/跳 AI，将 Gale 的 LOS、stuck-in-wall 周期设为 1，避免以少做工作充当算法收益。Gale 的 villager-item-repickup 是拾取延迟，设为 -1 走与 Lattice 相同的默认 10 tick 延迟；不能把它误当扫描周期设为 1。Lattice 使用当前默认优化并显式保留参考目录的 scalar-perlin=false；关闭 native 下载，启动必须证明 native 已加载。Leaf 其他优化保留参考配置并冻结。原参考目录和各版本官方默认值差异另列，不将本实验等同默认配置比较。

主比较还显式关闭 Leaf 默认开启的异步刷怪，确保准备工作归属一致；自然生成本身由共同游戏规则关闭。pilot-campaign-2 尚保留此默认值，只用于三组兼容性验证，不作为正式性能样本。

RCON 可以在服务器 tick 与世界 tick 的不同阶段执行。村民和装备实体年龄闭合对齐世界 gameTime；同步装备任务的 workTicks 对齐其实际最后执行的 server tick，不能把 RCON 回执的 server tick 直接当作实体年龄时钟。两种时钟分别严格闭合，不以允许漏 tick 的容差掩盖问题。

Leaf 的村民 Brain 在 DAB=false 时仍按 activatedPriority 取模，而该字段构造初始值来自 `performance.dab.max-tick-freq`。玩家激活扫描外的实体可能保留默认 20。主比较额外将此值设为 1，并在每个窗口前后只读核验 Leaf 2000 村民全部 priority=1、other/unsupported=0；Lattice 没有此门控字段，要求 unsupported=2000。此前 formal-campaign 的整批数据因未对齐该隐式频率已作废保留，不能引用其 Leaf 性能比率。年龄推进、POI 工作记忆通过不能代替 Brain 频率证明。

纯门槛回放：`python -m unittest discover -s test-plugin/server-comparison -p test_run_comparison.py`；Java Mock 测试在 `:test-plugin:test`。正式性能阶段不并行编译或跑其他服务，也不加载高开销 census javaagent。

JFR 诊断使用 `run --campaign <冻结目录> --batch <新目录名> --orders AB --allocation-profile`。每个 JVM 的 stable 和 churn 单独记录。两个窗口仍执行负载验收，诊断批次不生成正式 `summary.json`。在同一目录运行 `python test-plugin/server-comparison/report_allocations.py <诊断批次目录>`，读取冻结 JDK 的 JFR 工具并生成主线程分配栈表和执行采样计数。TLAB refill 权重用于定位热点，正式分配量仍以相同窗口的 JVM 累计计数器为准。
