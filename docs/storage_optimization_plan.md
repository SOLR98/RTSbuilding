# 存储系统优化方案

## 概述

将当前的"请求-响应"式存储页面查询改造为**容器级推送 + 客户端缓存查询**架构，消除存储浏览时的网络往返延迟。

---

## 一、当前架构与问题

### 1.1 当前数据流

```
客户端操作（搜索/排序/翻页）
  → C2SRtsRequestStoragePagePayload
  → 服务端 RtsPageServiceImpl.buildPageNow()
    → RtsPageCore.build() 全量扫描所有 handler
    → 排序、过滤、分页
  → S2CRtsStoragePagePayload（完整页面）
  → 客户端替换整个页面数据
```

### 1.2 问题

| 问题 | 表现 |
|---|---|
| 往返延迟 | 每次搜索/排序/翻页都要等服务器响应 |
| 全量重建 | 即使只切一页，服务器仍从头扫描所有 handler |
| 脏轮询 | `S2CRtsStorageDirtyPayload` → 客户端等 30s 才重刷 |
| 页面冗余 | 页面数据中大量静态信息（链接列表、绑定、设置）随每次页面请求重复发送 |

---

## 二、目标架构

### 2.1 核心变更

```
替换前：客户端请求 → 服务端全量构建 → 页面返回
替换后：服务端推容器变更 → 客户端聚合 → 本地查询
```

### 2.2 数据流

```
初始链接/全量同步：
  服务端遍历所有 handler，为每个 handler 发送一个 CONTAINER_FULL_SYNC 包
  （含该 handler 的全部 slot 列表 + 元数据）
  客户端收到全量数据后首次聚合 → 展示

增量同步（每 tick 末）：
  服务端 tickUpdate() 检测到 handler 有变更
    → 对变更的 handler 构建 CONTAINER_DELTA 包（仅变更的 slot）
    → 合并同 tick 内所有变更到一个包中发送
  客户端收到增量包 → 更新本地聚合 → 自动刷新视图

客户端查询（搜索/排序/分类/翻页）：
  完全本地执行，不走网络
```

### 2.3 包结构

```
S2CRtsStorageSyncPayload {
  // 容器级变更
  containers: [
    {
      pos: BlockPos,                    // 容器位置
      handlerType: HandlerType,         // CHEST / AE2 / BD / BACKPACK / FUNNEL / INTERNAL
      fullSync: boolean,                // true=全量, false=增量
      slots: [
        {
          slotIndex: int,
          itemId: String,
          count: long,
          prototype: ItemStack,         // NBT 原型
          accessFlags: byte             // EXTRACTABLE=1, INSERTABLE=2
        }
      ],
      removedSlots: [int],              // 仅增量：被移除的 slot
      accessFlags: byte,                // 仅全量：handler 级权限基线
      displayName: String
    }
  ],
  // 非容器变更（全量时包含全部，增量时只包含变更）
  linkedInfo: [...],
  recentEntries: [...],
  quickSlots: [...],
  guiBindings: [...],
  funnelState: {...},
  settings: {
    autoStoreMinedDrops: boolean,
    useBdNetwork: boolean,
    funnelEnabled: boolean
  }
}
```

---

## 三、容器定义

### 3.1 容器分类

| 容器类型 | 来源 | slot 数 | 变更检测方式 |
|---|---|---|---|
| 普通容器 | 方块实体的 `IItemHandler`（箱子/抽屉/熔炉等） | 固定（1-256） | `RtsHandlerCache.update()` slot diff |
| BD 网络 | `BdDirectItemHandler` 包装的 `UnifiedStorage` | 物品种类数 | `subscribeDeltaWeak()` 订阅推送 |
| Backpack | 精妙背包 | 固定 | `RtsHandlerCache.update()` slot diff |
| 快速栏 | `RtsUiMemory` | 27 | 变更时标记 |
| GUI 绑定 | `RtsUiMemory` | 8 | 变更时标记 |
| 漏斗缓冲 | `FunnelState` | 动态 | 变更时标记 |
| 最近条目 | `RtsUiMemory` | 动态 | 变更时标记 |
| 内部流体 | 会话标志 | 1 | 变更时标记 |

### 3.2 容器标识

```java
record ContainerKey(
    UUID worldId,       // 维度
    BlockPos pos,       // 方块位置（虚拟容器用特殊值）
    ContainerType type  // 容器类型
)
```

BD 网络用虚拟 pos（`BlockPos.ZERO` + 维度），内部流体/快速栏等用枚举特殊 pos。

---

## 四、服务端变更

### 4.1 RtsHandlerCache 扩展

**当前**：`update()` 返回 `Set<String> changedItemIds`。

**改造后**：扩展为返回变更的 slot 详情：

```java
record SlotChange(int slotIndex, String itemId, long newCount, ItemStack newPrototype, boolean removed) {}

Set<SlotChange> update(IItemHandler handler);
```

`CachedSlot` 增加 `accessFlags` 字段，`update()` 时对新增物品做一次 SIMULATE 权限检查。

### 4.2 RtsAggregateStorage 扩展

**当前**：`tickUpdate()` 返回 `Set<String>` 变更 itemId。

**改造后**：

```java
// 新增：收集每个 handler 的变更详情
record HandlerDelta(ContainerKey key, List<SlotChange> slotChanges) {}

List<HandlerDelta> tickUpdate();
```

将变更按容器分组，供后续打包。

### 4.3 增量打包器（新增 RtsStorageDeltaCollector）

每 tick 收集所有变更，合并后发送：

```java
class RtsStorageDeltaCollector {
    private Map<ContainerKey, List<SlotChange>> pendingContainerChanges = new HashMap<>();
    private boolean linkedInfoChanged, recentChanged, slotsChanged, bindingsChanged, funnelChanged, settingsChanged;

    void collectHandlerDelta(ContainerKey key, List<SlotChange> changes);
    void markLinkedInfoDirty();
    void markRecentDirty();
    void markSlotDirty(int slot);
    void markBindingDirty(int binding);
    void markFunnelDirty();
    void markSettingDirty();

    /**
     * 在 tick 末调用，发送合并后的增量包。
     * 如果没有变更则跳过发送。
     */
    void flush(ServerPlayer player);
}
```

### 4.4 服务端现有类的保留/修改/删除

| 类 | 操作 | 原因 |
|---|---|---|
| `RtsPageServiceImpl` | 重写 | 不再处理页面请求，改为触发全量同步 |
| `RtsPageCore` | 删除 | 页面构建逻辑不再需要 |
| `RtsPageCache` | 删除 | 客户端缓存取代服务端页面缓存 |
| `RtsStoragePageRequestCoalescer` | 删除 | 不再需要请求合并 |
| `RtsPagePayloadFactory` | 删除 | 页面打包逻辑不再需要 |
| `RtsStoragePageBuilder` | 删除 | 页面构建不再需要 |
| `RtsPageSharedHelpers` | 部分迁移到客户端 | 搜索/排序/分类逻辑移到客户端 |
| `RtsPageTypes` | 删除或迁移到公共模块 | 条目类型定义可复用 |
| `RtsStorageTickService` | 保留并扩展 | 仍然是 tick 调度的核心，扩展为驱动 delta 收集 |
| `RtsHandlerCache` | 修改 | update() 返回 SlotChange 而不是 String |
| `RtsAggregateStorage` | 修改 | tickUpdate() 返回分 handler 的变更 |
| `RtsLinkedStorageResolver` | 保留 | 处理器解析逻辑不变 |
| `RtsLinkedHandlerResolutionService` | 保留 | 处理器解析逻辑不变 |
| `RtsStorageSession` | 保留 | 会话状态不变 |
| `RtsUiMemory` | 保留 | UI 内存状态不变，增加变更标记 |
| `RtsBindingHandlers` | 保留 | 链接操作逻辑不变，触发全量同步 |
| `RtsPageHandlers` | 修改 | 改为处理全量同步请求 |
| `RtsTransferHandlers` | 保留 | 物品转移逻辑不变 |
| `C2SRtsRequestStoragePagePayload` | 删除或保留备用 | 客户端不再主动请求页面 |

### 4.5 全量同步触发时机

| 事件 | 操作 |
|---|---|
| 玩家链接/解除链接存储 | 触发全量同步 |
| 玩家切换维度 | 触发全量同步（容器 Key 含 worldId） |
| 玩家打开存储面板 | 如果尚未同步或有脏标记，触发全量同步 |
| 玩家首次加入世界且已有链接存储 | 连接到相机视角后触发 |
| `C2SRtsRequestFullSyncPayload` | 客户端手动请求全量同步（备选方案） |

---

## 五、BD 订阅集成

### 5.1 当前问题

`BdDirectItemHandler` 每次 mutation 后调用 `rebuildCache()` 全量重建整个 slot 列表。由于 `RtsHandlerCache` 在 `update()` 时对整个 handler 做全量 diff（对比新旧 slot 列表），在大型 BD 网络中每次 mutation 都触发全量比对。

### 5.2 改造方案

利用 BD 的 `AbstractUnorderedStackHandler` 提供的订阅 API：

```java
// BdDirectItemHandler 中增加
private AutoCloseable deltaSub;
private AutoCloseable anySub;

void subscribeToChanges(UnifiedStorage storage) {
    // Delta 订阅：精确知道哪个 key 变了、变多少
    deltaSub = storage.subscribeDeltaWeak(this, (key, size, isInsert) -> {
        // 收到变更事件
        // size = 变化量（正=插入，负=提取）
        // isInsert = true: 存入, false: 取出
        pendingDeltas.add(new DeltaEvent(key, size, isInsert));
    });
    // Any 订阅：兜底，标记需要全量重建
    anySub = storage.subscribeAnyWeak(this, (self) -> {
        self.markFullRebuildNeeded();
    });
}

// 在 getSlots() / getStackInSlot() 等读取方法前应用待处理变更
void applyPendingDeltas() {
    for (DeltaEvent event : pendingDeltas) {
        int slotIndex = findOrCreateSlot(event.key());
        long oldCount = counts.get(slotIndex);
        long newCount = event.isInsert()
            ? oldCount + event.size()
            : oldCount - event.size();
        if (newCount <= 0) {
            removeSlot(slotIndex);
        } else {
            counts.set(slotIndex, newCount);
        }
        this.changedSlots.add(slotIndex);
    }
    pendingDeltas.clear();
}
```

### 5.3 RtsHandlerCache 适配

BD 容器在 `RtsHandlerCache.update()` 中不再需要全量 slot diff，只需轮询 `BdDirectItemHandler.hasChanges()` 并收集变更的 slot：

```java
// RtsHandlerCache 中对 BD 的特殊路径
if (handler instanceof HasChangeTracking hct) {
    if (!hct.hasChanges()) return Set.of();
    return hct.drainChanges();  // 直接返回已记录的变更
}
```

---

## 六、Backpack 集成

精妙背包作为 `IItemHandler` 接入，处理方式同普通容器：

| 方面 | 处理 |
|---|---|
| 容器标识 | `(dimension, pos, backpackUuid)` |
| 变更检测 | `RtsHandlerCache.update()` slot diff |
| 全量同步 | 发送全部 slot |
| 增量同步 | 发送变更 slot |

**注意**：背包的 `IItemHandler` 是动态解析的（`RtsBackpackCompat.openBackpack(uuid, itemId, player)`），需要确保容器 key 稳定性。

---

## 七、客户端变更

### 7.1 StorageStateManager 改造

**当前**：持有单页数据（`storageEntries`, `fluidEntries` 等）。

**改造后**：持有全量数据仓库：

```java
class ClientStorageRepository {
    // 容器级数据
    Map<ContainerKey, ContainerData> containers = new HashMap<>();

    // 聚合索引（从容器数据派生）
    Map<String, AggregatedEntry> aggregatedItems = new HashMap<>();  // itemId → 总数量 + 权限
    Map<String, AggregatedFluid> aggregatedFluids = new HashMap<>(); // fluidId → 总量/容量

    // 辅助索引
    Map<String, ContainerKey> itemToContainer;    // itemId → 所属容器（用于操作定位）
    List<String> categories;
    List<RecentEntry> recentEntries;

    // 非容器状态
    QuickSlotState quickSlots;
    BindingState guiBindings;
    FunnelState funnel;
    SettingsState settings;
}
```

### 7.2 客户端查询引擎（RtsClientStorageQueryEngine）

```java
class RtsClientStorageQueryEngine {
    // 搜索
    List<AggregatedEntry> search(String query, String category, RtsStorageSort sort, boolean ascending);

    // 分页
    PageResult page(List<AggregatedEntry> all, int page, int pageSize);

    // 搜索逻辑复用现有 RtsPinyinSearch + matchesLocalizedSearch
    // 排序逻辑从 RtsPageSharedHelpers 移植
}
```

所有操作 O(n) 扫描本地 HashMap，**零网络延迟**。

### 7.3 增量包应用

```java
class StorageStateManager {
    void applySyncPayload(S2CRtsStorageSyncPayload payload) {
        for (var containerUpdate : payload.containers()) {
            ContainerKey key = toContainerKey(containerUpdate);
            if (containerUpdate.fullSync()) {
                // 全量：替换该容器的所有 slot
                containers.put(key, new ContainerData(containerUpdate.slots()));
            } else {
                // 增量：只更新变更的 slot
                ContainerData existing = containers.get(key);
                if (existing == null) {
                    // 安全兜底：如果客户端还没有该容器的数据，按全量处理
                    containers.put(key, new ContainerData(containerUpdate.slots()));
                } else {
                    for (var slot : containerUpdate.slots()) {
                        existing.updateSlot(slot);
                    }
                    for (int removedSlot : containerUpdate.removedSlots()) {
                        existing.removeSlot(removedSlot);
                    }
                }
            }
        }
        // 应用非容器变更
        applyNonContainerChanges(payload);
        // 重建聚合索引
        rebuildAggregation();
        // 通知 UI 刷新
        revision++;
        notifyListeners();
    }
}
```

### 7.4 操作定位

当玩家点击 UI 中的某个物品进行操作时，客户端需要知道该找哪个容器执行 IO。通过 `itemToContainer` 反向索引定位：

```java
// 客户端发起提取请求
void requestPickup(AggregatedEntry entry, int amount) {
    ContainerKey containerKey = itemToContainer.get(entry.itemId());
    if (containerKey == null) {
        // 可能有多个容器包含该物品，向服务端发通用请求
        sendGenericPickup(entry.itemId(), amount);
    } else {
        // 精确定位到容器
        sendContainerPickup(containerKey, entry.itemId(), amount);
    }
}
```

---

## 八、非容器类数据的增量同步

### 8.1 数据分类

| 数据 | 同步方式 | 备注 |
|---|---|---|
| 容器内容 | 容器级全量/增量 | 核心变更 |
| 链接信息 | 链接/解除链接时全量 | 变更频率低 |
| 最近条目 | 每次操作后增量 | `session.uiMemory.recordRecentItem()` 时标记 |
| 快速栏 | 设置时增量 | 变更频率低 |
| GUI 绑定 | 设置时增量 | 变更频率低 |
| 漏斗状态 | 开关/缓冲变更时增量 | 变更频率中 |
| 设置 | 变更时增量 | `autoStore`/`bdNetwork`/`funnelEnabled` |

### 8.2 合并策略

所有非容器变更同样由 `RtsStorageDeltaCollector` 收集，在同一 tick 的增量包中发送。

```java
// 设置变更
record SettingChange(String key, Object value) {}

// 最近条目变更
record RecentEntryChange(String itemId, long amount, long capacity, byte kind) {}

// 快速栏变更
record QuickSlotChange(int slot, String itemId, ItemStack preview) {}
```

---

## 九、分包与可靠性

### 9.1 大包处理

当单个增量包超过 MTU（约 32KB），拆分为多个分片：

```java
// 分包结构
S2CRtsStorageSyncPayload {
    int sequenceNumber;       // 序号
    int totalSegments;        // 总分片数
    int segmentIndex;         // 当前分片索引
    // ... 其他字段不变
}
```

客户端收集全部分片后统一应用。

### 9.2 可靠性

| 场景 | 处理 |
|---|---|
| 丢包 | 客户端在下一个增量包到达时检测到序列号不连续，主动请求全量同步 |
| 超时 | 客户端 5 秒内未收到任何增量包，主动请求全量同步 |
| 跨维度 | 维度变更时全量同步，旧维度容器数据保留作为备选 |
| 玩家登出/登入 | 重新全量同步 |

---

## 十、兼容性

### 10.1 向后兼容

| 方面 | 处理 |
|---|---|
| 旧客户端连接新服务端 | 服务端检测客户端版本，回退到请求-响应模式 |
| 新客户端连接旧服务端 | 客户端检测到无增量包，自动启用请求-响应模式 |
| 过渡期 | 服务端同时支持两种模式，`S2CRtsStoragePagePayload` 和 `S2CRtsStorageSyncPayload` 并存 |

### 10.2 协议版本

在 `RtsPayloadRegistrar` 中增加协议版本协商：

```java
registrar = event.registrar("2");  // 新协议版本
```

---

## 十一、预期效果

| 指标 | 当前 | 改造后 |
|---|---|---|
| 搜索延迟 | 50-200ms（RTT + 服务端构建） | <1ms（本地 HashMap） |
| 翻页延迟 | 50-200ms | <1ms |
| 排序切换延迟 | 50-200ms | <1ms |
| 分类筛选延迟 | 50-200ms | <1ms |
| 网络流量（浏览时） | 每次操作约 2-10KB | 仅发送增量（约 0.1-1KB/tick） |
| UI 刷新延迟（变更后） | 最长 30s（脏轮询） | 下个 tick（约 50ms） |
| 服务端负载（浏览时） | 每次操作触发全量扫描 | 仅在初始/增量时扫描 |
