# 装备扫描调用域 census

该工具用测试专用 Java agent 统计真实 `LivingEntity.detectEquipmentUpdates()` 调用、实际进入 `collectEquipmentChanges()` 的次数，以及该方法返回 `null`、空 Map、非空 Map 或抛异常的次数。事件数量和 CPU 栈样本不参与调用频率计算。agent 兼容保留这些原方法的新旧装备实现，不依赖候选补丁新增 API。

instrumentation 仅随 `-javaagent` 加载，不进入生产补丁或服务端 jar。它保留原方法、原返回值与异常，新增外层异常 handler 只负责补齐计数。计数器反射读取真实实体 UUID、实体类型、世界 UUID/名称及 `MinecraftServer.currentTick`；`entityType` 使用当前 `EntityType.toString()`，例如 `entity.minecraft.villager`。UUID 与 world UUID 共同标识实体，不以 `identityHashCode` 代替。

同一个 agent 独立统计确切的 `AttributeMap.getInstance(Holder)` 调用。入口通过缓存的反射 Field 读取原 `attributes` Map，并以只读 `get(key) != null` 判断 hit；按真实返回值区分 hit、miss 后创建、unsupported-null，异常独立计数。它不把 `getValue`、`getBaseValue` 或其他属性读取混入分母。`attribute-tick-bins.csv` 每阶段/100 tick 一行全局汇总，使用与装备完全相同的 off/maxTicks 窗口。汇总输出 `hitShare`、`missCreatedShare`、`unsupportedShare`，以及支持属性调用中的 `supportedHitShare = hits / (hits + missCreated)`；没有属性调用时比例为 null。额外 Map.get、反射和同步开销仅用于频率取证，不代表性能收益。

## 构建与运行

在仓库根目录构建两个独立测试 jar，不会自动启动服务端：

```powershell
.\gradlew.bat -I lattice-server/src/test/gradle/leaves-equipment-census.init.gradle :lattice-server:leavesEquipmentCensusAgentJar
```

输出目录是 `lattice-server/build/equipment-census/`。`leaves-equipment-census-agent.jar` 包含 ASM 和 transformer；同目录的 `leaves-equipment-census-helper.jar` 只包含纯 JDK 计数 helper，并由 agent 加到 bootstrap loader，使 Paperclip 的服务端 loader 能找到它。两份 jar 必须保存在同目录。

服务端与插件如需重建，使用既有任务 `:lattice-server:createMojmapPaperclipJar :test-plugin:jar`。运行前应核对本轮待测产物，不能使用历史 jar 代表当前补丁。启动 JDK 应与本轮 jar 匹配。

下面是保存世界回放示例。2026-11-29 已用 Dragonwell 21 在本地完成 300 tick 采集，两个目标类的实际 JVM transformation 与 CSV 计数闭合均通过；具体运行证据位于 `build/reports/leaves-porting-20261129/equipment-census-work/`。每次运行仍须检查自己的 `status.properties` 和汇总结果。

```powershell
py -3 test-plugin/equipment-bench/run_census.py run --java-home 'C:\Program Files\Dragonwell\dragonwell-21.0.12.0.12+8-GA' --output build/reports/equipment-census-local-work --ticks 300 --settle-ticks 100 --phase work --coverage
```

默认模板为 `build/reports/brain-poi-acceptance-20261011-formal/run-16-memory`，该目录保存了历史 2000 村民 POI 验收世界。脚本只读取模板并将明列的世界、配置与依赖复制到新结果目录，不使用历史插件或历史 server jar，也不删除模板实体。结果目录必须是仓库 `build/reports` 下不存在的新目录。

本轮 runtime 明确将 `server-ip` 与 `rcon.ip` 绑定到 `127.0.0.1`、关闭 `online-mode`、设置随机 RCON 密码、禁止空服暂停，并关闭 native 库下载；不连接生产服。脚本在复制后的 `spigot.yml` 中将村民 activation range 设为 0，以保证保存的 POI 村民参与实体 tick。它使用四条 vanilla `forceload add` 加载原 26×26 chunk 布局。没有协议 bot，也不重新执行会清除实体的旧验收 runner。

`--phase work|meet|rest` 在采集前分别设置世界时间 6000、10000、14000；`existing` 保留时间。`--coverage` 可选召唤一只带装备的 zombie、skeleton 和 ArmorStand，地点位于原 POI 布局之外且在已加载边界内；它们具有 `PersistenceRequired` 和 `Invulnerable` 标签，属于明确的覆盖负载。此选项还在本轮 runtime 将 monster/misc activation range 设为 0，使零玩家条件下的覆盖实体保持活跃。采集期间不注入装备变化，不强制设置高低 mutation 域。ArmorStand 的无 tick 策略可能使其在稳定窗口没有扫描调用，这应如实报告。

默认采集 300 tick、准备 100 tick，可单独运行一个阶段，不强制完整三阶段协议。`metadata.json`、模板 SHA-256 manifest、完整 vanilla 命令记录、产物摘要及实际采集边界保留在新目录中。脚本默认要求至少观察到 2000 个村民 UUID，否则拒收该夹具；这证明当前目标实体实际调用了被测路径，不代表原验收的全部 Brain 功能门槛已重验。

## 计数口径与限制

`entity-tick-bins.csv` 每行对应一个 world UUID、实体 UUID、实体类型、阶段和固定 100 tick 区段，包含调用总数、实际 collect 总数、collect 返回分类、collect/detect 异常、嵌套 detect，以及实体 tick 的扫描/跳过/净变更分布。采集通过 phase 文件从 `off` 切换到指定阶段，并受 `lattice.equipmentCensus.maxTicks` 限制；默认独立 agent 为 3000 tick，runner 按 `--ticks` 收窄。

- `entityTicks`：该实体在本区段至少调用一次 detect 的不同真实 server tick 数。
- `collectTicks`：上述 tick 中至少实际进入一次 collect 的数量；`noCollectTicks` 是完全未进入 collect 的数量。
- `nonemptyTicks`：至少有一次 collect 返回非空 Map 的 tick；`nullOnlyTicks` 是至少进入 collect、没有非空返回且没有 collect 异常的 tick。空 Map 另计，因此不得把 `nullOnlyTicks` 的名称理解成只允许 `null`。
- nested/reentrant 调用保留在调用总数及 `nestedDetectCalls` 中，同实体同 tick 不重复扩充 `entityTicks`。异常路径单列，汇总脚本拒绝包含生产方法异常的运行。
- 没有调用 detect 的实体 tick 不在分母中；未加载、未激活、无 tick ArmorStand 等不能被当成已扫描或已跳过。玩家、跟踪禁用或被强制扫描的路径也会进入 collect，因此 `actualCollectTickShare` 只能称实际扫描占比，不能自动等同于设备 dirty 标志占比。baseline 没有跳过门，collect 占比自然接近 100%，其非空返回占比仍能用于实际净变更域观察。

计数采用同步 Map、ThreadLocal 栈、反射和每 server tick 最多一次阶段文件读取；这些开销会改变 CPU、MSPT 和墙钟过程。本次运行只提供调用频率证据，不能参与性能收益对照。需要收益判断时，应使用没有 agent 的独立性能运行。

该世界是已保存的本地合成 POI 场景，包含真实服务端执行和真实实体 AI；它不能证明混合生产负载的装备变化频率。本工具没有生产地址、生产世界或线上采样授权。结论必须限定为该本地场景与明确记录的实体类型、UUID、阶段和 tick 窗口。

服务端正常关闭后，`census/status.properties` 的 `valid=true` 表示 LivingEntity 与 AttributeMap 两个目标类各恰好变换一次、两类回调配对完整且至少记录一次 detect；文件分别记录两个 class source。实际 collect 为 0 是候选稳定路径的合法结果。没有该文件、`valid=false`、CSV/status 计数不一致或原方法异常都不能视为成功；属性结果必须满足 calls = hits + missCreated + unsupportedNull + failed。可重新只读汇总：

```powershell
py -3 test-plugin/equipment-bench/run_census.py summarize build/reports/equipment-census-local-work/census
```
