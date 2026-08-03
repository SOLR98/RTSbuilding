# AE2 权限处理方案

## 概述

本文档说明在容器级推送架构下，如何预检 AE2 的权限信息并将其编码进容器包，使客户端能正确区分可操作与不可操作的物品。

---

## 一、预检查能力分析

### 1.1 通过 Grid 连接时已知的信息

RTS 通过 `IN_WORLD_GRID_NODE_HOST` 能力获取 `IStorageService`，此时可直接预检：

| 预检来源 | 获取方式 | 说明 |
|---|---|---|
| `getCachedInventory()` | `storageService.getCachedInventory()` | 已通过 `MEInventoryHandler.getAvailableStacks()` 过滤，默认配置下=可提取物品全集 |
| Storage Bus 配置 | 通过 `grid.getNodes()` 遍历各 `IGridNode`，查询 `IStorageProvider` | 可读每个 storage bus 的 `ACCESS`、`FILTER_ON_EXTRACT`、`STORAGE_FILTER`、`priority` |
| `allowExtraction` / `allowInsertion` | `MEInventoryHandler` 的访问限制 | 从 `ACCESS` 设置派生 |
| `partitionList`（白/黑名单） | `MEInventoryHandler` 的过滤配置 | 列出允许/禁止的物品 |
| `filterAvailableContents` | `FILTER_ON_EXTRACT` × `STORAGE_FILTER` 组合结果 | 决定 `getAvailableStacks()` 是否过滤 |
| 可写总线存在性 | 是否有 `ACCESS != READ_ONLY` 的 storage bus | 决定该 AE2 网络是否支持存入 |

### 1.2 必须通过 SIMULATE 验证的

| 验证项 | 原因 | 方案 |
|---|---|---|
| 安全终端对特定玩家的限制 | 安全检查在 cell handler 内部，`getAvailableStacks()` 不触发 | `extract(SIMULATE)` / `insert(SIMULATE)` 验证 |
| 模糊匹配 + NBT 变体 | filter 可能模糊匹配，但具体变体是否存在需要实际查找 | `extract(SIMULATE)` 验证 |
| 外部容器运行时状态 | storage bus 可能缓存了旧状态 | `extract(SIMULATE)` 验证 |

---

## 二、权限信息在容器包中的编码

### 2.1 三级权限标记

每个容器包中的 slot 条目携带 `accessFlags`：

```java
byte accessFlags;
// 位定义
byte ACCESS_EXTRACTABLE = 1;  // bit 0: 可提取
byte ACCESS_INSERTABLE  = 2;  // bit 1: 可存入
byte ACCESS_CLASSIFIED  = 4;  // bit 2: 已验证（非乐观标记）
```

### 2.2 权限状态表

| 状态 | extractable | insertable | classified | 含义 | 何时设置 |
|---|---|---|---|---|---|
| 乐观全部 | 1 | 1 | 0 | 默认，未验证 | 初始全量同步时 |
| 可提取 | 1 | 0 | 1 | 仅可提取 | SIMULATE 验证后 |
| 可存入 | 0 | 1 | 1 | 仅可存入 | SIMULATE 验证后 |
| 双向 | 1 | 1 | 1 | 可提取和存入 | SIMULATE 验证后 |
| 拒绝 | 0 | 0 | 1 | 不可操作 | SIMULATE 验证后 |

### 2.3 Handler 级权限基线

handler 级别的 `accessFlags` 提供该 handler 内所有物品的基础权限。slot 级别的 `accessFlags` 覆盖 handler 级别（与运算）。

| Handler 状态 | 基线 | 含义 |
|---|---|---|
| 有可写 storage bus | INSERTABLE | 允许对该 handler 执行插入 |
| 无可写 storage bus | — | 对该 handler 的所有插入标记拒绝 |
| 有可读 storage bus | EXTRACTABLE | 允许对该 handler 执行提取 |
| `filterAvailableContents=true` | 列表默认全为 EXTRACTABLE\|INSERTABLE | 可见即可操作 |
| `filterAvailableContents=false` | 列表默认全为 EXTRACTABLE\|INSERTABLE\|CLASSIFIED=0 | 乐观，需要验证 |

---

## 三、具体预检流程

### 3.1 连接时的配置扫描

在 `Ae2NetworkItemHandler` 初始化时（`RtsAe2Compat.createNetworkItemHandler()` 中），增加配置扫描：

```java
// Ae2NetworkItemHandler 构造时
void scanGridConfiguration() {
    Object grid = resolveGrid(storageService);
    if (grid == null) return;

    this.hasWritableBus = false;
    this.hasReadableBus = false;
    this.globalFilterAvailableContents = true;  // 默认

    for (Object node : getGridNodes(grid)) {
        Object provider = getNodeService(node, IStorageProvider.class);
        if (provider instanceof StorageBusPart bus) {
            AccessRestriction access = bus.getConfigManager().getSetting(Settings.ACCESS);
            if (access == AccessRestriction.READ_WRITE || access == AccessRestriction.WRITE_ONLY)
                this.hasWritableBus = true;
            if (access == AccessRestriction.READ_WRITE || access == AccessRestriction.READ_ONLY)
                this.hasReadableBus = true;

            boolean filterOnExtract = bus.getConfigManager().getSetting(Settings.FILTER_ON_EXTRACT) == YesNo.YES;
            boolean extractableOnly = bus.getConfigManager().getSetting(Settings.STORAGE_FILTER) == StorageFilter.EXTRACTABLE_ONLY;
            if (!(extractableOnly && filterOnExtract))
                this.globalFilterAvailableContents = false;
        }
    }

    // 设置 handler 级权限基线
    if (!hasWritableBus) this.handlerBaseFlags &= ~ACCESS_INSERTABLE;
    if (!hasReadableBus) this.handlerBaseFlags &= ~ACCESS_EXTRACTABLE;
}
```

**注意**：上述代码假设 RTS 能通过反射获取 `grid.getNodes()` 和 `StorageBusPart`。如果反射层级过深或 `StorageBusPart` 不暴露，可以降级为基于 `getCachedInventory()` 的推断。

### 3.2 全量同步时的逐物品验证

在构建全量容器包时，对每个条目做 SIMULATE：

```java
void buildFullSyncSlots(IActionSource source, List<SlotEntry> output) {
    KeyCounter inventory = storageService.getCachedInventory();
    // handler 级基线
    byte handlerFlags = computeHandlerFlags();

    for (var entry : inventory) {
        AEKey key = entry.getKey();
        long amount = entry.getLongValue();

        byte slotFlags = handlerFlags;  // 从基线开始

        // 如果基线中某位为 0，跳过验证
        if ((slotFlags & ACCESS_EXTRACTABLE) != 0) {
            long simExtract = storageService.getInventory().extract(key, 1, SIMULATE, source);
            if (simExtract <= 0) slotFlags &= ~ACCESS_EXTRACTABLE;
        }
        if ((slotFlags & ACCESS_INSERTABLE) != 0) {
            long simInsert = storageService.getInventory().insert(key, 1, SIMULATE, source);
            if (simInsert <= 0) slotFlags &= ~ACCESS_INSERTABLE;
        }

        slotFlags |= ACCESS_CLASSIFIED;  // 标记已验证
        output.add(new SlotEntry(itemIdOf(key), amount, prototypeOf(key), slotFlags));
    }
}
```

**成本分析**：

| 物品数 | SIMULATE 次数 | AE2 内部操作 | 预估耗时 |
|---|---|---|---|
| 200 | 400 | 400 次 HashMap lookup + 链表遍历 | <0.5ms |
| 1000 | 2000 | ~2000 次 | ~1ms |
| 5000 | 10000 | ~10000 次 | ~5ms |

仅在玩家链接/首次打开存储面板时触发一次。日常游玩的增量同步中只有零星物品需要重检。

### 3.3 增量同步时验证

增量同步中只会出现新出现的物品或数量归零的物品。对新物品走同样的 SIMULATE 验证路径，通常每次 1-5 个物品：

```java
void buildDeltaSlots(IActionSource source, List<SlotChange> changes, List<SlotEntry> output) {
    for (var change : changes) {
        byte slotFlags = computeHandlerFlags();
        if (change.newCount() > 0 && (slotFlags & (ACCESS_EXTRACTABLE | ACCESS_INSERTABLE)) != 0) {
            // 只对新增/数量为正的物品做验证
            AEKey key = keyOf(change.itemId());
            long simExtract = storageService.getInventory().extract(key, 1, SIMULATE, source);
            long simInsert = storageService.getInventory().insert(key, 1, SIMULATE, source);
            if (simExtract <= 0) slotFlags &= ~ACCESS_EXTRACTABLE;
            if (simInsert <= 0) slotFlags &= ~ACCESS_INSERTABLE;
        } else {
            slotFlags = 0;  // 数量归零的物品标记不可操作
        }
        slotFlags |= ACCESS_CLASSIFIED;
        output.add(new SlotEntry(change.itemId(), change.newCount(), change.newPrototype(), slotFlags));
    }
}
```

---

## 四、特殊场景处理

### 4.1 安全终端拒绝

SIMULATE 模式下，安全终端会正常检查 `IActionSource`。如果玩家被安全终端拒绝：

```java
// 底层 cell handler 内部
long cellExtract = cell.extract(key, 1, SIMULATE, source);
// 如果 player 无权限 → IActionSource 中的 player 不通过安全检查 → 返回 0
```

结果 `slotFlags` 中对应位被清除，客户端直接看到该物品不可提取，不会出现"能看到拿不到"。

### 4.2 多 Storage Bus 权限不一致

例：Bus A（高优先级）白名单允许钻石，Bus B（低优先级）不过滤。

SIMULATE 走 `NetworkStorage.extract()`，它按优先级遍历所有 handler：

```java
// NetworkStorage.extract():
// 高优先级 handler（Bus A）先尝试 → 钻石在白名单中 → 返回可提取
```

结果正确：钻石标记为可提取。

反转例：Bus A（高优先级）黑名单禁止钻石，Bus B（低优先级）允许：

```java
// Bus A 先尝试 → 黑名单拒绝 → 返回 0
// Bus B 后尝试 → 允许 → 返回可提取
```

结果也正确：钻石标记为可提取（至少有一个 handler 允许）。

**安全终端的特殊情况**：如果个别 cell 被安全终端限制但其他未限制，`NetworkStorage` 的遍历会跳过被限制的 handler（返回 0），继续尝试下一个 handler，**最终结果只反映玩家实际可达的权限聚合**。

### 4.3 虚空卡

虚空卡导致 `insert()` 吞掉剩余物品，`SIMULATE` 模式也会吞：

```java
// MEInventoryHandler.java:85-86
final var inserted = super.insert(what, amount, mode, source);
return this.voidOverflow ? amount : inserted;
```

SIMULATE 时 `mode = SIMULATE`，`amount = 1`：
- 正常 handler：`inserted = 1` → 返回 1（可插入）
- 虚空 handler：`voidOverflow = true` → 无论实际插入多少都返回 `amount`（1）

**结果**：虚空 handler 不影响权限判定，SIMULATE 正确返回可插入。

### 4.4 外部容器 ExtractOnly 标记

`ExternalStorageFacade` 的 `extractableOnly` 标记已反映在 `getAvailableStacks()` 中：

```java
// ExternalStorageFacade.ItemHandlerFacade.java:248-257
if (extractableOnly) {
    if (handler.extractItem(i, 1, true).isEmpty()) {
        if (handler.extractItem(i, stack.getCount(), true).isEmpty()) continue;
    }
}
```

外部容器中不可提取的 slot 已经在 `getCachedInventory()` 中被排除，不会出现在容器包中，SIMULATE 路径无需特殊处理。

---

## 五、权限缓存与失效

### 5.1 缓存生命周期

权限验证结果随 `RtsHandlerCache` 的 slot 数据一起缓存：

```java
// CachedSlot 扩展
record CachedSlot(String itemId, Item item, long count, ItemStack fullStack, byte accessFlags) {}
```

缓存失效时机：

| 事件 | 触发 | 处理 |
|---|---|---|
| Storage bus 配置变更 | `IStorageProvider.requestUpdate()` → 服务端 remount | 标记该 handler 全量同步 |
| 网络变化（方块增删） | `onNeighborChanged` / cap invalidation | handler 重建 |
| 安全终端配置变更 | 无直接 AE2 事件 | 下次全量同步时重新验证 |
| 玩家切换 | 不同的 IActionSource | 每个玩家的 handler 实例不同，各自缓存 |

### 5.2 AE2 缓存失效的检测

AE2 的 `StorageService` 在 storage bus remount 后调用 `invalidateCache()`，将 `cachedStacksNeedUpdate` 置为 true。RTS 可以通过以下方式感知：

```java
// 在 ensureFreshSnapshot() 中增加版本号检测
if (this.snapshotStale || this.cachedInventoryVersion != lastSeenVersion) {
    refreshSnapshotCached();
    this.lastSeenVersion = this.cachedInventoryVersion;
    // 版本号变化 → 权限缓存需要重建
    invalidatePermissionCache();
}
```

**如果 AE2 不暴露版本号**，可以用快照内容的 checksum（`KeyCounter` 的条目数 + 内容 hash）做简化版本检测。或者直接信任 AE2 的通知链：storage bus 在 `onConfigurationChanged()` 时调用 `scheduleUpdate()` → `updateTarget()` → `remountStorage()` → `IStorageProvider.requestUpdate()` → `StorageService.refreshNodeStorageProvider()` → `ProviderState.update()`（unmount + mount），触发 `invalidateCache()`。当 `getCachedInventory()` 下次被调用时返回新数据。RTS 的 `ensureFreshSnapshot()` 周期性地读 `getCachedInventory()`，自然能感知。

---

## 六、客户端行为

### 6.1 权限状态展示

根据 `accessFlags`，客户端 UI 展示不同状态：

| accessFlags | 展示 | 操作按钮 |
|---|---|---|
| `EXTRACTABLE` | 正常显示 | 可点击提取 |
| `INSERTABLE` | 正常显示 | 可点击存入 |
| `EXTRACTABLE \| INSERTABLE` | 正常显示 | 两者可点 |
| 无标记（0） | 灰色/半透明 | 不可点击，hover 提示"权限不足" |
| `CLASSIFIED=0`（未验证） | 正常显示，右上角小点标记"待确认" | 可点击，IO 成功后确认权限 |

### 6.2 权限确认请求

客户端收到 `CLASSIFIED=0` 的物品，用户尝试操作时：

```
客户端操作 → C2SRtsPermissionConfirmPayload(itemId, containerKey)
服务端做 SIMULATE → S2CRtsPermissionResultPayload(itemId, accessFlags)
客户端更新缓存
```

或直接走正常的 IO 流程，成功/失败后推断权限。

考虑到 `CLASSIFIED=0` 只在初始全量同步中出现（增量同步中已验证），且 IO 请求本身就能验证权限，**不需要单独的权限确认请求**。客户端通过对 IO 结果的反馈更新本地 `accessFlags` 即可：

```java
// IO 成功后
localAccessFlags.put(itemId, EXTRACTABLE | INSERTABLE);
// IO 失败后（返回 0）
localAccessFlags.put(itemId, 0);
```

---

## 七、总体集成路径

### 7.1 代码变更清单

| 文件 | 操作 | 变更内容 |
|---|---|---|
| `compat/ae2/RtsAe2Compat.java` | 修改 `Ae2NetworkItemHandler` | 增加 `scanGridConfiguration()`, 权限缓存, SIMULATE 验证, slot 携带 `accessFlags` |
| `server/storage/cache/RtsHandlerCache.java` | 修改 `CachedSlot` | 增加 `accessFlags` 字段 |
| `server/storage/cache/RtsHandlerCache.java` | 修改 `update()` | 新增物品时触发 SIMULATE 权限验证 |
| `network/builder/` | 新增/修改容器包条目 | slot 数据结构增加 `accessFlags` |
| `client/controller/StorageStateManager.java` | 修改数据仓库 | 存储每个 item 的 `accessFlags` |
| `client/screen/storage/` | 修改 UI | 根据 `accessFlags` 控制按钮状态和显示样式 |

### 7.2 验证方式

| 测试 | 验证内容 |
|---|---|
| 默认配置 storage bus | 所有物品标记 `EXTRACTABLE \| INSERTABLE` |
| `ACCESS=READ_ONLY` 的 bus | 全 handler 标记 `EXTRACTABLE`（无可写） |
| `ACCESS=WRITE_ONLY` 的 bus | 全 handler 标记 `INSERTABLE`（无可读） |
| 白名单 bus | 未在白名单中的物品在 `getCachedInventory()` 中已不可见，无需验证 |
| 黑名单 bus | 在黑名单中的物品不可提取 |
| 安全终端限制 | 被安全终端拒绝的 cell 中的物品标记不可操作 |
| `voidOverflow=true` | 不影响插入权限判定 |
| `filterAvailableContents=false` | handler 基线含 `CLASSIFIED=0`，客户端等待验证 |
| 多 bus 混合 | 权限取并集 |
