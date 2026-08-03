# 流体同步 + 推送管线优化实施计划（定稿）

> 状态：**定稿待实施**。本文档为存储同步改造（`docs/current_implementation.md`）的后续实施计划，覆盖：
> ① 流体同步（设计 `storage_sync_design_decisions.md` 第十七章）
> ② 推送管线后台化 + 容器级共享检测（设计第十五章 15.4/15.7 落实）
> ③ SyncConfig 全量接线（设计第二十一章）
> ④ 容器可用性检测与自动解绑
> ⑤ 客户端聚合层"基于容器的聚合"重构

---

## 一、全部决策清单（含原因）

### 1.1 协议与身份

| # | 决策 | 原因 |
|---|---|---|
| 1 | `ContainerKey` 增加 `kind` 字节（`KIND_ITEM=0`/`KIND_FLUID=1`）+ 工厂 `vanillaFluid/networkFluid/virtualFluid` | 同方块物品/流体容器隔离；BD 流体复用 `SOURCE_BEYOND_DIMENSIONS`；物品路径默认零影响；未来 AE2/RS/能量零新增常量 |
| 2 | `S2CRtsStorageSyncPayload` codec：ContainerKey +1 字节 kind；`LinkedEntry` + `boolean invalid` | 两端同版本部署（channel version 未升，dev 期）；invalid 区分"加载但访问不了"与"区块未加载" |
| 3 | `StackKeyCodec` 增加 `fluidKey(fluidId)` / `fluidIdOf(key)` / `isFluidKey(key)` | 服务端/客户端共用流体 key 编解码（`rts:fluid`/`bd:fluid` + fluidId UTF-8）；`isFluidKey` 按 typeId path 含 "fluid" 识别 |

### 1.2 服务端流体缓存

| # | 决策 | 原因 |
|---|---|---|
| 4 | 新增通用 SPI `FluidStorageCacheProvider`（`canHandle(IFluidHandler)`）+ `RtsCompatRegistry` 注册通道 | 与物品 `StorageCacheProvider` 完全对称；AE2/RS 未来同通道接入 |
| 5 | 普通方块 tank → `FluidTankStorageCache`（tank diff 兜底，含容量变化） | 无订阅源的 IFluidHandler 必要的轮询；tank 数少 |
| 6 | BD 网络流体 → `BdFluidHandlerCache`（**delta 订阅**，非必要不扫描） | 60 玩家 20 网络场景 O(Δ) 现读绝对值；tank 全扫 O(5000×20) 不可接受；与物品 `BdHandlerCache` 同构（已核实 `FluidStackKey`/`subscribeDeltaWeak`/`getBucket(FluidStackKey.ID)` API） |
| 7 | BD 流体 key 编解码：`bd:fluid` + fluidId UTF-8；IO 走 `UnifiedStorage` 原生 long 直通 | 键值存储路径零分批（设计 18.3）；客户端按 fluidId 聚合零区分 |
| 8 | 内部缓冲 → `InternalFluidBufferCache`（`sessionFlags.internalFluidMb` map diff + 容量变化） | 条目极少、无订阅源；容量变化（科技树升级）自动输出 EntryChange |
| 9 | 内部缓冲虚拟容器 key = `virtualFluid(SOURCE_INTERNAL_FLUID, 当前维度)` | 与现有虚拟容器身份空间隔离 |
| 10 | `handlePickup` 对流体 key 拦截拒绝（反馈包） | 阶段 1 不做桶装提取；流体操作走现有 `PLACE_FLUID`/`STORE_FLUID` 权威链 |

### 1.3 推送机制

| # | 决策 | 原因 |
|---|---|---|
| 11 | 推送节奏：保留自适应（有变更每 tick）+ 最大更新间隔配置化（`syncMaxUpdateIntervalTicks` 默认 20） | 操作回流 ≤1 tick（50ms）；空闲逐步放宽省 CPU；管理员可调 |
| 12 | 同步包构建后台化：主线程只读容器 + diff + append；后台线程窗口提取/序列化/分包/发送 | 大包序列化不卡 tick（50ms 预算）；后台只消费不可变快照（Change record、区段对象、快照条目） |
| 13 | 容器级共享检测：全局 `Map<ContainerKey, StorageCache> sharedCaches`，每容器检测一次、append 一次 | 修复 ×N 重复检测（BD 订阅 60×20→20；revision/日志/带宽不再 ×N）——60 玩家场景最大收益；落实设计 15.4/15.7 |
| 14 | 主线程返回 `SyncSignal`（changedContainers + playerSectionFlags 位图）；不变数据缓存（区段对象仅标记时重建） | 后台按容器标识取缓存构建，零每-tick 重建；区段缓存供全量复用 |
| 15 | resume 增量续接：按 `appliedRevisions` 判窗口，超窗才全量 | soft stop 期间日志保持新鲜（共享检测下 soft stop 玩家不参与检测，日志冻结）；重开增量补推近零延迟 |
| 16 | 全量分片限速：每 tick 每玩家 ≤ `maxSegments` 片 | 防 30MB 级全量风暴独占后台线程 |
| 17 | 超时/阈值类全部 SyncConfig 服务器配置（MTU/分片超时/日志窗口/懒释放/快照复用窗/maxSegments） | NeoForge ConfigSync 自动同步客户端，两端一致零协商 |

### 1.4 容器可用性

| # | 决策 | 原因 |
|---|---|---|
| 18 | 按区块为单位检测（`Map<ChunkPos, List<ref>>`，O(区块数)），20 tick 内部常量（`RtsServiceConstants`） | 基地容器集中，检测次数从 O(容器) 降到 O(区块) |
| 19 | 区块已加载 + 方块/BE 移除 → **自动解除绑定**（复用 `RtsLinkedStorageBindingService.unlinkStorage`）+ 提示一次（含名称/坐标） | 确定消失走绑定持久化清理（`SessionSerializer`）；客户端 linkedInfo diff 清理数据 |
| 20 | 区块已加载 + 能力暂时失败（方块在）→ **invalid 标记**（`LinkedEntry.invalid` + UI 警示） | 区分"加载了但访问不了"与"区块未加载"；`worldAvailable` 保留原语义 |
| 21 | 区块未加载/跨维度 → 不判定、不提示、数据保留 | 正常离线状态，非失效 |
| 22 | 客户端解绑清理：**linkedInfo diff 推导 `removeContainerByPos`** + 按容器贡献扣减 | 协议无"容器移除"包，linkedInfo 是绑定权威；按容器贡献扣减无 double count |

### 1.5 客户端聚合层（"基于容器的聚合"重构）

| # | 决策 | 原因 |
|---|---|---|
| 23 | 聚合索引从容器数据派生：新增 `Map<ContainerKey, ContainerContrib>`（key → amount/capacity/prototype 精简版），全局索引 = 容器贡献合并 | 文档依据 `storage_optimization_plan.md:312`（"聚合索引（从容器数据派生）"）；修复全量替换 `aggregatedItems` merge 累加 double count bug；removeContainer 按容器贡献精确扣减 |
| 24 | 全局索引保留（entryAmounts/aggregatedItems 现有接口），双写在同一 apply 方法内原子完成 | 查询引擎/配方计算（设计 16.5）依赖 O(1) 引用；UI/查询层零改动 |
| 25 | invalid 网格策略：**方案 A**（旧数据照常显示 + 链接列表警示） | 能力暂时失败短暂、恢复即 delta 续接；排除需新增"条目→容器"反向映射，与聚合层"无归属"设计相悖 |

### 1.6 功能纳入范围

| # | 功能 | 决策 | 原因 |
|---|---|---|---|
| 26 | 分类/统计索引（namespace/mod 基础版） | 纳入 | 聚合层"仅索引服务"核心职责；`categoryFilter` 参数已预留 |
| 27 | 创造标签页映射（`RtsPageCreativeTabIndexer` 迁移） | 后补 | 依赖注册表遍历，独立工作量 |
| 28 | recentEntries 客户端推导 | 纳入 | `applySyncPayload` 已收集 `changedItemIds`，消费即完成（<50 行） |
| 29 | SI 数值格式化统一（`NumberFormatter` 唯一入口） | 纳入（随流体） | 流体 "x/y mb" 显示必需；消除 `GridSlotRenderer.formatAmount` 重复实现 |
| 30 | 配方计算客户端化（`ClientCraftableComputer`） | 独立一期 | 设计 16 章大功能，与本期正交；其依赖 `aggregatedItems` 接口在重构中保持兼容 |
| 31 | 变体平铺显示 | 不纳入 | 既定决策保持 itemId 聚合行 |

---

## 二、实施阶段

### 阶段 1A：身份与协议
- `api/storage/ContainerKey.java`：+ `byte kind` + 常量 + 工厂
- `network/sync/S2CRtsStorageSyncPayload.java`：ContainerKey codec +1 字节；`LinkedEntry` + `invalid`
- `api/storage/StackKeyCodec.java`：流体 key 工具

### 阶段 1B：服务端流体缓存 + addon
- 新增 `api/storage/FluidStorageCacheProvider`；`RtsCompatRegistry` 注册通道
- 新增 `server/storage/sync/FluidTankStorageCache`、`InternalFluidBufferCache`
- addon-beyonddimensions：`BdFluidHandler`（继承 `FluidUnifiedStorageHandler` 暴露 storage）、`BdFluidHandlerCache`（delta 订阅）、`BdFluidStorageCacheProvider`、`BdFluidProvider.createFluidHandler` 改返回
- `RtsStorageSyncService`：`resolveLinkedFluidHandlers` 注册 + `toFluidContainerKey` + `createFluidCache` + `handlePickup` 拦截

### 阶段 1C：客户端
- `ClientStorageRepository`：流体 key 分流 + **基于容器的聚合重构**（ContainerContrib + 全局合并 + rebuild 修复 + removeContainerByPos）+ recentEntries 推导 + invalid 解析
- `RtsClientStorageQueryEngine`：物品查询跳过流体；新增 `queryFluids/countFluids`
- `StorageState`：fluidEntries 填充 + linkedInfo diff 清理 + invalid 透传 + 分类（基础版）
- `NumberFormatter` 统一（`GridSlotRenderer.formatAmount` 委托）

### 阶段 1D：SyncConfig 接线
- 新增 `SYNC_MAX_UPDATE_INTERVAL_TICKS`（默认 20，1~200）+ bridge 接口
- 接线：MTU / 分片超时 / 日志窗口 / 懒释放 / 快照复用窗 / maxSegments / 最大更新间隔

### 阶段 1E：后台化推送管线
- 容器级共享检测（`sharedCaches` 全局 map + `cacheKeys` 玩家视角）
- `SyncSignal`（changedContainers + playerSectionFlags）+ 区段缓存（主线程仅标记时重建）
- 新增 `SyncBackgroundWorker`（单 daemon + BlockingQueue + 限速）
- resume 增量续接；全量限速（maxSegments/tick/玩家）
- `ServerTickOrchestrator` start/stop 挂载

### 阶段 1F：容器可用性检测
- 新增 `ContainerAvailabilityTracker`：区块粒度 20 tick 检测 + 状态表 + 翻转处置（解绑/提示/invalid 标记 → markLinkedInfoDirty）
- 客户端：linkedInfo diff → removeContainerByPos；链接列表 invalid 警示样式

### 阶段 1G：构建验证
- `JAVA_HOME` 指 JDK 17/21，`.\gradlew.bat build -x test`（api + neoforge + addon-beyonddimensions）
- 手动测试清单：液罐（tank 路径）/ BD 流体（delta 回流）/ 内部缓冲 / 容量变化 / 物品+流体共存 / 搜索排序分页 / 失效标记 / 方块破坏自动解绑 / 区块卸载不误判 / 开关 RTS 续接 / 60 玩家 20 网络规模 / 物品功能回归

---

## 三、文件清单

**新增（9）**：
`FluidStorageCacheProvider`、`FluidTankStorageCache`、`InternalFluidBufferCache`、`SyncBackgroundWorker`、`SyncSignal`（+`FullSyncJob`）、`ContainerAvailabilityTracker`、addon：`BdFluidHandlerCache`、`BdFluidHandler`、`BdFluidStorageCacheProvider`

**修改（~19）**：
`ContainerKey`、`StackKeyCodec`、`RtsCompatRegistry`、`S2CRtsStorageSyncPayload`、`RtsStorageSyncService`、`RtsStorageDeltaCollector`、`ContainerSyncState`、`SyncConfig`、`SyncConfigBridge`、`RtsSyncConfigBridge`、`ServerTickOrchestrator`、`RtsBeyondDimensionsAddon`、`ClientStorageRepository`、`RtsClientStorageQueryEngine`、`StorageState`、`SyncFragmentCollector`、`RtsLinkedStorageBindingService`（暴露 unlink）、`NumberFormatter`/`GridSlotRenderer`（SI 统一）、UI 链接列表（invalid 样式）

**不纳入**：配方客户端化（独立一期）、变体平铺显示、创造标签页映射（后补）、跨维度访问（独立主题）
