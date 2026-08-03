# RTS 存储同步改造 — 当前实现文档

> 状态：**已实现**。基于上游 `NeoForge-RTSBuildin-v2.0` 代码基线（SDF 渲染 + interaction 面板）完成的适配化改造。
> 关联设计文档：`docs/storage_sync_design_decisions.md`（设计依据）、`docs/storage_optimization_plan.md`（改造方向）、`docs/fluid_sync_implementation_plan.md`（流体同步 + 管线优化实施计划——已实施）。
> 未执行：`docs/ae2_permission_analysis.md` / `ae2_permission_handling.md`（AE2 权限）、`docs/storage_variant_display_plan.md`（变体平铺显示——保持 itemId 聚合行）。

---

## 一、架构总览

**旧链路（已移除）**：客户端请求 → 服务端全量构建页面 → 页面返回（往返延迟 + 全量重建 + 30s 脏轮询）。

**新链路（当前）**：服务端容器级推送 → 客户端仓库聚合 → 本地查询（零网络延迟）。

```
服务端                                    客户端
─────────────────────                    ─────────────────────
RtsStorageSyncService.tick()            ClientStorageRepository
  → StorageCache.update() 变更检测         → SyncFragmentCollector（分片收集）
    → ContainerSyncState（revision 日志）   → 按容器应用变更
    → RtsStorageDeltaCollector            → 聚合索引增量维护
      → S2CRtsStorageSyncPayload          → dataVersion++ → StorageDataRefreshed 事件
        → 分包（>16KB）                    → StorageState 本地查询 → 网格显示
        → 发送到绑定玩家
```

**核心原则**：
- 纯新增优先：新协议/SPI/仓库全部为新增文件，上游代码零侵入
- 旧接口保留壳并**重定向**到新实现（兼容调用方，数据流走新模式）
- 二态容器：普通容器 = `slotIndex → stack`；键值存储 = `StableStackKey → long`

---

## 二、模块结构

```
rtsbuilding-api/src/main/java/.../api/storage/     ← 协议类型 + SPI（新增）
├── StableStackKey        变体稳定身份（typeId + byte[]，值语义 equals/hashCode）
├── ContainerKey          容器稳定身份（sourceType/dimension/pos/backpackUuid）
├── SlotChange/EntryChange 变更（sealed Change，绝对新值）
├── ContainerUpdate       sealed：SlotUpdate | EntryUpdate（base/newRevision）
├── Snapshot              全量快照条目（SlotSnapshot/EntrySnapshot）
├── ExtractResult         权威提取结果
├── StackKeyCodec         普通容器 key 编解码（两端一致）
├── StorageCache          缓存接口（update/snapshotAll/权威 IO/long 数量）
└── StorageCacheProvider  addon 接入 SPI

neoforge/.../server/storage/sync/                  ← 服务端推送管线（新增）
├── RtsStorageSyncService    注册/tick/节流/全量/soft stop/权威操作
├── ContainerSyncState       revision + 64 条变更日志（共享多播）
├── ContainerPlayerIndex     容器 → 绑定玩家索引
├── RtsStorageDeltaCollector  每玩家增量收集 + 分包发送
└── SlotStorageCache         普通容器兜底缓存（slot diff）

neoforge/.../network/sync/                          ← 协议包（新增）
├── S2CRtsStorageSyncPayload     容器更新 + 非容器区段 + 分片/进度
└── S2CRtsOperationFeedbackPayload 操作失败反馈

neoforge/.../client/storage/                        ← 客户端数据层（新增）
├── ClientStorageRepository  仓库（容器/聚合/消费指针/非容器区段/容器读取接口）
├── SyncFragmentCollector    分片收集（5s 超时兜底）
├── RtsClientStorageQueryEngine 本地查询（聚合行 + 变体行）
└── RtsSyncClientEvents      离开服务器清理

addon-beyonddimensions/                            ← BD 订阅化（新增/改造）
├── BdHandlerCache           新协议缓存（delta 订阅 + 现读绝对值）
└── RtsBeyondDimensionsAddon BdDirectItemHandler 订阅化 + provider 注册
```

---

## 三、协议设计

### 3.1 二态容器协议

| 容器类型 | 协议 | 变更单位 | 身份模型 |
|---|---|---|---|
| 普通容器（箱子/背包等） | Slot | `SlotChange(slotIndex, oldItemId, newItemId, newCount, prototype)` | `slotIndex → stack` |
| 键值存储（BD 等） | Entry | `EntryChange(key, newAmount, newCapacity, prototype)` | `StableStackKey → long` |

### 3.2 StableStackKey

```java
record StableStackKey(ResourceLocation typeId, byte[] serializedKey)
```
- typeId 区分 addon：`rts:vanilla` / `bd:item` / `ae2:key` / `rts:fluid` 等
- 客户端**不解码**字节，只存储/比较/原样回传
- 普通容器 key 由 `StackKeyCodec` 生成（count=1 栈的 NBT 文本），两端规则一致

### 3.3 版本机制（容器级 revision）

- `ContainerSyncState`：每容器客观 revision + 有界变更日志（默认 64 条）
- 增量包携带 `baseRevision + newRevision`；客户端 `appliedRevision != base` → 丢弃 + 请求该容器全量
- **全量约定**：`baseRevision = -1`（`FULL_SYNC_BASE`）→ 客户端无条件替换
- 日志超窗 → 该玩家该容器局部全量（无级联）

### 3.4 分包

- 阈值 16KB：整包序列化测大小，超限按容器贪心分片
- 分片字段：`(sessionId, totalSegments, segmentIndex)`；非容器区段放最后一片
- 客户端 5s 未收齐 → 丢弃 + `SyncFailed` + 自动请求全量

### 3.5 非容器区段

`linkedInfo` / `settings`（autoStore/bdNetwork/funnelEnabled）/ `quickSlots`（27 格）/ `guiBindings`（8 格）/ `funnel`（target）——各自 nullable，全量时全发、变更时增量。

---

## 四、服务端实现

### 4.1 RtsStorageSyncService

| 能力 | 说明 |
|---|---|
| 注册触发 | `RtsPageServiceImpl.requestPage` 末尾统一挂载（覆盖 onRtsEnabled / REQUEST_PAGE / 操作后刷新） |
| 注册分流 | 首次 → 注册 caches + 全量；已注册 → 容器集合比对（链接变化 → 重注册 + 全量；否则仅加速检测 → 增量续接） |
| 变更检测 | 每玩家自适应节流（1~20 tick）：有变更加速、连续空闲 40 次降频 |
| 多播 | `ContainerPlayerIndex` 按容器查询绑定玩家，各玩家按消费指针序列化窗口 |
| soft stop | 相机关闭 → 60 tick 低频维护；超 5 分钟懒释放 |
| 权威操作 | `LINKED_PICKUP`：先预算背包容量 → 跨缓存聚合提取 → 入包；失败回发反馈包 |

### 4.2 全量同步构建

- `snapshotAll()` 遍历缓存 → 转为 Change（base=-1）→ 携带进度（counted/named）分包发送
- **快照复用**：同 revision 且 1 秒内命中缓存，多玩家批量上线时构建只执行一次

### 4.3 变更检测缓存

| 缓存 | 变更检测 | 说明 |
|---|---|---|
| `SlotStorageCache`（内置兜底） | O(slots) 全槽 diff | 普通容器；key 用 StackKeyCodec |
| `BdHandlerCache`（addon） | O(Δ) delta 订阅 | 订阅只通知，读取时现读绝对值（coalesce） |

### 4.4 旧链路移除（服务端）

- `requestPage`：**不再构建/发送旧页面**（`RtsStoragePageBuilder.build` 移除），只保留浏览器状态更新 + 旧缓存注册（transfer 提取依赖）+ sync 挂载
- `markStorageViewDirty`：空实现（不再发 dirty 包）
- `ServerTickOrchestrator.tickMining`：移除 `pageDataVersion++` / `refreshPage`；保留旧缓存 tick（挂起作业恢复依赖）
- 页面构建链类保留（`RtsPageCore` 等）但不被调用

---

## 五、客户端实现

### 5.1 ClientStorageRepository（数据层，非 UI）

| 数据 | 说明 |
|---|---|
| `containers` | 二态容器数据（SlotContainerData / EntryContainerData） |
| `entryAmounts/entryCapacities/entryPrototypes` | 变体条目聚合（绝对值覆盖，饱和值条目级重算） |
| `aggregatedItems` | itemId 聚合索引（差值维护，索引服务） |
| `appliedRevision` | 各容器消费指针 |
| 非容器区段 | linkedInfo / settings / quickSlots / guiBindings / funnel |
| 容器读取接口 | `getContainerSlots/Entries/Entry/Slot`、`slotKeyAt`、`getContainerTotal` 等 |

生命周期：整个在线会话存活（开关 RTS 保留）；离开服务器 `clearAll()`（dataVersion 归零）。

### 5.2 查询引擎（RtsClientStorageQueryEngine）

- `queryAggregated`：**itemId 聚合行**（当前 UI 显示形态，总量 + 代表原型）——搜索/排序/分页全本地
- `query`（变体行，备用）：StableStackKey 粒度平铺
- 搜索含拼音匹配（`RtsPinyinSearch`）

### 5.3 事件体系

- 新增 10 个事件：`StorageDataRefreshed` / `ContainerItemsChanged` / `SyncProgress` / `SyncCompleted` / `SyncFailed` / `FullSyncRequired` / `OperationFeedback` / `OperationRejected` / `StorageDataCleared` / `RepositoryModeChanged`
- `StateEventBus` / `StateEventListener`：UI 订阅接口，`RtsClientKernel` 实现（纯扩展）

### 5.4 前端适配（重定向）

- `StorageState.applyStoragePage`：**忽略旧页面数据** → 直接 `refreshFromRepository`（repository 唯一数据源）
- `refreshFromRepository`：本地聚合查询填充条目 + **链接信息从仓库 linkedInfo 区段构建**（前端绑定渲染继续工作）
- `tickAutoRefresh`：脏轮询完全移除；`applyStorageDirty` 空实现
- `StorageModule`：订阅 `StorageDataRefreshed`/`SyncCompleted` 刷新、`FullSyncRequired` 自动全量

---

## 六、BD 订阅化改造

### 6.1 BdDirectItemHandler（旧链路视图）

- **移除** insert/extract/tryExtractItem 操作后的 `rebuildCache()` 全量遍历
- 构造时订阅 `subscribeDeltaWeak`（变更 key 集合）+ `subscribeAnyWeak`（结构性兜底）
- 读取路径（getSlots/getStackInSlot/getReportedCount/tryExtractItem）前置 `applyPendingChanges()`：逐 key 现读绝对值更新槽位视图（O(Δ)）
- 新增 `keyToSlot` 索引（O(1) 定位），`removeSlot` 重建索引
- 操作后手动入变更 key（防订阅漏事件）

### 6.2 BdHandlerCache（新协议缓存）

- 同样模式：delta 订阅只通知，`update()` 现读绝对值输出 EntryChange
- `snapshotAll` 全量遍历（仅全量 sync 时）；`release` 关闭订阅

---

## 七、数据流与更新条件

### 7.1 完整数据流

```
打开 RTS → onRtsEnabled → requestPage
  → sync 注册 + 全量推送（旧页面零发送）
  → 客户端 repository 建立 → StorageDataRefreshed → 本地查询 → 网格显示
操作（放置/提取/存入）→ alert 加速 → 下个扫描周期 delta 推送 → 客户端自动刷新
链接/设置变更 → requestPage → 容器集合变化检测 → 局部重注册 + 全量
搜索/排序/翻页 → 纯本地（零网络）
```

### 7.2 更新条件

| 触发点 | 条件 | 动作 |
|---|---|---|
| `requestPage`（旧链路统一入口） | 首次 | 注册 caches + 全量推送 |
| `requestPage` | 已注册 + 容器集合不变 | 加速检测（增量续接） |
| `requestPage` | 已注册 + 容器集合变化 | 重注册 + 全量 |
| sync tick | 自适应间隔（1~20 tick） | 变更检测 → delta 推送 |
| 基线断裂 | 玩家窗口超 64 条 | 该容器局部全量 |
| soft stop | 相机关闭 | 降频维护（60 tick） |
| 懒释放 | 关闭超 5 分钟 | 释放缓存 |
| BD 变更 | 任意线程订阅事件 | 变更 key 入集合，读取时应用 |
| 分片超时 | 客户端 5s 未收齐 | SyncFailed + 自动全量 |
| 离开服务器 | LoggingOut | clearAll（dataVersion 归零） |

---

## 八、配置（SyncConfig）

**服务端**（SERVER，NeoForge 自动同步到客户端）：

| 参数 | 默认 | 说明 |
|---|---|---|
| `syncPacketMtuThreshold` | 16384 | 分包阈值（字节） |
| `syncFragmentTimeoutMs` | 5000 | 分片超时（毫秒） |
| `syncChangeLogWindow` | 64 | 变更日志窗口 |
| `syncIdleTimeoutSeconds` | 300 | soft stop 懒释放超时 |
| `syncFullSnapshotCacheMs` | 1000 | 快照构建复用窗 |
| `syncMaxSegments` | 32 | 单次全量最大分片数 |

**客户端**（CLIENT，仅本地）：`syncRecipeBackgroundCompute`（true）、`syncSiNumberFormat`（true）。

---

## 九、构建与运行

- JDK：**21**（toolchain；系统默认 JDK 26 会使 Gradle 脚本引擎崩溃，需 `JAVA_HOME` 指向 JDK 17/21）
- `experiments/ui-experiment` 已从 `settings.gradle` 排除（上游实验模块引用 MC 客户端类但无依赖）
- 构建：`.\gradlew.bat build -x test`（首次建议 `clean`，避免旧产物残留导致 ServiceLoader 错误）

---

## 十、遗留与后续

| 项目 | 状态 |
|---|---|
| 流体同步（RtsFluidHandlerCache/RtsFluidAggregate） | ✅ **已实现**（`docs/fluid_sync_implementation_plan.md`）：`FluidTankStorageCache`（普通 tank）+ `BdFluidHandlerCache`（BD delta 订阅）+ `InternalFluidBufferCache`（内部缓冲）+ `FluidStorageCacheProvider` SPI |
| 推送管线后台化 + 容器级共享检测 | ✅ **已实现**（同计划）：主线程只读容器 + diff，后台线程序列化/分包/发送；每容器检测一次、多播按玩家窗口 |
| SyncConfig 全量接线 | ✅ **已实现**：MTU/分片超时/日志窗口/懒释放/快照复用窗/maxSegments/最大更新间隔（`syncMaxUpdateIntervalTicks`） |
| 容器可用性检测 | ✅ **已实现**：区块粒度 20 tick 检测；方块破坏自动解绑 + 提示；能力暂时失败 → invalid 标记（客户端链接列表警示） |
| 客户端聚合"基于容器的聚合"重构 | ✅ **已实现**：容器贡献 + 全局差值合并（修复全量替换 double count）+ `removeContainer` 精确扣减 |
| 客户端分类基础版 / recentEntries 推导 / SI 格式化统一 | ✅ 已实现 |
| 变体平铺显示（文档 5） | 未执行（保持 itemId 聚合行，当前实现已够用） |
| AE2 权限 accessFlags + SIMULATE 验证（文档 1/2） | 未执行 |
| 配方计算客户端化（ClientCraftableComputer） | 未执行（独立一期；依赖的 aggregatedItems 接口已保持兼容） |
| 上游旧前端残留文件（`panel/select`、`panel/container` 等） | 工作区存在无引用死代码，待清理 |
| 协议版本升级 `registrar("2")` + 删除旧页面类 | 未执行（新旧接口壳并存，数据流已全走新模式） |
