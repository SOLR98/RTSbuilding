# AE2 权限系统分析：容器级推送方案的风险与对策

## 概述

RTSbuilding 的容器级推送方案需要将服务端的存储内容推送到客户端进行缓存查询。AE2 的权限系统导致**查询可见性与 IO 实际可达性之间存在不一致**，这是方案设计中必须解决的核心风险。

---

## 一、AE2 权限架构（四层模型）

### 第 1 层：Storage Bus 级权限（MEInventoryHandler）

每个 storage bus 在 `StorageBusPart.updateTarget()` 中创建一个 `MEInventoryHandler`，叠加以下配置：

| 配置项 | 来源 | 影响查询 | 影响 IO |
|---|---|---|---|
| `Settings.ACCESS` | storage bus GUI | 见下 | ✅ |
| `Settings.FILTER_ON_EXTRACT` | storage bus GUI | ✅ | ✅ |
| `Settings.STORAGE_FILTER` | storage bus GUI | ✅ | ✅ |
| `partitionList` | 过滤槽配置 | ✅ | ✅ |
| `FuzzyMode` | 模糊卡 | ✅ | ✅ |
| `VoidOverflow` | 虚空卡 | ❌ | ✅ |

#### 1.1 ACCESS（访问限制）

```java
// StorageBusPart.java:384
this.handler.setAccessRestriction(getConfigManager().getSetting(Settings.ACCESS));
```

`MEInventoryHandler` 将其映射为 `allowExtraction` / `allowInsertion` 两个布尔值：

| 设置值 | allowExtraction | allowInsertion |
|---|---|---|
| `READ_WRITE` | true | true |
| `READ_ONLY` | true | false |
| `WRITE_ONLY` | false | true |
| `NO_ACCESS` | false | false |

#### 1.2 FILTER_ON_EXTRACT + STORAGE_FILTER（提取过滤，最关键）

```java
// StorageBusPart.java:392-393
boolean filterOnExtract = getConfigManager().getSetting(Settings.FILTER_ON_EXTRACT) == YesNo.YES;
this.handler.setExtractFiltering(filterOnExtract, isExtractableOnly() && filterOnExtract);
```

**这是整个权限系统中最重要的组合配置**，决定了 `getAvailableStacks()` 返回什么内容：

| FILTER_ON_EXTRACT | STORAGE_FILTER | filterAvailableContents | 表现 |
|---|---|---|---|
| YES | EXTRACTABLE_ONLY（默认） | true | 仅显示可提取的物品。这是最安全、最一致的模式 |
| YES | ALL | false | 显示全部，但提取时按白/黑名单过滤 |
| NO | 任意 | false | **显示全部，但可能不可提取 → IO 失败** |

对应 `MEInventoryHandler.getAvailableStacks()` 的行为：

```java
// MEInventoryHandler.java:99-126
public void getAvailableStacks(KeyCounter out) {
    if (!this.filterAvailableContents) {
        super.getAvailableStacks(out);        // 不过滤
    } else {
        if (!this.allowExtraction) return;    // 不可提取 → 不显示
        for (var entry : getDelegate().getAvailableStacks()) {
            if (canExtract(entry.getKey())) { // 只显示可通过列表过滤的
                out.add(entry.getKey(), entry.getLongValue());
            }
        }
    }
}
```

#### 1.3 PartitionList（分区列表）

过滤槽配置（基础 18 槽 + 每个容量卡 +9 槽）：

```java
// StorageBusPart.java:423-434
private IPartitionList createFilter() {
    var filterBuilder = IPartitionList.builder();
    if (isUpgradedWith(AEItems.FUZZY_CARD)) {
        filterBuilder.fuzzyMode(this.getConfigManager().getSetting(Settings.FUZZY_MODE));
    }
    var slotsToUse = 18 + getInstalledUpgrades(AEItems.CAPACITY_CARD) * 9;
    for (var x = 0; x < config.size() && x < slotsToUse; x++) {
        filterBuilder.add(config.getKey(x));
    }
    return filterBuilder.build();
}
```

配合 `IncludeExclude.WHITELIST`（默认）或 `BLACKLIST`（反转卡），控制：
- **显示哪些物品**（只对 `filterAvailableContents=true` 时有效）
- **可提取/插入哪些物品**

---

### 第 2 层：网络聚合层（NetworkStorage）

`NetworkStorage` 是一个纯聚合器，不做权限检查：

```java
// NetworkStorage.java:204-219
public void getAvailableStacks(KeyCounter out) {
    for (var i : this.priorityInventory.values()) {
        for (var j : i) {
            j.getAvailableStacks(out);  // 委托给各 MEInventoryHandler
        }
    }
}
```

**这意味着最终返回的内容是每个 `MEInventoryHandler` 各自 `getAvailableStacks()` 的并集。**

---

### 第 3 层：服务缓存层（StorageService）

```java
// StorageService.java:109-145
private void updateCachedStacks() {
    storage.getAvailableStacks(cachedAvailableStacks);  // ← 调用 NetworkStorage
    for (var entry : cachedAvailableStacks) {
        if (newAmount != cachedAvailableAmounts.getLong(what))
            postWatcherUpdate(what, newAmount);  // ← 通知 watcher
    }
}
```

**RTS 当前通过 `getCachedInventory()` 读取的就是这个缓存。** 推送通知也基于这个缓存。

---

### 第 4 层：安全终端（ISecurity）

`IActionSource` 携带操作者身份：

```java
IActionSource.ofPlayer(player)      // 玩家身份
IActionSource.ofMachine(machine)    // 机器身份
```

安全终端的权限检查是**不对称的**：

| 操作 | 是否传递 IActionSource | 是否触发安全检查 |
|---|---|---|
| `getAvailableStacks()` | 不传递 | ❌ 不检查 |
| `insert()` | 传递 | ✅ 检查 |
| `extract()` | 传递 | ✅ 检查 |

**安全检查不在 `MEInventoryHandler` 层，而在底层的 cell handler / storage component 内部。这意味着 `MEInventoryHandler` 报告可提取，但底层安全终端可能拒绝玩家的提取请求。**

---

## 二、"可见但不可操作"的场景分析

### 场景 1：FILTER_ON_EXTRACT = NO

**触发条件**：用户在 storage bus GUI 中将 `FILTER_ON_EXTRACT` 设为 NO。

**权限状态**：
- `filterAvailableContents = false`
- `getAvailableStacks()` 返回所有物品，不经过 `canExtract()` 过滤
- `extract()` 仍然受 `allowExtraction` + `partitionList` 限制

**表现**：
```
getCachedInventory() 显示: 圆石 x64, 铁锭 x64, 钻石 x64
尝试 extract(钻石): 返回 0 → IO 失败
```

**原因**：用户手动配置导致查询路径和 IO 路径的过滤规则不一致。

**发生率**：常见。许多玩家不理解 `FILTER_ON_EXTRACT` 的含义，随意修改。

---

### 场景 2：安全终端（Security Terminal）权限限制

**触发条件**：AE2 网络中有安全终端，且玩家没有对应 storage cell 的访问权限。

**权限状态**：
- `getAvailableStacks()`：不传 `IActionSource`，安全终端不介入 → 全部可见
- `extract()`：传了 `IActionSource.ofPlayer(player)`，安全终端检查 → 拒绝

**表现**：
```
玩家 A 看到网络中有"神秘锭 x1024"
尝试提取 → 安全终端返回 0
玩家 A 无法理解为什么"能看到却拿不到"
```

**原因**：AE2 的安全检查只在 IO 时触发，查询路径完全跳过。

**发生率**：高。服务器中常见的权限管理场景。

---

### 场景 3：多个 Storage Bus 权限不一致

**触发条件**：网络中有多个 storage bus，配置不同：

```
Storage Bus A（优先 10）: 白名单限定圆石 + 铁锭, ACCESS=READ_WRITE
Storage Bus B（优先 0）:  不过滤, ACCESS=WRITE_ONLY
```

**权限状态**：
- `getAvailableStacks()`：A 显示圆石/铁锭，B 显示全部（但 B 是 WRITE_ONLY）
- 合并后显示全部物品
- `extract()`：B 的 handler 中 `allowExtraction=false`，提取全部命中 A 的 handler
- 如果 A 的 handler 中白名单没包含某物品 → 提取失败

**表现**：
```
网络显示: 钻石 x32（来自 B 的可见性）
尝试提取钻石: 失败（只有 A 可提取，但 A 白名单没有钻石）
```

**原因**：多个 handler 的可见性取并集，但可提取性取交集 + 优先级顺序。

---

### 场景 4：Fuzzy Mode + NBT 变体

**触发条件**：storage bus 配置了模糊卡，`partitionList` 使用模糊匹配。

**表现**：
```
partitionList 模糊匹配"附魔书"
getCachedInventory() 显示: 附魔书 x32
但实际只有 10 本锋利V可提取
玩家点击提取 32 本 → 只拿到 10 本
```
存储页面显示的数量和实际可提取数量不一致。

---

### 场景 5：虚空卡（Void Card）

**触发条件**：storage bus 装了虚空卡。

```java
// MEInventoryHandler.java:85-86
final var inserted = super.insert(what, amount, mode, source);
return this.voidOverflow ? amount : inserted;
```

**表现**：插入的超出部分被吞掉，不会返回剩余给客户端。
**问题**：客户端以为自己存入了 X 个，实际上网络只接收了 Y 个（Y < X），剩余的被虚空了，玩家无感知。

---

### 场景 6：External Inventory 的 Extract Only 标记

**触发条件**：storage bus 对准外部容器（如原版箱子），设置了 `STORAGE_FILTER = EXTRACTABLE_ONLY`。

```java
// ExternalStorageFacade.ItemHandlerFacade.java:248-257
if (extractableOnly) {
    if (handler.extractItem(i, 1, true).isEmpty()) {
        if (handler.extractItem(i, stack.getCount(), true).isEmpty()) {
            continue;  // 跳过不可提取的槽位
        }
    }
}
```

某些模组的外部容器返回特殊行为（如只可插入不可提取的槽位），`EXTRACTABLE_ONLY` 通过 `SIMULATE` 模式逐个槽位验证。这可能导致 `getAvailableStacks()` 漏报或性能问题。

---

## 三、对容器级推送方案的影响

### 直接影响

**容器内容 = 可信状态集合**

在容器级推送方案中，服务器的每个处理器（handler）是一个"容器"，其内容推送给客户端。客户端基于此做所有查询操作（搜索、排序、分页）。

| 风险 | 场景 | 后果 |
|---|---|---|
| **内容膨胀** | `FILTER_ON_EXTRACT=NO` | 客户端显示不可操作物品，用户迷惑 |
| **内容缺失** | `EXTRACTABLE_ONLY` + 外部容器 | 可用物品不显示 |
| **数量不精确** | 安全终端限制 | 显示数量 > 实际可提取数量 |
| **操作假成功** | Void Card | 插入完成但部分物品被销毁 |
| **数量抖动** | 多 bus 优先级 + 过滤不一致 | 显示和实际可提取量不一致 |

### 影响评级

| 场景 | 严重程度 | 频率 | 用户感知 |
|---|---|---|---|
| FILTER_ON_EXTRACT=NO | ⚠️ 中 | 中 | 操作点不进去，迷惑 |
| 安全终端 | 🔴 高 | 高 | "明明有却拿不到" |
| 多 bus 不一致 | ⚠️ 中 | 中 | 数量显示不准 |
| Fuzzy + NBT | 🟡 低 | 低 | 数量略有偏差 |
| Void Card | 🟡 低 | 低 | 物品消失无提示 |

---

## 四、对策方案

### 方案 A：信任默认配置（最低成本）

**前提**：在文档/教程中要求用户保持 storage bus 的 `FILTER_ON_EXTRACT=YES` 和 `STORAGE_FILTER=EXTRACTABLE_ONLY`（AE2 默认值）。

**对查询的影响**：默认配置下 `filterAvailableContents=true`，`getAvailableStacks()` 只返回可提取物品 → 查询和 IO 一致。

**不足**：无法应对安全终端。安全终端的检查在 cell handler 内部，`getAvailableStacks()` 看不到。

---

### 方案 B：双通道验证（中等成本）

对每个 handler 的 `getAvailableStacks()` 结果做二次过滤：

```java
// 在 Ae2NetworkItemHandler 中
void refreshAccessibleItems() {
    KeyCounter raw = getCachedInventory();  // 获取原始列表
    accessibleItems.clear();
    for (var entry : raw) {
        // SIMULATE 提取 1 个验证可访问性
        long simExtract = storage.extract(entry.getKey(), 1, SIMULATE, source);
        long simInsert = storage.insert(entry.getKey(), 1, SIMULATE, source);
        if (simExtract > 0 || simInsert > 0) {
            accessibleItems.put(entry.getKey(), entry.getValue());
        }
    }
}
```

**代价**：对 1000+ 物品的 AE2 网络，每次刷新需要 2000+ 次 `SIMULATE` IO。虽然 SIMULATE 不修改状态，但在大型网络中会产生显著的 CPU 开销。

**优化**：不做全量验证，仅在客户端发起操作时对目标物品单次验证。

---

### 方案 C：客户端反映射（推荐）

**核心思想**：不承诺服务器推送的数据 100% 可操作，客户端通过交互时的反馈来推断真实权限。

**设计**：
1. 服务器推送的容器内容 = `getCachedInventory()` 原始输出 ≈ **潜在可用物品**
2. 每个物品带一个 `accessHint` 位标记，由服务器在构建容器包时设置：
   - `ACCESS_UNKNOWN`（默认）：未验证，需客户端尝试后确认
   - `ACCESS_EXTRACTABLE`：已验证可提取
   - `ACCESS_INSERTABLE`：已验证可存入
   - `ACCESS_FULL`：已验证两者均可
3. 客户端在成功 IO 后更新本地的 `accessHint` 缓存
4. 不可操作物品在 UI 上以灰色/不可点击状态显示，提示"权限不足"

**优势**：
- 零额外服务器开销（懒惰验证）
- 用户明确知道哪些物品可操作
- 安全终端问题自然解决（IO 成功/失败 → 权限状态确认）

**增量数据包扩展**：在 `CONTAINER_DELTA` 中增加 `accessUpdates: [(itemId, newHint), ...]`，用于更新客户端缓存的权限状态。

---

### 方案 D：绕过 AE2 缓存，直接走 Storage Bus 级查询（高成本）

**思路**：不读 `StorageService.getCachedInventory()`（网络全局聚合），而是逐个访问已知位置的 storage bus，读取每个 `MEInventoryHandler` 的配置状态和过滤后的内容。

**优点**：能精确知道每个 bus 的 `allowExtraction` / `allowInsertion` / `partitionList` 设置，推送给客户端的内容完全对应 IO 权限。

**缺点**：
- 需要知道所有 storage bus 的位置（RTS 当前通过方块位置反向查找 grid，不维护 bus 列表）
- 需要额外反射访问 `MEInventoryHandler` 的内部状态
- 实现复杂度高
- 与当前 RTS 的 "pos → grid → IStorageService" 接入方式不兼容

---

## 五、建议

| 标准 | 推荐 |
|---|---|
| 快速实现 | 方案 A + 方案 C |
| 高精度 | 方案 D |
| 性能优先 | 方案 C |
| 用户友好 | 方案 C |

**推荐的综合方案**：
1. 容器内容基于 `getCachedInventory()` 推送（保持轻量）
2. 物品权限使用懒惰验证（方案 C）
3. 增量包中携带 `accessUpdates`
4. 客户端 UI 对"权限不确定"的物品使用灰色/半透明样式
5. IO 失败时明确提示"此物品当前不可提取/存入（权限限制）"

这种方案下的数据流：

```
服务端:
  tickUpdate()
    → 对各 handler 调用 update()
    → 收集变化的 itemId 及其新 count
    → 每个 item 标记 accessHint = ACCESS_UNKNOWN
    → 打包为 CONTAINER_DELTA 发送

客户端:
  收到 delta → 更新本地缓存 → 刷新 UI
  用户点击提取 → 发送 C2S 请求
  成功 → 更新本地 accessHint = ACCESS_EXTRACTABLE
  失败 → 显示"权限不足"提示 → 更新 accessHint = ACCESS_NONE
  后续相同物品 → 不再需要验证, 直接灰显
```
