# RTS 存储系统改造 — 设计决策汇总

> 状态：**设计暂定稿**。本文档汇总存储同步架构改造的我全部已确认决策，作为实施阶段的唯一依据。
> 关联文档：`docs/storage_optimization_plan.md`（原始改造方向）、`docs/storage_variant_display_plan.md`（条目显示方案）。

---

## 一、总体架构

### 1.1 核心变更

```
旧: 客户端请求 → 服务端全量构建页面 → 响应 (往返延迟 50-200ms)
新: 服务端推容器变更(20 TPS) → 客户端聚合仓库 → 本地查询 (<1ms)
```

```
服务端                                  客户端
──────────────────────────            ──────────────────────────
RtsStorageTickService.tick()          ClientStorageRepository
  → 容器变更检测(二态)                  → 分片收集(超时/版本兜底)
    → RtsStorageDeltaCollector        → 按容器应用变更
      → S2CRtsStorageSyncPayload      → 聚合索引增量维护
        → 分包(>16KB)                 → 数据版本变化 → 事件通知
        → 多播给绑定的玩家               → UI 本地查询(搜索/排序/翻页/配方)
```

### 1.2 客户端缓存生命周期

- `ClientStorageRepository` 存活于**整个游戏会话**（开关 RTS 不清理数据）
- 关闭 RTS → 仅隐藏 UI，repository 保留
- 重新开启 RTS → 直接复用现有数据（版本比对一致则零等待）
- 离开服务器 → `clearAll()` 释放
- 玩家死亡 → 不清容器数据，仅重置 UI 状态

### 1.3 单人/多人一致

单人模式与多人模式走同一套代码路径。NeoForge 在 integrated server 中对 `sendToPlayer` 做堆内直接传递（跳过序列化），对外行为完全一致，无需单人特化。

---

## 二、存储协议：二态划分

### 2.1 协议类型

| 存储类型 | 协议 | 变更单位 | 身份模型 | 容器 |
|---|---|---|---|---|
| 普通存储 | Slot 协议 | `SlotChange` | `slotIndex → stack` | 方块容器、精妙背包 |
| 键值存储 | Entry 协议 | `EntryChange` | `StableStackKey → long` | BD / AE2 / RS 网络 |

**原则：普通容器是 `slotIndex → stack`，网络存储是 `IStackKey → long amount`。查询层聚合，同步层用各自的身份模型，不做强一致化。**

### 2.2 变更类型

```java
record SlotChange(
    int slotIndex,
    @Nullable String oldItemId,     // 交叉验证
    @Nullable String newItemId,
    long newCount,
    @Nullable ItemStack newPrototype
) {}

record EntryChange(
    StableStackKey key,             // 稳定身份(含组件)
    long newAmount,                 // 0 = 删除；物品=数量，流体=mb
    long newCapacity,               // 物品恒 0；流体=容量 mb（"x/y mb" 显示用，见 18.2）
    @Nullable ItemStack prototype
) {}

sealed interface ContainerUpdate {
    record SlotUpdate(ContainerKey key, int baseRevision, int newRevision,
                      List<SlotChange> changes) implements ContainerUpdate {}
    record EntryUpdate(ContainerKey key, int baseRevision, int newRevision,
                       List<EntryChange> changes) implements ContainerUpdate {}
}
```

> 变更类型实现 `Change`（sealed 接口，`SlotChange`/`EntryChange` 实现）——`StorageCache.update()` 返回 `List<Change>` 的统一载体（见 3.1）。

### 2.3 StableStackKey（不透明句柄）

```java
record StableStackKey(
    ResourceLocation typeId,    // "bd:item" / "ae2:key" / "rts:vanilla" ...
    byte[] serializedKey        // 由 addon 注册 codec 序列化
) {}
```

- 相等性基于 **item + DataComponentPatch**（含组件，不丢失 NBT 变体）
- 客户端不解码内容：只做 map 存储、相等比较、prototype 展示
- 操作时原样回传 → 服务端 addon 反序列化执行权威操作
- 未来流体/能量/Mana 零改动接入（typeId 分发）
- 普通容器的 key 生成：`typeId="rts:vanilla"` + (itemId + DataComponentPatch 规范化序列化)

---

## 三、存储接入 SPI

### 3.1 统一接口

```java
interface StorageCacheProvider {
    String providerId();                       // "rts:slot" / "beyonddimensions" / "ae2" ...
    boolean canHandle(IItemHandler handler);   // 能力判定，而非 mod 名单
    StorageCache createCache(ServerPlayer player, IItemHandler handler);
    void releaseCache(StorageCache cache);
}

interface StorageCache {
    List<Change> update();                     // 变更检测（SlotChange/EntryChange，见 2.2）
    List<? extends Snapshot> snapshotAll();    // 全量导出
    long getCount(StableStackKey key);
    void getAvailableItems(Map<String, Long> out);
    void getAvailableEntries(Map<ItemStack, Long> out);
    ExtractResult extract(ServerPlayer player, StableStackKey key, long amount);
    long insert(ServerPlayer player, StableStackKey key, long amount, boolean simulate);
    void invalidate();
    void release();
}
```

> **流体容器的接入**：上述接口面向物品 `IItemHandler`。流体（`IFluidHandler`）走**独立的流体挂载树**——`RtsFluidHandlerCache` 实现同构的 `StorageCache` 契约但挂在 `RtsFluidAggregate`（非 `RtsAggregateStorage`），由 `provider.canHandle()` 判定分流（物品 handler → 物品树；`IFluidHandler` → 流体树），详见 18.3/18.5。
> **辅助类型**：`Change`（sealed，`SlotChange`/`EntryChange` 实现）、`Snapshot`（全量条目）、`ExtractResult`（提取结果：key + extracted + failed）——实现时定义于 api/storage 包（见 23.0 放置决策）。

### 3.2 实现分布

```
RtsAggregateStorage (核心，统一挂载)
  └─ CachedHandlerSlot(handler, StorageCache)
       ├─ RtsHandlerCache        (slot diff)     ← 内置通用 provider ("rts:slot"，现有类适配为 StorageCache)
       ├─ BdHandlerCache         (BD delta)      ← addon-beyonddimensions
       ├─ Ae2HandlerCache        (AE2 内部网格)   ← addon-ae2
       └─ RsHandlerCache         (RS)             ← addon-refinedstorage
```

- **每个键值存储兼容对应一个 addon 模块**（延续现有模块化架构）
- 内置 `SlotStorageProvider` 兜底所有普通 `IItemHandler`（第三方模组的箱子/机器零代码接入）
- 判定规则：键值 provider 优先（`canHandle` 为 true），否则走通用 slot provider

### 3.3 第三方模组接入

- 普通 IItemHandler 存储：**零代码**（内置 provider 自动接管）
- 键值存储：1 个 `StorageCacheProvider` + 1 个 `StorageCache` 实现 + 注册 key codec + 2 行注册
- 依赖方向：核心 → 只依赖 api；addon/第三方 → 依赖 api（compileOnly）

---

## 四、版本机制：仅容器级 revision

### 4.1 核心模型

```java
// 容器侧（共享，唯一权威）
class ContainerSyncState {
    int revision;                                   // 客观计数器，每次变更 +1
    Deque<LogEntry> changeLog = new ArrayDeque<>(); // (revision, 变更内容)，上限 64 条
}

// 玩家侧（每玩家 × 每容器，仅一个消费指针）
class PlayerContainerState {
    int appliedRevision;    // 该玩家已应用到的 revision（无 generation）
}
```

### 4.2 关键规则

- **无 generation 概念**——revision 是客观的，标着 rev=10 的快照就是状态 S10
- 全量 sync 不递增任何计数器，只是把玩家消费指针拨到当前头部
- 增量包携带 `baseRevision + newRevision`；客户端 `appliedRevision != baseRevision` → 丢弃 + 请求该容器全量
- 变更日志窗口 64 条：窗口内可断线回补，窗口外 → 全量兜底
- **无级联**：某玩家基线断裂只影响自己，其他绑定玩家完全无感

### 4.3 多玩家重复绑定

```
容器 A 变更 → handler.update() 一次 → 写入共享变更日志
  → flush 时按玩家窗口序列化:
      玩家 1 (applied=9): 窗口 (9,10] → delta(base=9, new=10)
      玩家 2 (applied=4): 窗口 (4,10] 需 rev 5~10 共 6 条，
          但日志中 rev 5~8 已被 trim 移除 → 无法增量 → 请求容器 A 全量（仅玩家 2）
```

- 变更检测共享一次，多播按玩家消费指针各自打包
- 权限/模式标记由**客户端**本地处理（初始 sync 已下发容器模式，客户端自行标注，服务端不做玩家视角过滤）

### 4.4 竞态处理

快照构建期间容器又变更 → 服务端按"实际发给玩家的 lastSentRevision"记账，下次 flush 窗口从 lastSent 开始，无错位。

---

## 五、服务端缓存适配

### 5.1 RtsHandlerCache（普通容器）

- `update()` 返回 `List<SlotChange>`（含 oldItemId），其余查询 API 不变
- 同 slot 旧值+新值合并为一条输出
- 播种调用（registerStorageCaches）返回值忽略 + 标记全量

### 5.2 BdHandlerCache（BD，delta 驱动）

- 模式：**订阅标脏 + 现读绝对值**（照抄 BD 自身 `DisorderedSlotGroupSync` 模式）
  - `subscribeDeltaWeak` → 变更 key 集合（**交换缓冲区**，不 clear()，防吞并发）
  - `subscribeAnyWeak` → 结构性变更/兜底标记（不用于普通变化）
- `update()`：遍历变更 key → `getStackByKey()` O(1) 现读绝对值 → 输出 EntryChange
- 全量兜底：`fullRebuildNeeded` → rebuildCache()
- 提取/存入走 `DirectExtractHandler.tryExtractItem(Item)` / `insertItemAnywhere` 绕过 slot
- 释放：close 订阅 + 清空集合

### 5.3 查询/路由性能

- 共享方法均为 HashMap 级操作（O(1)），接口化零额外开销
- 变更检测：普通容器 O(slots) diff；BD O(Δ) 只处理变更 key

---

## 六、RtsStorageDeltaCollector

### 6.1 职责

- 每玩家实例（由 `RtsStorageTickService` 持有），随 session 释放
- tick 末收集：容器变更（HandlerDelta → 按 ContainerKey 分组）+ 非容器变更标记
- flush：构建 `S2CRtsStorageSyncPayload`，超 16KB 分包，多播给绑定的玩家
- 版本状态：每容器 `ContainerSyncState`（运行时状态，**不持久化**）

### 6.2 handler → ContainerKey 映射

- `registerPlayer()` 签名扩展，`registerStorageCaches()` 传入与 handlers 一一对应的 `List<ContainerKey>`
- ContainerKey 生成：`LinkedStorageRef` → (sourceType, dimension, pos[, backpackUuid])

### 6.3 与旧机制的去留

| 机制 | 处理 |
|---|---|
| `S2CRtsStoragePagePayload` | 废弃（被 SyncPayload 取代） |
| `S2CRtsStorageDirtyPayload` / viewDirty | 废弃 |
| `RtsPageCache` / `RtsPageCore` 服务端页面构建 | 删除（迁移客户端） |
| `pageDataVersion` | 保留语义，演化为容器 revision |
| `REQUEST_PAGE` C2S | 保留（触发全量 sync 的入口） |
| 配方相关 C2S | 保留（权威操作） |

---

## 七、大包分包与同步进度

### 7.1 分包参数

| 参数 | 值 |
|---|---|
| MTU 阈值 | 16,384 B（超过则分片） |
| 分片字段 | 内联在 payload（sessionId, totalSegments, segmentIndex） |
| 超时 | 5s 未收齐 → 丢弃 → 请求全量 |
| 同步期间 UI | **允许操作**（客户端本地查询不受限） |

### 7.2 进度显示

```
"正在扫描容器 3/8"                    ← 普通容器 (progressKind=counted)
"正在同步 AE2 网络..."                ← 网络存储 (progressKind=named)
"正在同步超越维度网络..."
"正在同步精妙背包数据..."
```

进度随分片元数据下发（progressKind + current/total + name）。

---

## 八、非容器数据同步

### 8.1 区段划分

`S2CRtsStorageSyncPayload` 独立区段（与容器区段并列，各自 nullable = 无变更）：

| 区段 | 推送方式 | 频率 |
|---|---|---|
| **linkedInfo** | 初始全量统一推送 + 变更时增量 | 低 |
| **settings**（autoStore/bdNetwork/funnelEnabled） | 初始全量统一推送 + 变更时增量 | 低 |
| **quickSlots** | 变更时增量（数组整体或单格） | 低 |
| **guiBindings** | 变更时增量（数组整体或单格） | 低 |
| **funnel**（target） | target 设置时增量推送 | 低 |
| **recentEntries** | ❌ 不推送——客户端由容器 delta 本地推导 | 高频但零流量 |

### 8.2 recentEntries 客户端推导

- 用户操作成功 → 下个 tick 容器 delta 到达 → 客户端检测 itemId 变化 → 自动插入 recentEntries（队首、去重、上限 16 条）
- 服务端 `recordRecentItem()` 仍保留（持久化到 session NBT，跨会话保留），只是不再打包进网络推送

### 8.3 quickSlots / guiBindings 定义

- **quickSlots**：27 格固定数组，每格 = 一键存取物品预设（itemId + 预览图标）
- **guiBindings**：8 格固定数组，每格 = 远程容器快捷打开（pos + dimension + label + 图标 itemId + face）。**不做修改**，维持现有语义

### 8.4 Funnel 调整（定稿）

| 数据 | 归属 | 同步 |
|---|---|---|
| `funnelEnabled` | settings 区段 | 初始全量 + 变更增量 |
| `funnelTarget` | funnel 区段（新增） | 设置时增量推送，客户端渲染作用范围高亮 |
| `funnelBuffer` | 虚拟容器 `ContainerKey("rts:virtual_funnel")` | Entry 协议，摘要不变不推 |
| `funnelTickCooldown` | 服务端私有 | 不同步 |

**需要补齐的代码**：
- `FUNNEL_TARGET` C2S 的 ServerActionHandler 分支（当前缺失，落入 default）
- `RtsClientPacketGateway.sendSetFunnelTarget()`（当前缺失）
- funnel 变更后调用 `collector.markFunnelDirty()`

---

## 九、客户端 ClientStorageRepository

### 9.1 结构

```java
class ClientStorageRepository {
    Map<ContainerKey, ContainerData> containers;    // 二态实现（Slot/Entry）
    Map<String, AggregatedEntry> aggregatedItems;   // 聚合索引（itemId 粒度，索引服务）
    Map<String, AggregatedFluid> aggregatedFluids;
    List<String> categories;                        // 创造标签页分类
    // 非容器状态: linkedInfo / quickSlots / guiBindings / funnel / settings
    SyncStatus syncStatus;
    Map<ContainerKey, Integer> appliedRevision;     // 玩家消费指针
    SyncFragmentCollector fragmentCollector;
    RtsClientStorageQueryEngine queryEngine;
}
```

### 9.2 聚合增量维护

- 应用变更时用"新量 - 旧量"差值更新 aggregateAmounts
- 仅全量快照/版本异常时 `rebuildAggregation()`
- 展示层直接使用变体行（不依赖聚合层做展示归并）

### 9.3 操作与展示分离

- 展示：变体行（StableStackKey 粒度）
- 操作：发送 `containerKey + StableStackKey + amount + clientRevision`，服务端权威校验后执行
- 客户端 slot 编号/slotIndex **永不参与权威操作**

### 9.4 事件体系

数据变更后 dispatch 事件，UI 层自主决定重算时机（配方计算客户端化）：

```java
new StateEvent.StorageDataRefreshed(dataVersion);
new StateEvent.ContainerItemsChanged(containerKey, changedKeys);
```

---

## 十、条目显示方案（定稿：展开平铺）

**采用方案 B：每个变体（StableStackKey）独立成行，无聚合折叠视图。**

### 10.1 显示形态

```
存储面板:

  ⚔ 钻石剑（附魔 锋利V）   ×5
  ⚔ 钻石剑（附魔 耐久III） ×3
  ⚔ 钻石剑                 ×2
  🧪 治疗药水II             ×7
```

### 10.2 规则

- 搜索：按 itemId/label 匹配，命中则该 itemId 所有变体行全部显示
- 排序：数量按各行 count；名称按 label；modid 按 namespace；同 itemId 变体相邻排列
- 分页：以变体行为单位
- 操作：点击变体行 → 直接发送该行 `StableStackKey + count`，无变体选择步骤
- 聚合层仅作为索引服务（namespace totals / 创造标签页映射 / 批量操作定位）

### 10.3 行数爆炸应对

分页兜底 + 搜索过滤 + 相邻排列。折叠聚合（方案 A）设计保留在 `storage_variant_display_plan.md` 第二、四章，作为未来可选增强。

---

## 十一、生命周期与持久化

### 11.0 RTS 界面架构（推送驱动源）

RTS 主界面是**自定义全屏 `BuilderScreen`**（`Screen` 子类），非 MC 原生 GUI：

```
BuilderScreen (Screen, RTS 主界面)
├── TopBarPanel（顶栏：模式切换 ModeSwitcher / 齿轮菜单）
├── LeftSidebarPanel（左侧栏：工具/绑定模式）
├── RightSidebarPanel（右侧栏）
├── DownSidebarPanel（底部栏）← 存储网格 Grid 在此
│     └─ rightLayer（GridPlugin 物品网格 ← 存储面板本体）
├── RtsFloatingWindowLayer（浮动窗口层）
│     ├── GearMenuPanel / ColorPickerPanel
│     └── ContainerScreenPanel（远程容器菜单，叠加窗口）
└── onClose() → cam.disableCamera() → 退出 RTS
```

**关键事实**：
- 打开 RTS = 打开 `BuilderScreen`；存储面板（DownSidebar 网格）是 BuilderScreen 的**常驻组成部分**，无可独立开关的"存储面板"状态
- 关闭 RTS = ESC/退出 → `BuilderScreen.onClose()` → `disableCamera()`（TOGGLE_CAMERA(false) C2S）
- 合成终端 `RtsCraftTerminalScreen` 已 `@Deprecated`——合成 UI 融入 BuilderScreen 面板体系
- **`ContainerScreenPanel` 是唯一"叠加窗口"**：远程容器菜单在 BuilderScreen 之上，关闭后回到 RTS 主界面（唯一"面板关闭但 RTS 仍开"的场景）

### 11.1 推送起止（由 BuilderScreen 生命周期驱动）

```
登录 → 无 RTS 状态（零推送零计算零订阅）
  → 打开 RTS: BuilderScreen 创建 + 相机开启 + TOGGLE_CAMERA C2S
    → 存储网格随 BuilderScreen 显示 → REQUEST_PAGE → 全量 sync → 增量推送开始
    → 配方解析后台预热（与全量 sync 并行）
  → 使用中: 所有操作在 BuilderScreen 内完成
    → 远程容器菜单（ContainerScreenPanel）可叠加/关闭（RTS 仍在，推送继续）
  → ESC 退出: BuilderScreen.onClose() → disableCamera() + TOGGLE_CAMERA(false)
    → 推送停止 + repository 保留（会话级）+ 配方缓存保留
  → 重开: 新 BuilderScreen + 版本比对（消费指针）→ 一致增量续接 / 不一致局部全量
  → 离开服务器: 全部清理（repository.clearAll / 缓存释放 / deindexPlayer）
```

### 11.1.1 RTS 关闭后玩家仍在线（soft stop 设计）

**现状矛盾**：当前 `onRtsDisabled()` 调用 `cleanupPlayerCaches()` → `unregisterPlayer()` 释放全部缓存 + `session.bdCache.release()`。重开时必然全量重建，无法"增量续接"。

**目标行为**：关闭 RTS = **停止推送，但保留缓存与变更日志**（降频维护），重开时平滑续接；长时间不重开则自动释放（懒释放兜底）。

| 状态 | 推送 | 变更检测 | 日志记录 | 内存 |
|---|---|---|---|---|
| RTS 开启 | ✅ 每 tick flush | 自适应（1~60 ticks） | ✅ 持续 | 满 |
| **RTS 关闭（soft stop）** | ❌ 停止 | **降至最低频率（60 ticks ≈ 3s 一次）** | ✅ 持续 | 保留（与开启时相同） |
| **超时未重开（懒释放）** | ❌ | ❌ | 清空 | 释放 |
| 离开服务器 | ❌ | ❌ | 清空 | 全释放 |

**实现**：

```java
// RtsStorageTickService 新增三态
class RtsStorageTickService {
    /** 玩家存储推送状态 */
    void softStop(ServerPlayer player) {
        // 关闭推送（collector 不再 flush），但保留缓存
        // 变更检测降至 MAX_TICK_RATE（60 ticks），仅维护日志
    }

    void resume(ServerPlayer player) {
        // 恢复推送；重开时按消费指针续接
    }

    void releaseIfIdle(ServerPlayer player) {
        // RTS 关闭超过 IDLE_TIMEOUT（如 5 分钟）→ 释放缓存 + 清空日志
        // 重开时全量（客户端版本比对自然处理）
    }
}
```

```java
// RtsSessionServiceImpl.onRtsDisabled() 改造
public void onRtsDisabled(ServerPlayer player) {
    RtsStorageSession session = getOrCreate(player);
    cleanupSession(player, session, true);      // 挖掘/漏斗/远程菜单/BD 运行时资源（保留）
    RtsWorkflowEngine.getInstance().pauseAllActive(player.getUUID(), true);
    saveToPlayerNbt(player, session);
    RtsStorageTickService.INSTANCE.softStop(player);   // ★ 原 unregisterPlayer 改为 soft stop
    // RtsPageCore.clearCache() 不再需要（服务端页面缓存已废弃）
}
```

**重开续接**（`resume` 时）：

```
玩家重开 RTS → REQUEST_PAGE:
  → 版本比对（appliedRevision vs 日志 currentRevision）
  → 关闭期间有变更且窗口内 → 增量补推（含关闭期间的变更，一次补发）
  → 超窗（64 条）或已懒释放 → 全量 sync（仅该容器或全部）
```

**关键取舍**：

| 方案 | 重开延迟 | 空闲内存/CPU | 适用场景 |
|---|---|---|---|
| 全释放（现状） | 全量 sync（1~60KB，大 BD 300KB） | 零 | 长时间不玩 RTS |
| **soft stop + 懒释放（推荐）** | 增量续接（近零） | 保留期间持续维护（低频） | 频繁开关 / 短时离开 |
| 纯保留不释放 | 增量续接 | 永久保留（浪费） | 只玩 RTS 的玩家 |

**IDLE_TIMEOUT 建议**：5 分钟（常量可调）。5 分钟内重开 → 零延迟续接；超过 → 释放，重开全量。

**懒释放的触发点**：`ServerTickOrchestrator.tickMining()` 中遍历 session 时检查（RTS 关闭标记 + 超时）。

### 11.1.2 缓存的释放边界（容器 vs 配方）

**懒释放只针对服务端容器缓存**（handler 引用、RtsHandlerCache/BdHandlerCache、变更日志——内存大头且随 RTS 使用才有意义）。

**客户端配方缓存（ParsedRecipe）不随 RTS 关闭/懒释放而释放**，保留到离开服务器：

```
客户端缓存生命周期:
  repository（容器数据）   → 整个在线会话（RTS 关闭保留，离开服务器释放）
  ParsedRecipe（配方解析） → 整个在线会话（与 repository 同生命周期）
       └─ 配方表登录时同步、会话内不变（除非数据包重载）
       └─ 解析成本 ~1.1s @1.6GHz，保留则重开 RTS 零解析
       └─ 内存 <1MB，保留无压力
  storagePage 查询结果     → 会话内有效（数据变更时差值维护）
```

| 缓存 | RTS 开启 | RTS 关闭 | 超过懒释放时限 | 离开服务器 |
|---|---|---|---|---|
| 服务端容器缓存 + 日志 | ✅ | ✅ 降频 | ❌ 释放 | ❌ 释放 |
| 客户端 repository | ✅ | ✅ | ✅（不受影响） | ❌ 释放 |
| **客户端 ParsedRecipe** | ✅ | ✅ | ✅（不受影响） | ❌ 释放 |

**数据包重载**（`ClientboundUpdateRecipesPacket` / 资源包重载）：仅重新解析配方表 → 重建 ParsedRecipe，不影响 repository。

**重开 RTS 的完整流程（含缓存命中）**：

```
玩家重开 RTS → BuilderScreen 创建:
  → 服务端: resume() → 版本比对（appliedRevision vs 日志）
      → 窗口内 → 增量补推（含关闭期间变更）
      → 超窗/已懒释放 → 全量 sync
  → 客户端:
      repository 保留 → 直接显示旧数据 + 应用补推/全量
      ParsedRecipe 命中 → 合成页签即时可算（仅后台匹配 180ms）
      → 全程零解析、近零延迟
```

### 11.2 缓存生命周期

- 服务端缓存（`RtsStorageTickService`）：随 `RtsStorageSession` 生命周期自动管理，开关 RTS 不影响
- 客户端 repository：整个游戏会话存活，离开服务器释放

### 11.3 绑定持久化（方向确认）

- 当前：`LinkedStorageInfo` 存于玩家 NBT
- 未来方向：迁移到**全局绑定文件**（方案 A：`(playerUUID, dim, pos, mode, priority, name...)` 一行一条）
- name/priority 为 **per-player 属性**，不与容器共享（已确认，方案 D 不成立）
- `ContainerPlayerIndex` 可从全局文件重建
- **注意**：绑定文件迁移为独立主题，不在本次同步改造范围内，仅在后续实施

---

## 十二、操作链路 C2S 改造

### 12.1 StableStackKey 携带方式

`C2SAction.params` 是 CompoundTag，StableStackKey 以 `keyType + keyData` 内嵌（byte[] 原样回传，客户端不解码）：

```java
// RtsClientPacketGateway
public static void sendLinkedPickup(StableStackKey key, long amount, int clientRevision) {
    var t = tag();
    t.putString("keyType", key.typeId().toString());   // "bd:item"
    t.putByteArray("keyData", key.serializedKey());    // 不透明字节原样回传
    t.putLong("amount", amount);
    t.putInt("clientRevision", clientRevision);        // 版本参考
    PacketDistributor.sendToServer(act(ActionType.LINKED_PICKUP, t));
}
```

### 12.2 服务端权威校验顺序

```java
// ServerActionHandler 或 transfer 服务
case LINKED_PICKUP -> {
    // 1. 解析 StableStackKey（addon 注册的 codec 反序列化）
    ResourceLocation keyType = ResourceLocation.tryParse(t.getString("keyType"));
    StableStackKey key = new StableStackKey(keyType, t.getByteArray("keyData"));

    // 2. 权限校验: 玩家是否有该容器链接 + 模式允许提取
    if (!canExtract(p, key)) { sendFailure(p, key, "permission"); return; }

    // 3. 数量校验: 存储中实际可用量（O(1) getCount）
    long available = aggregate.getTotalCount(key);
    if (available <= 0) { sendFailure(p, key, "empty"); return; }

    // 4. 执行提取（权威操作，委托 StorageCache.extract → 各 addon 内部 API）
    ExtractResult result = aggregate.extract(p, key, amount);

    // 5. 失败时发反馈包；成功时变更由下个 tick 的 delta 自然回流
    if (result.failed()) sendFailure(p, key, "extract_failed");
    // 6. clientRevision 仅作参考/日志，不阻塞操作
}
```

### 12.3 客户端先行校验 + 失败反馈包

**两层防御**：

| 层 | 作用 | 说明 |
|---|---|---|
| **客户端先行校验** | 常态拦截（零延迟） | 仓库已含 mode/权限/数量信息：点击前先检查本地 `appliedRevision` 与容器模式，明显无效操作直接前端拒绝，不发包 |
| **失败反馈包** | 兜底（并发/竞态场景） | 服务端校验失败时回发轻量 S2C 反馈包 |

```java
// 新增轻量 S2C 反馈包（复用 S2CRtsCraftFeedbackPayload 模式）
record S2CRtsOperationFeedbackPayload(
    byte kind,               // 0=extract, 1=insert, 2=craft, 3=drop ...
    byte failureCode,        // 0=permission, 1=empty, 2=insufficient, 3=container_missing, 4=unknown
    @Nullable String detail  // 可选详情（物品 ID 等）
) implements CustomPacketPayload
```

- 客户端收到失败反馈 → 提示 + **本地修正**（例如数量不足时按 delta 修正显示）
- 失败场景罕见（并发操作导致数量不足），正常路径零额外开销

### 12.4 各操作 params 字段表

| 操作 | params 字段 | 说明 |
|---|---|---|
| `LINKED_PICKUP` | keyType + keyData + amount + clientRevision | 提取到玩家 |
| `LINKED_QUICK_MOVE` | keyType + keyData + amount + clientRevision | 快速移动一组 |
| `QUICK_DROP` | keyType + keyData + amount + dropX/Y/Z | 丢出世界 |
| `CRAFT_RECIPE` | recipeId + count（现有不变） | 合成（key 由配方决定） |
| `STORE_HOTBAR_SLOT` | slot（现有不变） | 存入（槽位语义） |
| `FUNNEL_TARGET` | target | 漏斗目标（补 handler） |

---

## 十三、全量 sync 构建流程（含跨维度调整）

### 13.1 触发时机

| 时机 | 触发点 | 范围 |
|---|---|---|
| 首次请求页面 | `REQUEST_PAGE` C2S | 所有已解析容器（全部维度） |
| 客户端容器基线断裂 | 客户端请求 `requestFullSync(key)` | 单容器 |
| 重连（缓存已释放） | `registerPlayer()` | 所有已解析容器（全部维度） |
| 开关 RTS（soft stop 续接） | `resume()` + 版本比对 | 窗口内增量补推 / 超窗局部全量（见 11.1.1） |
| BD 主网络切换 | addon 网络变化检测 | BD 容器 |
| 新维度容器首次解析 | 玩家传送后打开面板 | 仅新出现的维度容器 |
| 变更日志超窗 | flush 时发现 `[base+1, new]` 超出 64 条窗口 | 单容器 |

### 13.2 完整时序（以首次请求为例）

```
玩家打开存储面板
  → C2SAction(REQUEST_PAGE, {page, search, sort, category, ascending, pageSize})
    → ServerActionHandler → RtsPageServiceImpl.requestPage()
      → 1. 解析 handler（resolveLinkedHandlers + resolveLinkedFluidHandlers）
      → 2. registerStorageCaches(player, handlers, keys)
           → RtsStorageTickService.registerPlayer()
             → 为每个 handler 挂载 StorageCache
             → 播种 populate（首个全量快照缓存）
             → collector.requestFullSyncAll()
      → 3. RtsStorageDeltaCollector.buildFullSyncPayload(player)
           ├─ 容器级 revision，无 generation
           ├─ 对每个容器: snapshotAll() → 全量条目
           ├─ 构建进度序列（见下）
           ├─ 序列化 → 超 16KB 分包（进度文本随分片下发）
           └─ 发送
      → 4. collector 记录: 每容器 lastSentRevision = 当前 revision
           （玩家 appliedRevision 由客户端收到快照后设置）
```

### 13.3 进度序列构建

全量 snapshot 按容器顺序逐个构建，进度随分片元数据下发：

```java
// 服务端构建时的进度状态
int totalContainers = containers.size();
int currentIndex = 0;
byte progressKind = 1;   // counted（普通容器）
String progressName;     // named（网络存储/背包）

for (ContainerKey key : orderedKeys) {
    List<? extends Snapshot> snap = cache.snapshotAll();   // 构建该容器
    // 分片打包时携带进度:
    //   progressKind = 1 → "正在扫描容器 {currentIndex}/{total}"
    //   progressKind = 2 → "正在同步 {displayName}..."
    currentIndex++;
}
```

分片与进度的映射：按容器构建顺序切片，每个分片内可含 1~N 个容器，进度取"该分片内最后构建的容器"位置。

### 13.4 跨维度调整（为未来跨维度功能预留）

**未来功能方向**：玩家可浏览/操作**所有已链接维度**的容器，不限于当前所在维度。BD 维度网络天然跨维度，普通方块容器跨维度后也纳入访问范围。

**调整原则**：

| 方面 | 原设计（当前维度限定） | 调整后（跨维度预留） |
|---|---|---|
| 全量 sync 范围 | 仅当前维度的容器 | **全部维度**的已解析容器（`ContainerKey` 含 dimension，天然区分） |
| 跨维度触发全量 | 玩家传送 → 全量重建 | ❌ **不再触发全量**——数据跨维度保留，仅对新出现维度的容器做局部全量 |
| worldAvailable 语义 | "是否同维度" | 改为"**世界加载状态**"（区块加载、方块存在、可解析性），与维度无关 |
| 客户端容器数据 | 跨维度后旧数据丢弃 | 跨维度保留，新增维度容器增量接入 |
| linkedInfo | 跨维度重建 | 全量推送一次后增量维护（worldAvailable 字段反映加载状态） |

**关键实现约束**：

```
ContainerKey(dimension, pos, sourceType)   // 维度是身份的一部分，跨维度天然无冲突
```

1. **全量 sync 包含全部维度的容器**，无论玩家当前在哪个维度
2. **玩家传送**：不触发全量；服务端解析 handler 时发现新维度容器 → 仅对新增容器 `requestContainerFullSync(key)`（局部）
3. **worldAvailable**：服务端在 flush 时按"世界加载状态"实时计算（`hasChunkAt` + 方块存在 + 权限），随 linkedInfo 增量更新
4. **操作**：跨维度操作走同一 C2S 链路，`StableStackKey` 不含维度（维度在 `ContainerKey` 中，服务端权威路由）

### 13.5 revision 对齐

```
全量快照构建于 revision=10（构建期间又变了 2 次 → revision=12）:
  → 快照携带 newRevision=10
  → 发送 → 服务端记录 lastSent=10
  → 下次 flush: 窗口 (10, 12] → 日志取 11、12 → delta(base=10, new=12)
  → 客户端 applied=10 == base=10 ✅ 无缝衔接
```

### 13.6 全量快照构建复用（多玩家优化）

**目标**：同一容器被 N 玩家绑定时，全量 sync 的**构建**（遍历 + 条目组装 + NBT 深拷贝）只执行一次，后续玩家复用条目列表。

**成本构成（只可复用构建，不可复用序列化）**：

```
全量 sync 成本:
  ① 构建: 遍历存储 + 条目组装 + ItemStack 原型解析   → ✅ 可共享
  ② 序列化: 条目 → 字节（含玩家私有 base/new revision）→ ❌ 每玩家独立
  ③ 发送: NeoForge 网络层                          → ❌ 每玩家独立
```

**实现**：

```java
// 构建缓存生命周期：随容器 revision 失效
class FullSnapshotCache {
    final ContainerKey key;
    final int revision;                     // 构建时的容器版本
    final long builtAtMs;                   // 构建时间
    final List<? extends Snapshot> entries; // 条目列表（未序列化）

    boolean isValid(int currentRevision, long now) {
        return revision == currentRevision && (now - builtAtMs) < 1000;  // 1s 有效窗
    }
}
```

- 缓存**条目列表**而非序列化字节（序列化含玩家私有 revision 字段，无法复用）
- 有效期 **1 秒**（或容器 revision 变化即失效）——覆盖"同批玩家陆续上线"窗口
- 命中后跳过构建，直接序列化 + 发送

**效果（40 玩家 / 10 BD / 80 容器场景）**：

| 场景 | 不优化 | 优化 | 节省 |
|---|---|---|---|
| BD 大网络（5000 条目）4 玩家全量 | 4 次构建 ≈ 20ms | 1 次构建 ≈ 5ms | **~15ms/批（构建部分 75%）** |
| 精妙背包（大 NBT）3 玩家全量 | 3 次 NBT 深拷贝 = 15ms | 1 次 = 5ms | **10ms** |
| 服务器重启后 40 玩家批量上线 | 320ms/批 | ≈ 213ms/批 | **~100ms/批** |

- **带宽零节省**（序列化不可复用）；省的是 CPU（构建部分 50~70%）
- 实现成本低（一个缓存 map + 有效性检查，约 40 行）
- 列为实施步骤 9（全量 sync 构建）的子任务，优先级中低

---

## 十四、协议版本与升级策略

### 14.1 版本强制（NeoForge channel version）

NeoForge 的 payload channel 版本不匹配会**直接拒绝连接**。因此只存在一种组合：

| 客户端 | 服务端 | 可能？ | 原因 |
|---|---|---|---|
| 新 | 新 | ✅ | channel version 匹配 |
| 旧 | 新 | ❌ 拒绝连接 | `registrar("1")` vs `registrar("2")` 不匹配 |
| 新 | 旧 | ❌ 拒绝连接 | 同上 |

**结论：无需任何运行时降级/自动转化逻辑。协议升级 = 递增 channel version，版本不匹配由 NeoForge 在握手时拒绝。**

### 14.2 协议升级流程

```java
// 新协议版本
PayloadRegistrar registrar = event.registrar("2");   // 旧版 "1" → 无法连接

// 旧 payload 类型不再注册（直接移除，无需保留）
// 新 payload 类型注册：
registrar.playToClient(S2CRtsStorageSyncPayload.TYPE, ...);
```

- 升级即破坏性变更，客户端与服务端必须同步升级（NeoForge 握手强制）
- 无需 `protocol` 参数标记、无需服务端分流、无需客户端响应类型判定
- 旧客户端/旧服务端在升级后被版本检查拒绝，提示更新 mod

### 14.3 旧机制清理（升级时直接删除）

| 组件 | 处理 |
|---|---|
| `S2CRtsStoragePagePayload` / `S2CRtsStorageDirtyPayload` | 直接删除（连同注册） |
| `RtsPageCore` / `RtsPageCache` / `RtsPagePayloadFactory` | 删除（构建链迁移客户端） |
| `RtsStoragePageBuilder` | 删除 |
| `StorageState` 旧单页逻辑（客户端） | 删除（被 repository + 查询引擎取代） |
| `REQUEST_PAGE` C2S | 保留，语义改为"触发全量 sync" |

### 14.4 未来协议升级（protocol 3）

```
同 14.2：registrar("3") → 旧客户端被拒绝 → 无兼容负担
新增/修改 payload 类型无约束，无需保留旧格式
```

**无边界情况需处理**——版本强制由 NeoForge 保障，协议演进零兼容包袱。

---

## 十五、多播与 ContainerPlayerIndex

### 15.1 目标

同一容器被 N 个玩家绑定时：**变更检测只执行一次，变更内容按各玩家消费指针多播**。避免 N 次重复的 `update()` slot diff / 订阅消费（精妙背包等 NBT 重型比对收益明显）。

### 15.2 共享变更日志（容器级）

```java
// 容器侧（全局共享，每容器一份）
class ContainerSyncState {
    int revision;                                     // 客观计数器
    Deque<LogEntry> changeLog = new ArrayDeque<>();   // (revision, 变更内容)，上限 64

    void append(ChangeContent c) { ... }

    // 由 RtsStorageTickService 持有:
    // Map<ContainerKey, ContainerSyncState> containerStates
    // 多播目标（绑定玩家列表）统一从 ContainerPlayerIndex 查询（见 15.3），此处不重复持有
}
```

### 15.3 ContainerPlayerIndex 挂载点

**单例服务 `ContainerPlayerIndex`**，核心提供：

```java
public final class ContainerPlayerIndex {
    private final Map<ContainerKey, Set<UUID>> containerToPlayers = new HashMap<>();

    // ── 挂载点 1: 绑定/解除绑定（RtsLinkedStorageBindingService）──
    public static void onBind(ServerPlayer player, LinkedStorageRef ref) {
        ContainerKey key = toContainerKey(ref);
        containerToPlayers.computeIfAbsent(key, k -> new HashSet<>()).add(player.getUUID());
    }

    public static void onUnbind(ServerPlayer player, LinkedStorageRef ref) { ... }

    // ── 挂载点 2: 玩家上线重建（PlayerEvent.LoggedIn → RtsServer 注册钩子）──
    public static void indexPlayer(ServerPlayer player) {
        // 遍历 session.linkedStorageInfo.getAll() → 逐个 onBind
        // 未来: 从 global_bindings.json 重建（见 11.2）
    }

    // ── 挂载点 3: 玩家下线清理（PlayerEvent.LoggedOut）──
    public static void deindexPlayer(ServerPlayer player) { ... }

    // ── 查询 ──
    public static Set<UUID> getBoundPlayers(ContainerKey key) { ... }
}
```

**调用链**：

```
LINK_STORAGE C2S → RtsBindingServiceImpl.linkStorage()
  → RtsLinkedStorageBindingService.linkStorage()     ← 修改 linkedStorageInfo
  → ContainerPlayerIndex.onBind(player, ref)          ← ★ 挂载点（新增一行调用）
  → collector.markLinkedInfoDirty()                   ← 通知推送

UNLINK_STORAGE → ... → onUnbind(player, ref) + markLinkedInfoDirty()
UPDATE_LINKED_STORAGE → ... → 无需改索引（模式/优先级不影响绑定关系），仅 markLinkedInfoDirty()
```

### 15.4 tick 末多播流程

```
RtsStorageTickService.tick()
  → 变更检测一次: handler.update() / BdHandlerCache.update()
    → 按 ContainerKey 写入共享 ContainerSyncState.changeLog（revision++）
      ↓
RtsStorageDeltaCollector.flushAll()（tick 末）:
  for (ContainerSyncState state : containerStates.values()) {
      if (state.changeLog 无新条目) continue;

      // 多播: 按玩家窗口序列化（内容相同，窗口不同）
      for (UUID uuid : ContainerPlayerIndex.getBoundPlayers(state.key)) {
          ServerPlayer player = server.getPlayerList().getPlayer(uuid);
          if (player == null) continue;

          PlayerContainerState ps = getPlayerState(player, state.key);
          int base = ps.appliedRevision;

          if (state.changeLog 覆盖窗口 [base+1, current]) {
              // 窗口内 → 增量多播（同一份变更内容，各自 base/newRevision）
              List<ChangeContent> window = state.changeLog.window(base + 1, current);
              sendDelta(player, key, base, current, window);
              ps.appliedRevision = current;
          } else {
              // 超窗 → 该玩家请求该容器全量（仅影响该玩家）
              requestFullSync(player, key);
          }
      }
  }
```

**同一份 `changeLog` 内容被多个玩家复用**——差异只在各自窗口的 base/newRevision 和序列化副本。

### 15.5 共享状态与玩家私有状态的边界

| 状态 | 归属 | 说明 |
|---|---|---|
| `ContainerSyncState`（revision + 日志 + 绑定列表） | **容器共享**（全局） | 变更检测一次、日志一份 |
| `PlayerContainerState.appliedRevision` | **玩家 × 容器私有** | 消费指针 |
| `RtsHandlerCache` / `BdHandlerCache` 实例 | **玩家 × 容器私有** | 每个玩家有自己的缓存（权限/计数视角可能不同），但变更检测通过共享日志去重 |

### 15.6 生命周期

```
服务端启动 → 索引空
玩家 A 登录 → indexPlayer(A) → 从 session 绑定列表填充
玩家 A 链接箱子 → onBind → 增量添加
玩家 A 解除 → onUnbind → 移除（空则删 key）
玩家 A 下线 → deindexPlayer → 清理
服务端停止 → 全部丢弃（运行时状态，不持久化）

BD 网络容器（虚拟 pos）: 所有启用 BD 的玩家共享同一 ContainerKey
  → 天然多播（BD 变更 → 所有绑定玩家同时收到）
```

### 15.7 与键值存储的关系

- BD/AE2/RS 网络存储同样注册 `ContainerKey`（虚拟 pos）→ 同一多播机制覆盖
- 变更检测共享一次（如 BD 的 `subscribeDeltaWeak` 只订阅一份，而不是每玩家一份）
- 各玩家的缓存实例（`BdHandlerCache`）仍独立，但**只从共享变更日志消费**，不重复订阅

### 15.8 简化选项（如果多播复杂度超标）

先实现"无共享日志"版本：每个玩家 collector 独立收集变更（当前架构的自然延伸），变更检测仍共享一次（handler 只 update 一次），但日志/窗口逻辑按玩家独立。多播日志作为后续优化（`ContainerPlayerIndex` 先做，日志共享后做）。

---

## 十六、配方计算客户端化

### 16.1 目标

合成面板的"可合成配方搜索/过滤/排序"计算从服务端迁移到客户端。客户端已拥有全部输入数据（配方表 + 存储聚合），计算零网络延迟、零服务端 CPU。

```
旧: 客户端输入搜索词 → C2S REQUEST_CRAFTABLES → 服务端扫描全部配方 → S2C 列表 (50-200ms)
新: 客户端输入搜索词 → 本地计算 (即时，<1ms)
```

### 16.2 客户端数据源

| 输入 | 来源 | 可用性 |
|---|---|---|
| 配方表 | `Minecraft.getInstance().level.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING)` | ✅ 登录时经 `ClientboundUpdateRecipesPacket` 全量同步，与服务端一致 |
| 存储材料 | `ClientStorageRepository`（aggregatedItems + variantLocator 的 prototype） | ✅ 容器 delta 推送后即最新 |
| 玩家背包材料 | `Minecraft.getInstance().player.getInventory()` | ✅ 本地 |
| 拼音/本地化搜索 | 已有客户端搜索工具（迁移自 `RtsPageSharedHelpers`） | ✅ |

### 16.3 ClientCraftableComputer

```java
class ClientCraftableComputer {
    // 输入: 配方表 + 存储聚合 + 玩家背包
    // 输出: 与现有 UI 兼容的合成条目列表

    /** 计算可合成列表（同步，纯本地） */
    List<CraftableResult> compute(String search, boolean showUnavailable) {
        List<AvailableCraftItem> available = snapshotAvailable();   // 从 repository 聚合
        for (RecipeHolder<CraftingRecipe> holder : getCraftingRecipes()) {
            if (!supportsWorkbenchCraftPanelRecipe(holder.value())) continue;
            CraftableCandidate candidate = buildCandidate(holder, available, search);
            ...
        }
        // 排序/分组逻辑与 RtsCraftingSearch.requestCraftables() 相同
    }
}
```

**迁移内容**（全部为纯逻辑，无服务端依赖）：
- `RtsCraftingAvailability`（回溯算法 + 缺失估计）→ 原样迁移
- `RtsCraftingUtils`（ingredient 映射/摘要/合并）→ 原样迁移
- `RtsCraftingSearch` 的搜索/排序/分组 → 迁移
- `RtsCraftingTypes`（CraftableCandidate/CraftableGroupEntry）→ 迁移到客户端（或公共模块）

### 16.4 材料快照的来源变化

```
旧（服务端）: snapshotAvailableCraftItems()
  → 遍历 handler slot + 玩家背包

新（客户端）: 从 repository 聚合构建
  → aggregatedItems (itemId → totalCount) + variantLocator 的 prototype
  → 合并玩家背包
  → 生成 List<AvailableCraftItem>（ItemStack prototype + count）
```

**NBT 变体的处理**：聚合层按 itemId 归并，prototype 取代表性变体。`ingredient.test(prototype)` 对多数配方（普通物品）正确；对依赖 NBT 变体的配方（如特定附魔书），材料充足性估计可能略偏——**可接受**（craft 操作仍由服务端权威校验兜底，失败反馈包修正）。

### 16.5 触发时机（客户端自主决定）

| 时机 | 触发 |
|---|---|
| 用户打开合成面板 | `compute(search, showUnavailable)` |
| 用户输入搜索词 | debounce 300ms 后计算 |
| 合成面板打开期间存储数据变更 | `StorageDataRefreshed` 事件 → throttle 1s 重算 |
| 用户手动点刷新 | 立即重算 |

数据更新（服务端 delta 推送）**不自动触发计算**——计算只发生在面板打开/交互时，避免后台浪费。

### 16.5.1 后台线程化（低配优化，必需）

**触发时机**：打开 RTS 即开始，与存储同步并行。

```
打开 RTS（BuilderScreen 创建）
  ① 后台线程: 配方静态解析 → ParsedRecipe 缓存   （立即启动，不依赖存储）
  ② 同时: REQUEST_PAGE → 全量 sync → repository 建立 → 增量推送
  ③ 存储数据就绪（聚合索引可用）→ 触发匹配计算（后台）
     → 完成回调（切回主线程）→ 渲染合成页签
```

即"**先存配方，等数据**"——解析与存储同步并行，匹配在两者都就绪后执行。

**三段成本与线程归属**：

| 阶段 | 内容 | 线程 | 成本（1.6GHz / 5000 配方） |
|---|---|---|---|
| A. 静态解析 | 配方 → 纯数据（材料 ID 列表/结果 ID） | 后台 | ~1.1s（会话内仅一次，缓存复用） |
| B. 材料匹配 | ParsedRecipe vs 存储聚合（HashMap） | 后台 | ~180ms/次 |
| C. 结果构建 | 排序/分页/预览 ItemStack | 主线程 | ~15ms（仅当前页） |

**实现要点**：
- 后台线程只触碰纯数据（注册 ID String），不调 `getHoverName()`/Component/i18n/渲染 API；临时 ItemStack 仅取 `getItem()` 后丢弃
- 后台线程 `setPriority(NORM_PRIORITY - 1)`，避免与主线程抢核（4 核低配）
- 输入快照：读 `aggregatedItems` 引用（O(1)），计算期间 delta 更新不影响（快照式语义）
- 完成回调切回主线程 + `dataVersion` 校验（期间已变更则丢弃）
- 任务取消标志：快速输入时丢弃旧任务（Debounce 合并）
- **ParsedRecipe 缓存会话级**：首次打开 RTS 解析一次，之后打开/搜索只做 B（180ms 后台，主线程 0 卡顿）；离开服务器释放

**收益（1.6GHz / 4 核）**：

| 指标 | 纯主线程 | 后台化 |
|---|---|---|
| 首次打开 RTS 冻结 | ~1.3s | **0**（合成页签短暂加载态） |
| 后续打开/搜索卡顿 | 180ms/次 | **0** |
| 后台 CPU | — | 首次 1.3s 占 1 核（低优先级）+ 180ms/次触发时 |
| 内存 | — | ParsedRecipe <1MB + 快照 KB 级（16GB 无压力） |

### 16.6 与服务端的衔接

| 功能 | 归属 |
|---|---|
| 可合成列表计算 | ✅ 客户端 |
| **配方实际合成**（CRAFT_RECIPE） | 服务端（权威操作，保留） |
| 合成反馈（S2CRtsCraftFeedbackPayload） | 服务端（保留） |
| 合成终端（OPEN_CRAFT_TERMINAL） | 服务端（保留） |
| 材料消耗后的存储更新 | 服务端 delta 推送（自动回流） |

### 16.7 删除清单

| 组件 | 处理 |
|---|---|
| `RtsCraftingSearch`（服务端） | 删除（客户端迁移） |
| `RtsCraftingAvailability` / `RtsCraftingUtils` / `RtsCraftingTypes`（服务端） | 迁移到客户端后删除 |
| `S2CRtsCraftablesPayload` | 删除（不再需要网络传输） |
| `REQUEST_CRAFTABLES` ActionType | 删除 |
| `RtsClientPacketGateway.sendRequestCraftables()` | 删除 |
| `RtsStorageCrafting.requestCraftables()` / `refreshCraftables()` | 删除 |
| 服务端 `RtsCraftingAPIImpl.requestCraftables()` | 删除（API 接口保留给 addon？→ 按需决定） |

### 16.8 边界情况

| 场景 | 处理 |
|---|---|
| 客户端配方表与服务端不一致 | 不可能——登录时全量同步，协议版本强制同版本 mod |
| NBT 变体导致的材料估计偏差 | 可接受；合成时服务端权威校验兜底 |
| 大型配方包（数千配方） | 本地计算 ~10-50ms，打开面板时一次，可接受 |
| 计算与 delta 推送竞态 | 计算是快照式的（一次 compute 用当时的数据），下次事件触发重算 |

---

## 十七、流体处理同步

### 17.1 流体源（三态）

| 流体源 | 实现 | 身份 |
|---|---|---|
| 普通方块流体 handler | `LinkedFluidHandler`（`IFluidHandler`，tank 槽位式） | `ContainerKey("rts:fluid"?, dim, pos)` |
| 内部流体缓冲 | `sessionFlags.internalFluidMb`（Map\<String,Long\>，玩家私有） | 虚拟容器 `ContainerKey(INTERNAL_FLUID, dim, SPECIAL_POS)` |
| BD 网络流体 | `FluidUnifiedStorageHandler`（addon 提供） | `ContainerKey(BEYOND_DIMENSIONS, dim, ZERO)` |

### 17.2 协议：流体统一走 Entry 协议

流体本质是 `fluidId → amount(mb)` 结构，天然匹配键值协议。**用户视角只看 fluidId → amount/capacity，tank 索引无意义**（与物品不同）。

```java
// 流体 key（普通方块/内部缓冲）
StableStackKey(typeId = "rts:fluid", serializedKey = 规范化 fluidId)

// BD 流体 key（addon 提供 codec）
StableStackKey(typeId = "bd:fluid", serializedKey = BD FluidStackKey 序列化)

// EntryChange 增加容量字段（物品恒 0）
record EntryChange(
    StableStackKey key,
    long newAmount,          // 物品=数量，流体=mb
    long newCapacity,        // 物品=0，流体=容量 mb（显示 "x/y mb" 用）
    @Nullable ItemStack prototype   // 物品=原型栈，流体=桶渲染栈
) {}
```

**StableStackKey.typeId 已天然区分物品/流体**——客户端按 typeId 路由到 `aggregatedItems` 或 `aggregatedFluids`，无需额外标记。

### 17.3 普通方块流体容器（RtsFluidHandlerCache）

```java
class RtsFluidHandlerCache implements StorageCache {
    // tank 快照: Map<Integer, CachedTank>（tank 索引 → fluidId/amount/capacity）
    // 变更检测: update() → 遍历 getTanks() → diff → 输出 EntryChange
    // 全量: snapshotAll() → 所有非空 tank → EntrySnapshot
}
```

- 与物品 `RtsHandlerCache` 同构（tank 索引 ↔ slot 索引），但输出 EntryChange（fluidId 聚合语义）
- 通过 `StorageCacheProvider.canHandle()` 判定：handler 是 `IFluidHandler` → 流体 provider（核心内置，`providerId="rts:fluid"`）
- 挂载：`RtsAggregateStorage` 挂载的是 IItemHandler——流体需要**独立的流体聚合**（见 17.5）

### 17.4 内部流体缓冲（虚拟容器）

```
ContainerKey("rts:internal_fluid", dim, SPECIAL_POS)
变更时机: RtsFluidBufferService.insertIntoBuffer/extractFromBuffer（execute 时）
  → collector.markInternalFluidDirty() 或直接走虚拟容器 Entry 日志
容量: RtsFluidBufferService.internalFluidCapacityMb(player)（随升级变化，全量时下发）
```

### 17.5 流体变更收集（与物品并行）

物品与流体**不共享 `RtsAggregateStorage`**（其 insert/extract 是物品语义）。流体侧独立但对称：

```
RtsStorageTickService
├── 物品侧: RtsAggregateStorage（IItemHandler 挂载）
└── 流体侧: RtsFluidAggregate（新增，IFluidHandler 挂载）
      ├── RtsFluidHandlerCache（普通方块 tank diff）
      ├── 内部缓冲虚拟容器（操作时 mark）
      └── BD 流体（addon FluidProvider 的 StorageCache）
      → tickUpdate() → List<HandlerDelta> → 同一 RtsStorageDeltaCollector
```

```
collector 输出统一:
  S2CRtsStorageSyncPayload.containers:
    EntryUpdate(key=容器A, [EntryChange(rts:fluid/lava, 8000, 10000, 桶原型)])
    EntryUpdate(key=内部流体, [EntryChange(rts:fluid/water, 3000, 50000, 桶原型)])
```

- **物品与流体共用同一容器区段与版本机制**（ContainerSyncState 日志按 ContainerKey 记录，流体容器同样参与多播）
- 流体变更检测成本低（tank 数远小于 slot 数）

### 17.6 客户端

```java
// repository 新增
Map<String, AggregatedFluid> aggregatedFluids;   // fluidId → amount/capacity/mode

class AggregatedFluid {
    final String fluidId;
    final String label;           // 流体显示名（渲染时构建）
    long totalAmount;             // mb
    long totalCapacity;           // mb
    byte bestMode;                // BIDIRECTIONAL > EXTRACT_ONLY
}
```

- **显示**：与物品一致——**变体行平铺**（每个 fluidId 一行：桶图标 + label + "x/y mb" + 模式），排序/搜索/分页同物品查询引擎
- 渲染预览：`FluidUtil.getFilledBucket(fluidStack)`（渲染时构建，主线程）
- `FluidEntry` 现有模型可复用（client/domain/state/FluidEntry.java）

### 17.7 操作链路（权威保留）

| 操作 | 归属 | 说明 |
|---|---|---|
| `STORE_FLUID` | 服务端（保留） | 排空容器 → 网络（`RtsFluidNetworkOperator`）→ delta 回流 |
| `PLACE_FLUID` | 服务端（保留） | 提取网络 → 世界放置（`RtsFluidWorldPlacer`）→ delta 回流 |
| 流体计数/缓冲 | 服务端（保留） | `RtsFluidBufferService` / `RtsFluidNetworkOperator` 不变 |
| 失败反馈 | 复用 `S2CRtsOperationFeedbackPayload` | kind=fluid |

### 17.8 删除清单（协议升级时）

| 组件 | 处理 |
|---|---|
| `S2CRtsStoragePagePayload` 的流体字段（fluidIds/Amounts/Capacities/Modes） | 删除（并入 Entry 协议） |
| `RtsPageCore.build()` 中流体收集逻辑 | 删除（迁移到 RtsFluidHandlerCache + collector） |
| `RtsPagePayloadFactory` 流体相关 | 删除 |
| 客户端 `StorageState.applyPayloadEntries()` 流体解析 | 删除（repository.aggregatedFluids 取代） |

### 17.9 边界情况

| 场景 | 处理 |
|---|---|
| 多 tank 同流体（如 AE2 多单元） | 聚合为一个 fluidId → 总量/总容量（客户端聚合，服务端按 tank diff 输出同 fluidId 多条 → 客户端差值合并） |
| 流体 capacity 动态变化（升级） | 全量 sync 时下发；增量时容量变化也输出 EntryChange（newCapacity 不同即视为变更） |
| extract-only 流体链接 | 与物品一致：客户端本地按容器 mode 标注，服务端不逐玩家过滤 |
| BD 流体 | 走 addon FluidProvider 的 StorageCache（subscribeDelta 同物品机制） |

---

## 十八、数值超限处理方案

### 18.1 风险清单

| # | 风险点 | 位置 | 当前状态 |
|---|---|---|---|
| 1 | 聚合计数 long 溢出（饱和失真） | `RtsCountUtil.saturatedAdd` 饱和到 `Long.MAX_VALUE` | 真实值丢失，饱和后差值维护错乱 |
| 2 | ItemStack count int 上限（2^31-1） | `setCount((int)Math.min(...))` 截断 | 显示截断正确，但**操作**有风险 |
| 3 | FluidStack amount int 上限（2^31-1 mb） | `RtsFluidNetworkOperator` 返回 int | **单次操作超 2^31 mb 溢出为负** |
| 4 | 操作请求量（C2S amount）超 int | `LINKED_PICKUP` 等 amount 字段 | 需 long + 服务端分批 |
| 5 | 饱和值显示 | `NumberFormatter` 有 INF；`GridSlotRenderer.formatAmount` 无 | 格式化入口不统一 |
| 6 | revision / 序号 int 溢出 | 每容器 revision++ | 低概率（每 tick 变更需 68 年），防御性处理 |
| 7 | 客户端差值维护与服务端饱和不一致 | `applyEntryChange` diff = new - old | 服务端饱和 → 客户端 diff 错误 |

### 18.2 设计原则

```
计数与操作全链路 long——网络存储原生支持（BD/AE2/RS 的 IO API 均为 long 参数）
仅 IItemHandler / IFluidHandler 边界（普通容器、玩家背包）受 int 限制 → 适配层分批
饱和是最后防线——饱和即触发该容器全量（恢复一致性）
```

**关键事实**（已核实三个模组源码）：

| 模组 | IO API | 数量类型 |
|---|---|---|
| BD | `UnifiedStorage.insert(IStackKey, long, boolean)` / `extract(IStackKey, long, boolean, boolean)` | `long` ✅ |
| AE2 | `MEStorage.insert(AEKey, long, Actionable, IActionSource)` / `extract(...)` | `long` ✅ |
| RS2 | `InsertableStorage.insert(ResourceKey, long, Action, Actor)` / `ExtractableStorage.extract(...)` | `long` ✅ |

**网络存储之间转移全程 long 单次完成，无需分批。int 分批只发生在普通容器/玩家背包的适配层。**

### 18.3 各层策略

**（1）聚合层（服务端 / 客户端）**：

```java
// 取消静默饱和——使用检测式累加
class RtsCountUtil {
    /** 返回是否溢出（true = 已饱和到 Long.MAX_VALUE） */
    public static boolean safeAdd(long[] out, long a, long b) {
        if (a == Long.MAX_VALUE || b == Long.MAX_VALUE
                || Long.MAX_VALUE - a < b) {
            out[0] = Long.MAX_VALUE;
            return true;              // 溢出标记
        }
        out[0] = a + b;
        return false;
    }
}
```

- **客户端差值维护**：`diff = newAmount - oldAmount` 时，若任一端为 `Long.MAX_VALUE` → 不做差值，标记该条目"超限"，等待下一次全量 sync 重建（或直接对条目做绝对值覆盖——delta 包携带的 newAmount 本身就是绝对值，客户端**应直接覆盖**而非差值！）

> **关键修正**：EntryChange/SlotChange 携带的是**绝对新值**（newAmount/newCount），客户端直接覆盖即可，差值只在**聚合索引**（aggregatedItems）增量维护时使用。聚合索引的差值若遇饱和值 → 改为对该 itemId 全量重算（O(1) 条目级）。

**（2）操作执行（分层：long 直通 / int 分批）**：

```java
// StorageCache 接口：amount 全 long
public interface StorageCache {
    ExtractResult extract(ServerPlayer player, StableStackKey key, long amount);
    long insert(ServerPlayer player, StableStackKey key, long amount, boolean simulate);
}

// ── 键值存储（BD/AE2/RS）：long 直通，零分批 ──
// BdHandlerCache:
public long extract(ServerPlayer player, StableStackKey key, long amount, boolean simulate) {
    ItemStackKey bdKey = BdCodec.decode(key);              // 反序列化
    KeyAmount out = storage.extract(bdKey, amount, simulate, false);   // 原生 long
    return out.amount();
}
// Ae2HandlerCache:
public long extract(...) {
    AEKey aeKey = Ae2Codec.decode(key);
    return network.getStorage().extract(aeKey, amount, Actionable.MODULATE, source);  // 原生 long
}
// RsHandlerCache:
public long extract(...) {
    ResourceKey rsKey = RsCodec.decode(key);
    return storage.extract(rsKey, amount, Action.EXECUTE, actor);                      // 原生 long
}

// ── 普通容器（IItemHandler）：适配层 int 分批（唯一需要分批的地方） ──
// RtsHandlerCache（现有类适配为 StorageCache，签名见 3.1 接口）:
public ExtractResult extract(ServerPlayer player, StableStackKey key, long amount) {
    long remaining = amount;
    while (remaining > 0) {
        int batch = (int) Math.min(remaining, Integer.MAX_VALUE);
        ItemStack part = handler.extractItem(slot, batch, false);
        remaining -= part.getCount();
    }
    return new ExtractResult(key, amount - remaining, false);
}
```

**流体操作返回值 int → long**（`RtsFluidNetworkOperator` / `RtsFluidBufferService`，内部已 long 计算仅 cast 截断）——普通 `IFluidHandler.fill/drain` 为 int，同样在适配层分批；BD 流体 `FluidUnifiedStorageHandler` 走 `UnifiedStorage` 原生 long。

**（3）传输（协议字段全 long）**：

| 字段 | 类型 | 编码 |
|---|---|---|
| `SlotChange.newCount` | long | `writeVarLong` ✅ |
| `EntryChange.newAmount` / `newCapacity` | long | `writeVarLong` ✅ |
| 操作 C2S `amount` | long | `writeLong`（第 12 章明确） |
| 聚合 `totalCount` | long | `writeVarLong` ✅ |
| 流体 `amount` / `capacity` | long | `writeVarLong` ✅ |

**（4）显示（统一格式化，SI 国际单位制）**：

`NumberFormatter` 作为**唯一**格式化入口，覆盖全部数值显示场景（物品数量、流体量/容量、百分比）。数值前缀使用 **SI 国际单位制标准**：K(10³)、M(10⁶)、G(10⁹)、T(10¹²)、P(10¹⁵)、E(10¹⁸)：

```java
public final class NumberFormatter {
    // ── 物品数量 ──
    /** 紧凑显示（槽位角标 / 网格行）: 1.2K / 34.5M / 2.1G / 8.5T / 3.2P / 9.22E，饱和 → ∞ */
    public static String compactCount(long value);

    /** 完整显示（tooltip / 详情面板）: 千分位分组 "1,234,567,890" */
    public static String fullCount(long value);

    // ── 流体 ──
    /** 紧凑显示（槽位角标）: "1.5K B" / "2.3G B"（桶 = mb/1000，SI 前缀） */
    public static String compactFluidAmount(long milliBuckets);

    /** 量/容量显示（网格行）: "128.5K B / 256.0K B"；容量为 0 或负 → 仅显示量 */
    public static String fluidRatio(long amountMb, long capacityMb);

    /** 完整显示（tooltip）: "128,500 B (128,500,000 mb)" */
    public static String fullFluidAmount(long milliBuckets);
}
```

**SI 分段规则**（`compactCount` / `compactFluidAmount` 共用）：

| 值域 | 前缀 | 精度 | 示例 |
|---|---|---|---|
| < 1,000 | — | 整数 | 999 |
| 1,000 ~ 9,999 | K | 2 位小数 | 1.5K |
| 10,000 ~ 99,999 | K | 1 位小数 | 34.5K |
| ≥ 100,000 | K | 整数 | 234K |
| 10⁶ 段 | M | 同上（2位/1位/整数） | 2.35M / 12.3M / 345M |
| 10⁹ 段 | G | 同上 | 2.1G / 12.3G |
| 10¹² 段 | T | 同上 | 8.5T |
| 10¹⁵ 段 | P | 同上 | 3.2P |
| 10¹⁸ 段 | E | 同上 | 9.22E（long 上限附近） |
| ≥ Long.MAX_VALUE | ∞ | — | ∞ |

**规则**：
- 负数统一 clamp 为 0（`Math.max(0, value)`）
- 饱和值（`>= Long.MAX_VALUE`）物品显示 `∞`；流体按桶换算后同规则（`∞ B`）
- `fullCount` 使用 `String.format("%,d", value)` 千分位分组（渲染成本低，仅 tooltip 用）
- `GridSlotRenderer.formatAmount` **删除**，委托 `NumberFormatter.compactCount`（消除重复实现）
- `GridSlotRenderer.drawAmountText` / tooltip 调用点改走 `NumberFormatter`

**各 UI 场景的取值**：

| 场景 | 方法 | 数据源 |
|---|---|---|
| 物品网格槽位角标 | `compactCount` | `AggregatedEntry.totalCount` |
| 物品行数量 | `compactCount` | `FlatDisplayEntry.count` |
| 物品 tooltip | `fullCount`（"×1,234,567,890"） | 同上 |
| 流体槽位角标 | `compactFluidAmount` | `AggregatedFluid.totalAmount` |
| 流体行量/容量 | `fluidRatio` | `totalAmount` / `totalCapacity` |
| 流体 tooltip | `fullFluidAmount` | 同上 |
| 饱和条目 | `∞` / `∞ B` | 溢出标记（19.3(1)） |

**（5）饱和 → 全量恢复（一致性兜底）**：

```
服务端聚合遇溢出（safeAdd 返回 true）:
  → 该容器 revision 正常递增，但增量包对溢出条目输出 newAmount=Long.MAX_VALUE
  → 客户端覆盖后聚合索引标记"超限"
  → 可选：服务端对溢出容器标记 fullSyncRequired（下个 tick 推全量，重建客户端基线）
```

**（6）revision / 序号防御**：

```java
// 每容器 revision 到 Integer.MAX_VALUE - 1024 时:
//   强制该容器全量（generation 语义重演）→ revision 归零
// 分片 sessionId 同理（回绕前重置）
// 概率极低，仅防御性代码（~5 行）
```

### 18.4 实际可行性评估

| 场景 | 真实风险 | 处理 |
|---|---|---|
| 单物品 > 2^31（21 亿个泥土） | AE2/BD/RS 大网络可能（长时间挂机积累） | 计数 long 无损 ✅；网络间转移 long 直通 ✅；显示 SI（K/M/G/T/P/E）✅；仅落玩家背包时 int 分批 ✅ |
| 单物品 > 2^63 | 物理不可能（每 tick 塞 20 亿需 1.4 万年） | 饱和兜底 + ∞ 显示 |
| 流体 > 2^31 mb（约 215 万桶） | BD 网络理论可能 | 计数/容量 long ✅；BD 流体 `FluidUnifiedStorageHandler` 原生 long ✅；普通 `IFluidHandler` 适配层分批 |
| 单次操作 > 2^31 个 | 客户端 UI 限制（每次点击提取量有限） | 网络存储 long 直通 ✅；普通容器适配层分批防御 ✅ |

**核心结论：数量级问题在键值存储上不存在（API 原生 long），int 限制是 IItemHandler/IFluidHandler 适配层（普通容器/玩家背包）的局部问题，分批只发生在该边界。**

### 18.5 实施清单

| 文件/组件 | 改动 |
|---|---|
| `RtsCountUtil`（common） | 增加 `safeAdd` 溢出检测；保留 `saturatedAdd` 兼容旧调用 |
| `StorageCache` 接口 | `extract(..., long amount)` / `insert(..., long amount, ...)` 全 long 签名 |
| 键值 addon（BD/AE2/RS） | cache 实现直接调网络原生 long API（零分批），见 18.3(2) |
| 普通容器适配层（`RtsHandlerCache` / `RtsFluidHandlerCache`） | int 分批（唯一需要分批处） |
| `RtsFluidNetworkOperator` | `insertFluidIntoNetwork` / `extractFluidFromNetwork` 返回 long |
| `RtsFluidBufferService` | `insertIntoBuffer` / `extractFromBuffer` 返回 long |
| 客户端 `applyEntryChange` | 绝对值覆盖（非差值）+ 聚合索引差值遇饱和 → 条目级重算 |
| `NumberFormatter` | 扩展为唯一格式化入口：`compactCount`/`fullCount`/`compactFluidAmount`/`fluidRatio`/`fullFluidAmount`；饱和 → `∞`（见 18.3(4)） |
| `GridSlotRenderer` | 删除 `formatAmount` 重复实现，角标/渲染委托 `NumberFormatter` |
| 第 12 章操作链路 | C2S `amount` 明确为 long（`writeLong`） |
| revision 防御 | 每容器 revision 回绕前强制全量 |

---

## 十九、远程菜单 / GUI 绑定同步

### 19.1 现有机制（已核实）

**服务端**（`RtsRemoteMenuService`）：
- `relaxOpenedMenuValidation` — 反射替换 `Container`/`ContainerLevelAccess`，绕过距离校验（远程容器菜单保持打开）
- `markRemoteMenuOpen` — 记录 `remoteMenuContainerId` + `remoteMenuPos`
- `sendRemoteMenuOpenHint` — 发送 `S2CRtsRemoteMenuHintPayload(pos)` + vanilla `ClientboundBlockUpdatePacket` + `ClientboundBlockEntityDataPacket`

**客户端**：
- `RemoteMenuModule` — tick 监控 `containerMenu` 状态，dispatch `StateEvent.RemoteMenuOpened/Closed`
- `ContainerScreenPanel` — BuilderScreen 浮动窗口叠加层（`ScreenCoordinator` 管理）
- `RtsClientNetworkHandlers.handleRemoteMenuHint` — **当前为空**（未实现）

**guiBindings**（用户已确认**不修改语义**）：8 格固定数组，每格 = 远程容器快捷打开（pos + dimension + label + 图标 itemId + face）。当前同步在 `S2CRtsStoragePagePayload.guiBindingLabels/guiBindingItemIds` 中随页面全量发送。

### 19.2 新架构下的归属

| 数据 | 归属 | 同步方式 |
|---|---|---|
| guiBindings（8 格数组） | **非容器区段**（`GuiBindingsUpdate`） | 初始全量 + 变更时增量（单格或整体） |
| 远程菜单打开提示（BlockPos） | **独立即时 S2C**（`S2CRtsRemoteMenuHintPayload` 保留） | 打开时即时发送（不走 storage sync 区段） |
| 远程菜单内容同步 | **vanilla 菜单机制**（不变） | `ServerboundContainerClick` 等 vanilla 包，不经过 RTS 推送 |
| 远程菜单容器的 RTS 视图 | 该容器也是 linked 容器 | **RTS delta 推送正常进行**（网格同步更新） |

### 19.3 GuiBindingsUpdate 区段

```java
// S2CRtsStorageSyncPayload 中新增区段（非容器）
record GuiBindingsUpdate(
    @Nullable List<GuiBindingEntry> entries,   // 变更的绑定格（增量）；全量 = 8 格全发
    boolean full                               // true = 全量替换
) {}

record GuiBindingEntry(
    byte slotIndex,          // 0-7
    @Nullable GuiBindingData data   // null = 清除该格
) {}

record GuiBindingData(
    long posPacked,          // BlockPos
    String dimension,        // 维度 ID
    String label,            // 自定义标签
    String itemId,           // 图标物品 ID
    byte face                // Direction 3D 值
) {}
```

- 变更时机：`RtsGuiBindingHelper.setGuiBinding()` 成功后 → `collector.markGuiBindingsDirty()`
- 增量：仅变更格（`entries` 1-8 条）；全量：`full=true` 8 格全发
- 客户端应用：`repository.guiBindings[slotIndex] = data`（或清除）

### 19.4 远程菜单交互链路（新架构不变的部分）

```
玩家点击 GUI 绑定格
  → C2SAction(OPEN_GUI_BINDING, {slotId})
    → 服务端 RtsBindingServiceImpl.openGuiBinding()
      → 打开远程容器菜单（markRemoteMenuOpen + relaxValidation）
      → sendRemoteMenuOpenHint(player, pos)   ← S2C 即时包 + vanilla 方块刷新
  → 客户端:
      RemoteMenuModule 检测 containerMenu → ContainerScreenPanel 叠加显示
      handleRemoteMenuHint 补齐实现（见 19.5）
      vanilla 菜单内容同步（container slots）→ 不经过 RTS 推送
      → 该容器若是 linked → RTS delta 推送同时更新存储网格
  → 关闭:
      C2SAction(CLOSE_REMOTE_MENU) → 服务端 closeTracked
      客户端 RemoteMenuModule → RemoteMenuClosed 事件 → ContainerScreenPanel 关闭
```

### 19.5 handleRemoteMenuHint 补齐

当前空实现，需补：

```java
public static void handleRemoteMenuHint(S2CRtsRemoteMenuHintPayload payload, IPayloadContext ctx) {
    ctx.enqueueWork(() -> {
        // 1. 记录远程菜单目标位置（供 ContainerScreenPanel 锚定/高亮）
        RemoteMenuModule rmm = kernel().module(RemoteMenuModule.class);
        if (rmm != null) rmm.applyRemoteMenuHint(payload.pos());
        // 2. 方块状态/BE 数据已由 vanilla 包刷新（服务端已发），无需额外处理
        // 3. 若该容器在 repository 中 → 请求局部全量（远程菜单打开时内容新鲜度保障）
        //    可选：容器未同步时 requestFullSyncFor(pos)
    });
}
```

### 19.6 远程菜单与存储网格的一致性

```
远程菜单打开期间:
  vanilla 菜单槽位内容 = 服务端权威（每次操作经 vanilla 包同步）
  RTS 存储网格 = 容器 delta 推送（同容器）

两者并行更新同一容器的不同视图，数据源相同（服务端 handler），最终一致。
无特殊一致性处理需要——delta 推送本来就反映真实状态。
```

### 19.7 边界情况

| 场景 | 处理 |
|---|---|
| 远程菜单打开时容器被破坏 | vanilla 菜单关闭（服务端校验）→ RemoteMenuClosed；delta 推送容器移除/空 |
| GUI 绑定目标跨维度 | `GuiBindingData.dimension` 携带，OPEN_GUI_BINDING 时服务端校验当前维度（现有语义，不修改） |
| 远程菜单打开期间存储 delta 大变更 | 网格正常更新（19.6），ContainerScreenPanel 内容由 vanilla 同步 |
| 客户端 hint 丢失（网络抖动） | 无状态——ContainerScreenPanel 由 containerMenu 检测驱动，hint 仅辅助定位 |

### 19.8 删除清单（协议升级时）

| 组件 | 处理 |
|---|---|
| `S2CRtsStoragePagePayload.guiBindingLabels/guiBindingItemIds` | 删除（并入 `GuiBindingsUpdate` 区段） |
| `RtsStorageUiPayloads.buildGuiBindingLabelPayload/buildGuiBindingItemIdPayload` | 删除 |
| `handleRemoteMenuHint` 空实现 | 补齐（见 19.5），包保留 |

---

## 二十、事件体系定义

### 20.1 定位

`StateEvent`（`client/kernel/StateEvent.java`，sealed interface + record）是客户端**数据层 → UI 层**的解耦通道。改造后数据层（`ClientStorageRepository` / 查询引擎 / 同步收集器）只负责 dispatch 事件，UI 层（BuilderScreen 面板体系）通过 `FeatureModule.onSessionEvent()` 或监听器按需消费——前端接驳无需知道数据层实现。

**消费方选择时机原则**：事件只通知"数据变了"，UI 层自主决定是否重算/刷新（如配方计算：面板打开时才响应 `StorageDataRefreshed` 并 throttle）。

### 20.2 现有事件（保持不变）

```java
RtsToggled(boolean enabled)
AnchorUpdated(double x, double y, double z, double maxRadius)
BuilderModeChanged(BuilderMode mode)
StoragePageLoaded(int revision, S2CRtsStoragePagePayload payload)   // 旧协议保留（降级路径）
CraftFeedbackReceived(CraftFeedbackInfo info)
DamageTaken(float amount, boolean lowHealth, float health)
WorkflowProgressed(int slot)
PlayerDied()
BlueprintCaptureComplete(BlockPos min, BlockPos max)
ItemSelected(String itemId, String label)
RemoteMenuOpened()
RemoteMenuClosed()
Custom(String type, Object data)
```

### 20.3 新增事件（完整定义）

**（1）存储数据事件**：

```java
/** 仓库整体数据版本变化（任何容器/区段变更后）——UI 层据此决定是否刷新视图 */
record StorageDataRefreshed(int dataVersion) implements StateEvent {}

/** 细粒度：具体容器的具体条目变更——供局部刷新/配方重算判定 */
record ContainerItemsChanged(
    ContainerKey containerKey,        // api/storage 类型
    Set<String> changedItemIds        // 变更的 itemId（物品）/fluidId（流体）
) implements StateEvent {}
```

**（2）同步状态事件**（驱动"正在同步"指示器）：

```java
/** 同步进度更新（全量 sync 分片/扫描进度） */
record SyncProgress(
    byte progressKind,        // 0=无, 1=counted（"正在扫描容器 x/y"）, 2=named（"正在同步 xxx..."）
    int progressCurrent,
    int progressTotal,
    @Nullable String progressName
) implements StateEvent {}

/** 同步完成（分片收齐/全量应用完成）——隐藏进度指示器 */
record SyncCompleted() implements StateEvent {}

/** 同步失败（分片超时等）——显示失败态，提示重试 */
record SyncFailed(String reason) implements StateEvent {}

/** 基线断裂，需重新全量（客户端主动请求后触发） */
record FullSyncRequired(@Nullable ContainerKey containerKey) implements StateEvent {}
// containerKey = null 表示整体全量；非 null 表示单容器局部全量
```

**（3）操作反馈事件**（客户端先行校验 + 服务端失败反馈包的统一出口）：

```java
/** 服务端失败反馈包到达（S2CRtsOperationFeedbackPayload） */
record OperationFeedback(
    byte kind,                // 0=extract, 1=insert, 2=craft, 3=drop...
    byte failureCode,         // 0=permission, 1=empty, 2=insufficient, 3=container_missing, 4=unknown
    @Nullable String detail   // 可选详情（物品 ID 等）
) implements StateEvent {}

/** 客户端先行校验拦截（本地拒绝，零网络） */
record OperationRejected(
    byte kind,
    String reason             // "permission" / "insufficient" / "stale_revision"...
) implements StateEvent {}
```

**（4）缓存生命周期事件**：

```java
/** repository 清空（离开服务器 / RTS 会话结束清理） */
record StorageDataCleared() implements StateEvent {}

/** 仓库模式启用/降级（协议切换判定结果：true=新仓库，false=旧页面降级） */
record RepositoryModeChanged(boolean repositoryEnabled) implements StateEvent {}
```

### 20.4 事件触发源与消费方映射

| 事件 | 触发源（数据层/后端） | 消费方（UI 层/前端） | 消费时机策略 |
|---|---|---|---|
| `StorageDataRefreshed` | `repository.applySyncPayload()` 末尾 | 存储网格、配方计算 | 面板打开时 throttle 1s；关闭时忽略 |
| `ContainerItemsChanged` | 容器 delta 应用后 | 配方重算判定（交集判断）、局部条目动画 | 仅相关 itemId 命中时 |
| `SyncProgress` | 分片/全量进度更新 | "正在同步"指示器 | 实时显示 |
| `SyncCompleted` | 分片收齐合并后 | 指示器隐藏 + 视图刷新 | 立即 |
| `SyncFailed` | 分片超时/版本异常 | 失败提示 + "点击重试" | 立即 |
| `FullSyncRequired` | 客户端检测到基线断裂 | 自动发起全量请求（数据层也可自行处理） | 自动 |
| `OperationFeedback` | `S2CRtsOperationFeedbackPayload` handler | 操作失败提示 + 本地修正 | 立即 |
| `OperationRejected` | `RtsClientPacketGateway` 先行校验 | 前端提示（可选） | 点击时 |
| `StorageDataCleared` | `repository.clearAll()` | UI 状态重置 | 会话结束 |
| `RepositoryModeChanged` | 协议判定结果 | 数据源切换（仓库 vs 旧页面） | 会话锁定 |

### 20.5 与现有分发机制的衔接

```java
// kernel().dispatch(event) → FeatureModule.onSessionEvent(event)
// 现有模块示例：
// StorageModule.onSessionEvent(StateEvent event) {
//     if (event instanceof StateEvent.StorageDataRefreshed e) {
//         // 本地查询刷新视图（前端接驳点）
//     }
// }
```

- **新增事件全部走现有 `kernel().dispatch()` 机制**，无新基础设施
- 事件只携带数据层数据（`ContainerKey`/itemId/dataVersion/进度），**不携带 UI 类型**——前端按需消费
- `ContainerItemsChanged` 的 `changedItemIds` 为快照集合（不可变拷贝），避免并发修改

### 20.5.1 UI 事件接口（StateEventBus / StateEventListener）

现有 `dispatch` 只通知 `FeatureModule`（模块体系）。对 UI 层（面板组件/自定义屏幕，非 FeatureModule）开放**统一订阅接口**：

```java
// ── 监听器接口（UI 层实现，@FunctionalInterface）──
public interface StateEventListener {
    void onStateEvent(StateEvent event);
}

// ── 事件总线接口（UI 订阅契约 + 数据层触发入口）──
public interface StateEventBus {
    /** UI 订阅事件（注册后收到所有 dispatch 的事件） */
    void subscribe(StateEventListener listener);

    /** UI 取消订阅 */
    void unsubscribe(StateEventListener listener);

    /** 数据层触发事件（内部实现：通知 FeatureModule + UI 订阅者 + replay 缓冲） */
    void dispatch(StateEvent event);
}

// ── 实现：RtsClientKernel implements StateEventBus ──
// 新增字段: List<StateEventListener> uiListeners（CopyOnWriteArrayList）
// dispatch() 逻辑扩展（不改现有行为）:
//   1. replayBuffer 记录（现有）
//   2. 通知全部 FeatureModule.onSessionEvent()（现有）
//   3. 通知全部 uiListeners.onStateEvent()（新增）
// 订阅者注册后回放 replayBuffer（与模块 replayStateTo 对齐）
```

**UI 使用示例**：

```java
// UI 组件（前端）注册:
RtsClientKernel.get().subscribe(event -> {
    if (event instanceof StateEvent.StorageDataRefreshed e) {
        // 刷新存储视图（本地查询）
    } else if (event instanceof StateEvent.SyncProgress p) {
        // 更新"正在同步"指示器
    }
});

// 数据层（后端）触发:
kernel().dispatch(new StateEvent.StorageDataRefreshed(repository.dataVersion()));
kernel().dispatch(new StateEvent.ContainerItemsChanged(key, changedIds));
```

**关键点**：
- `StateEventListener` / `StateEventBus` 位于 `client/kernel` 包（客户端数据层，后端可独立完成）
- `RtsClientKernel` 实现接口为**纯新增**（字段 + 方法），不改现有 dispatch 行为与 FeatureModule 路径
- 订阅者线程安全：`CopyOnWriteArrayList`（UI 注册/注销与 dispatch 并发安全）
- UI 组件在 BuilderScreen 初始化/销毁时订阅/注销（生命周期对齐）

**代码状态**（已创建，纯新增文件）：
- `rtsbuilding-api/.../api/storage/ContainerKey.java` — 事件依赖的容器身份类型（含 sourceType 常量与工厂方法）
- `neoforge/.../client/kernel/StateEventListener.java` — 监听器接口
- 待建：`StateEventBus.java` 接口 + `RtsClientKernel implements StateEventBus`（新增字段与方法）+ `StateEvent` 10 个新事件 record

### 20.5.2 UI 事件接口实现计划（方式与效果）

**实施方式（4 步，全部纯新增/兼容扩展）**：

| 步骤 | 文件 | 方式 | 风险 |
|---|---|---|---|
| 1 | `api/storage/ContainerKey.java` | 新建（值类型 record，无依赖） | 无 |
| 2 | `client/kernel/StateEventListener.java` | 新建（@FunctionalInterface） | 无 |
| 3 | `client/kernel/StateEventBus.java` | 新建（接口：subscribe/unsubscribe/dispatch） | 无 |
| 4 | `client/kernel/StateEvent.java` | 编辑：**追加** 10 个新 record（不动现有 13 个） | 低（sealed interface 需补 permits？——现有用嵌套 record 于接口内，追加无破坏） |
| 5 | `client/kernel/RtsClientKernel.java` | 编辑：`implements StateEventBus` + 新增 `uiListeners` 字段（CopyOnWriteArrayList）+ `subscribe`/`unsubscribe` 方法 + `dispatch()` 末尾追加通知 uiListeners + 订阅时回放 replayBuffer | 低（仅扩展，不改现有逻辑） |

**依赖方向**（确认后写入）：
```
StateEvent（neoforge client/kernel）──引用──▶ ContainerKey（api/storage）
                                                      ▲
StateEventBus / StateEventListener（neoforge）        │ 无环：api 不依赖 neoforge
```

**效果**：

| 对象 | 效果 |
|---|---|
| 数据层（后端） | 通过 `kernel().dispatch(new StateEvent.Xxx(...))` 触发，无需知道 UI 存在；replay 机制自动覆盖后注册的订阅者 |
| UI 层（前端） | `RtsClientKernel.get().subscribe(listener)` 一行接入；按事件类型消费（StorageDataRefreshed 刷新视图 / SyncProgress 更新指示器 / OperationFeedback 提示）；BuilderScreen 生命周期内订阅/注销 |
| FeatureModule（现有） | **零影响**——dispatch 路径原样保留，模块照常接收 |
| 旧协议（前端现状） | **零影响**——不 dispatch 新事件时前端行为不变；`StoragePageLoaded` 等旧事件保留 |

**验收标准**：
- 现有功能（打开 RTS/存储浏览/合成/远程菜单）行为与实施前一致
- 新增订阅者能收到全部 10 类新事件（replay 覆盖延迟注册）
- 订阅/注销并发安全（CopyOnWriteArrayList，无死锁/遗漏）

### 20.6 与旧事件的兼容

| 关系 | 处理 |
|---|---|
| `StoragePageLoaded`（旧协议） | 保留（降级路径使用）；新协议下不再 dispatch |
| `CraftFeedbackReceived`（现有） | 保留（合成反馈仍由服务端下发） |
| `Custom` 兜底事件 | 保留（插件扩展用） |

---

## 二十一、配置项设计（Q8）

### 21.1 分类原则（延续现有哲学）

| 分类 | 归属 | 依据 |
|---|---|---|
| **用户可调、有运维/体验价值** | `ModConfigSpec` 新类（`SyncConfig.java`，独立配置文件） | 服务器管理员/玩家需要调节 |
| **内部引擎调优参数** | `RtsServiceConstants`（现有类，不入 Config） | `RtsServiceConstants` 文档注释已明确"内部参数，避免污染服务器配置文件" |

现有结构：`Config.java`（功能开关）、`PerformanceConfig.java`（渲染）、`RtsServiceConstants.java`（内部常量）。新增 **`SyncConfig.java`**（同步协议参数，server/client 双类型）。

### 21.2 入 Config 的参数（SyncConfig）

**服务端（`ModConfig.Type.SERVER`）**：

| 配置 | 类型 | 默认 | 范围 | 说明 |
|---|---|---|---|---|
| `syncPacketMtuThreshold` | int | 16384 | 1024~131072 | 分包阈值（字节），超过则分片。小 MTU 防丢包，大 MTU 减包数 |
| `syncFragmentTimeoutMs` | int | 5000 | 1000~60000 | 分片超时（客户端未收齐 → 请求全量） |
| `syncChangeLogWindow` | int | 64 | 8~1024 | 每容器变更日志窗口（超出 → 该玩家该容器全量） |
| `syncIdleTimeoutSeconds` | int | 300 | 30~3600 | soft stop 懒释放超时（RTS 关闭后超过 → 释放服务端容器缓存） |
| `syncFullSnapshotCacheMs` | int | 1000 | 0~10000 | 全量快照构建复用有效窗（0 = 关闭复用） |
| `syncMaxSegments` | int | 32 | 4~256 | 单次全量最大分片数（防御恶意超大包） |

**客户端（`ModConfig.Type.CLIENT`）**：

| 配置 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `syncRecipeBackgroundCompute` | boolean | true | 配方后台线程化开关（false = 主线程计算，低配排查用） |
| `syncSiNumberFormat` | boolean | true | SI 数值格式化开关（false = 原始数字，供前端读取） |

### 21.3 保持 RtsServiceConstants 的参数（不入 Config）

| 参数 | 当前值 | 原因 |
|---|---|---|
| 自适应 tick（MIN/MAX/DEFAULT/INITIAL/IDLE） | 1/60/8/8/15 | 既有内部调优，已隔离在 RtsServiceConstants |
| 多播玩家窗口切片细节 | — | 实现细节 |
| revision 回绕防御阈值（MAX_VALUE-1024） | — | 概率极低，纯防御 |
| 进度文本分段规则 | — | 展示细节 |
| BD 订阅交换缓冲区 | — | 实现细节 |

### 21.4 实现要点

```java
// SyncConfig.java（新类，与 Config/PerformanceConfig 同风格）
public class SyncConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.IntValue SYNC_PACKET_MTU_THRESHOLD = BUILDER
            .comment("...").defineInRange("syncPacketMtuThreshold", 16384, 1024, 131072);
    // ...

    public static final ModConfigSpec SPEC = BUILDER.build();
}
```

- 服务端参数读取点：`RtsStorageDeltaCollector`（分包/日志窗口）、`RtsStorageTickService`（懒释放）、全量快照缓存
- 客户端参数读取点：`ClientStorageRepository`（分片超时）、`ClientCraftableComputer`（后台开关）、`NumberFormatter`（SI 开关——**方法保留，开关由前端消费**）
- 配置热重载：NeoForge 配置变更事件刷新（`ModConfigEvent.Reloading`）——运行中可调（懒释放/阈值即时生效；窗口大小变更下个 tick 生效）

### 21.4.1 NeoForge 配置同步（服务器 → 客户端，自动）

**NeoForge 内置机制**：玩家加入服务器时，`ModConfig.Type.SERVER` 的配置值**自动同步到客户端**（ConfigSync），无需手动传输。

| 影响 | 说明 |
|---|---|
| **客户端读取服务端参数零区分** | 分片超时 `syncFragmentTimeoutMs` 等 SERVER 参数，客户端直接读 `SyncConfig` 即可——加入服务器后值已为服务器值（覆盖本地默认）；未连接时用本地默认（单人 integrated server 同样同步） |
| **分包/窗口/懒释放等对端一致性** | 客户端/服务端同时看到同一组参数值，无手动协商（如分片超时两端一致，不会出现客户端等 5s、服务端按 10s 处理的错配） |
| **CLIENT 类型不同步** | 配方后台开关 `syncRecipeBackgroundCompute`、SI 开关 `syncSiNumberFormat` 仅客户端本地（`ModConfig.Type.CLIENT`），服务器无法覆盖——符合"客户端体验"语义 |
| **服务器配置修改** | 服务器端改配置 → 重新加载时（或重启）生效；加入的玩家收到最新同步值。运行中 `Reloading` 事件同样触发客户端重读 |

**设计结论**：无需任何额外的"参数握手"逻辑——SERVER 参数天然两端一致（NeoForge 保障），CLIENT 参数纯本地。协议层无需携带这些配置。

### 21.4.2 配置访问接口（旧游戏版本兼容预留）

**背景**：NeoForge 1.21 的 ConfigSync 是**本版本特有**的机制。旧游戏版本（如 Forge 1.20 等）的实现没有配置同步——客户端无法自动获得服务器 SERVER 参数值。

**设计**：定义**配置访问接口**（跨版本共享），新版本用原生同步 + 默认实现，旧版本自行实现（含手动同步）：

```java
// common 模块（跨版本共享）——配置访问抽象
public interface SyncConfigBridge {

    /** 服务端配置读取（旧版本实现：返回实际配置值） */
    int packetMtuThreshold();
    int fragmentTimeoutMs();
    int changeLogWindow();
    int idleTimeoutSeconds();
    int fullSnapshotCacheMs();
    int maxSegments();

    // ── 客户端同步钩子（旧版本实现用；新版本默认空实现）──
    /** 加入服务器时被调用（旧版本：从服务端同步配置后缓存；新版本：NeoForge 已同步，无需操作） */
    default void onServerJoin() {}

    /** 服务器配置变更时（旧版本：拉取最新值；新版本：NeoForge Reloading 事件已处理） */
    default void onConfigReload() {}

    /** 服务器配置的客户端快照（旧版本：手动同步缓存；新版本：直接读本地 SyncConfig） */
    default boolean hasServerConfig() { return true; }
}
```

**版本实现对照**：

| 版本 | 配置源 | 同步方式 | 桥接实现 |
|---|---|---|---|
| NeoForge 1.21（本分支） | `SyncConfig`（ModConfigSpec） | NeoForge ConfigSync **自动** | 默认实现：直接读 `SyncConfig`；`onServerJoin`/`onConfigReload` 空操作 |
| 旧版本（Forge 1.20 等） | 各自的 config 类 | **无原生同步** | 实现 `SyncConfigBridge`：服务端发送配置包 → 客户端缓存 → 读取走缓存 |

**旧版本手动同步的参考流程**（接口已预留，具体包由旧版本实现定义）：
```
旧版本服务端: 玩家加入 → 发送"同步配置"包（携带 6 项 SERVER 参数）
旧版本客户端: 收到 → 缓存到 bridge 实现 → hasServerConfig()=true
              join 后读取参数一律走 bridge（未收到前用本地默认）
```

**约束**：
- 接口放 **common 模块**（跨版本共享，`com.rtsbuilding.rtsbuilding.util` 或 core 包）；各版本模块提供实现
- 本分支（NeoForge 1.21）提供默认实现即可（读 SyncConfig）——**接口存在但零额外逻辑**
- 客户端读取点（分片超时等）改为**经 bridge 读取**（`SyncConfigBridge` 实例），而非直接读 `SyncConfig`——为旧版本留出替换点
- 协议层仍不携带配置（新版本零开销；旧版本自行决定是否用 RTS 通道携带）

### 21.5 验收

- 默认值下行为与设计文档一致（16KB 分包/5s 超时/64 窗口/300s 懒释放/1s 快照缓存）
- 调整阈值后运行中生效（不重启服务器）
- 客户端两项开关默认开启，关闭后行为回退（主线程计算/原始数字）

---

## 二十二、addon 适配路径（Q5：rtsbuilding-api 破坏性影响）

### 22.1 兼容原则

**新接口纯新增，不破坏现有 addon**：

- `RtsStorageNetworkProvider` / `RtsFluidNetworkProvider` / `RtsBackpackProvider` 等既有接口**原样保留**——现有 addon 零改动仍可编译运行
- `StorageCacheProvider` / `StorageCache` 为**新增接口**（api/storage 包），addon **按需选择**实现
- 注册方式：`RtsCompatRegistry` 新增重载 `register(StorageCacheProvider)`（沿用现有重载模式）

### 22.2 各 addon 适配路径（当前为内置适配模块）

**当前形态**：本分支的 addon（`addons/` 目录）作为**内置适配模块**制作——随主 mod 同版本构建发布，适配代码（`StorageCacheProvider` 实现）在主构建链内，**不存在"addon 未升级"的场景**。接口/注册表结构保持开放（未来独立化为第三方模块时不变）。

| addon | 现状 | 适配内容 | 未适配时（防御性） |
|---|---|---|---|
| **addon-beyonddimensions** | `RtsBeyondDimensionsAddon`（BdDirectItemHandler + FluidUnifiedStorageHandler） | 新增 `BdStorageCacheProvider`：实现 `StorageCacheProvider`（canHandle → 判断 handler 来自本 addon）+ `BdHandlerCache`（delta 订阅 + 现读绝对值，见第五章） | 走通用 slot 适配（BD handler 是 slot 视图，功能正常、性能次优）——仅针对第三方模组未适配场景 |
| **addon-ae2** | AE2 网络 handler | 新增 `Ae2StorageCacheProvider` + `Ae2HandlerCache`（AE2 内部网格变更追踪） | 同上（slot 适配） |
| **addon-refinedstorage** | RS 网络 handler | 新增 `RsStorageCacheProvider` + `RsHandlerCache` | 同上 |
| **addon-sophisticatedbackpacks** | 背包 provider | **无需适配**——背包是普通 `IItemHandler`，内置 `SlotStorageProvider`（`canHandle` 兜底）自动接管，走 slot 协议 | 无（天然兼容） |
| **addon-ftb** | 任务/队伍集成 | **无需适配**——不涉及存储容器 | 无 |

### 22.3 注册与优先级

```java
// RtsCompatRegistry 扩展（api 模块，纯新增）
public static void register(StorageCacheProvider provider) { ... }
public static List<StorageCacheProvider> getStorageCacheProviders() { ... }

// 挂载判定（核心，RtsLinkedHandlerResolutionService / 新 collector）:
for (StorageCacheProvider p : RtsCompatRegistry.getStorageCacheProviders()) {
    if (p.canHandle(handler)) {
        cache = p.createCache(player, handler);
        break;   // 键值 provider 优先（先注册先判定）
    }
}
// 无 provider 接管 → 内置 SlotStorageProvider 兜底（rts:slot）
```

**判定顺序**：键值 provider（注册顺序）→ 内置 slot 兜底。普通容器天然落入 slot 路径。

### 22.4 协议切换时的版本关系（内置模块视角）

| 对象 | 版本机制 | 影响 |
|---|---|---|
| 主 mod + 内置适配模块 | `mod_version` 统一 + channel version `registrar("2")` | 客户端/服务端必须同版本（NeoForge 强制）；适配代码随主 mod 同步升级，**无版本错配** |
| 第三方模组（未来独立化） | 独立 mod，版本独立 | **不绑定协议切换**——未适配 SPI 的第三方存储走 slot 降级路径（见 22.2 防御性列） |

**内置模块的优势**：
- 适配实现与协议同版本演进（`registrar("2")` 时 BD/AE2/RS 适配必然就绪）
- 无需维护"addon 版本矩阵"
- 注册表/接口结构不变——未来如需独立化，addon 模块代码平移即可（`compileOnly project(':rtsbuilding-api')` 依赖关系已就绪）

**结论**：当前阶段无"addon 未升级"兼容负担；22.2 的降级路径仅作为对第三方模组（未实现 SPI 的键值存储）的防御性设计保留。

### 22.5 addon 适配的破坏性风险清单

| 风险 | 评估 | 缓解 |
|---|---|---|
| 新接口编译期依赖 | addon 需重新编译（compileOnly api 版本更新） | 接口纯新增，旧 addon 二进制可运行（类加载不触达新接口） |
| `RtsCompatRegistry` 新增重载 | 旧 addon 调用 `register(provider)` 重载解析 | 重载按参数类型区分，无歧义（`StorageCacheProvider` 与既有接口类型不同） |
| 键值 provider 未注册时 handler 走 slot | BD 大网络性能回退 | 可接受（功能正确）；addon 升级即恢复 |
| api 模块新增类型（StableStackKey 等） | 仅新接口引用，旧代码不触达 | 无影响 |

### 22.6 第三方模组的接入成本（重申）

- 普通 IItemHandler 存储：**零代码**（内置 SlotStorageProvider 接管）
- 键值存储：1 个 `StorageCacheProvider` + 1 个 `StorageCache` 实现 + 注册 key codec + 2 行注册（见第三章）
- 新增 addon 的接口/类型全部在 api 模块，第三方只需 `compileOnly` 依赖 api

---

## 二十三、实施顺序

### 23.0 实施策略（后端优先，前端保持正常）

**约束**：实施主体为**后端代码**（服务端 + 协议 + SPI + 客户端数据层），前端（UI 渲染/交互）不在本次实施范围，且**现有前端功能必须保持正常工作**。

**核心原则：纯新增优先，不动现有代码**。

| 原则 | 说明 |
|---|---|
| **纯新增文件** | 新协议类型 / SPI / SyncPayload / Collector 全部为新增文件，不修改现有类 |
| **前端路径保留** | `S2CRtsStoragePagePayload` / `RtsPageCore` / `RtsPageCache` / `RtsStoragePageBuilder` 等旧链路**原样不动**——前端继续工作，新旧并存 |
| **适配改造延后** | `RtsHandlerCache.update()` 返回类型等现有类改造（步骤 2）**延后**到协议切换阶段统一处理（避免破坏现有调用方） |
| **开发期版本不变** | 新 payload 先以 `registrar("1")` 注册（channel version 不变，不破坏连接）；前后端就绪后统一切 `"2"` 并删除旧机制（见第十四章） |

**后端可独立完成的范围**（前端零依赖）：

| 类别 | 内容 | 前端影响 |
|---|---|---|
| 协议类型 | StableStackKey / SlotChange / EntryChange / ContainerKey / ContainerUpdate | 无 |
| SPI | StorageCache / StorageCacheProvider（rtsbuilding-api） | 无 |
| 收集与推送 | RtsStorageDeltaCollector + S2CRtsStorageSyncPayload + 分包 + 进度 | 无（客户端收包逻辑属数据层，非 UI） |
| 全量 sync | 构建流程 + 快照复用 | 无 |
| 键值存储 | BdHandlerCache / addon 接入 | 无 |
| 流体 | RtsFluidHandlerCache / RtsFluidAggregate / 内部缓冲虚拟容器 | 无 |
| 数值超限 | safeAdd / 操作 long 化 | 无 |
| soft stop | RtsStorageTickService 三态 | 无 |
| 客户端数据层 | ClientStorageRepository / 查询引擎（**数据逻辑，非 UI 渲染**） | 无（UI 渲染由前端后续接驳） |

**客户端数据层与 UI 的边界**：`ClientStorageRepository` / 查询引擎 / 事件 dispatch 属**数据层**（后端可实现）；`BuilderScreen` 面板渲染 / 网格显示 / 合成页签 UI 属**前端**（不在范围）。数据层通过 `StateEvent` 事件与 UI 解耦，前端后续按事件接驳即可。

**协议类型与 SPI 的放置决策**（避免依赖环）：

```
rtsbuilding-api/src/main/java/com/rtsbuilding/rtsbuilding/api/storage/
├── StableStackKey.java        // typeId + byte[]（不透明句柄）
├── SlotChange.java            // 普通容器变更
├── EntryChange.java           // 键值容器变更（含容量）
├── ContainerKey.java          // sourceType/dimension/pos/backpackUuid
├── ContainerUpdate.java       // sealed: SlotUpdate | EntryUpdate
├── StorageCache.java          // 缓存接口（引用上述类型）
└── StorageCacheProvider.java  // 接入 SPI

neoforge/.../network/sync/
└── S2CRtsStorageSyncPayload.java   // 引用 api 类型 + 分片/区段/进度
```

- api 模块已依赖 MC 类（`BlockPos`/`ResourceLocation`/`IItemHandler`），协议类型无额外依赖
- addon 的 cache 实现直接实现 `StorageCache`（引用协议类型），无需依赖 neoforge 模块
- 客户端/服务端共用同一套类型；序列化 codec 集中放 payload（与现有 `S2CRtsStoragePagePayload` 风格一致）
- **注意**：`StableStackKey.serializedKey` 为 byte[]，record 自动生成的 equals/hashCode 对数组是引用比较——**必须自定义** `equals`/`hashCode`（`Arrays.equals`/`Arrays.hashCode`）

**实施顺序（后端优先）**：

1. 核心类型定义（SlotChange/EntryChange/StableStackKey/ContainerKey/ContainerUpdate）
2. RtsHandlerCache / RtsAggregateStorage / RtsStorageTickService 适配（返回值改造）
3. StorageCacheProvider SPI + 内置 SlotStorageProvider
4. RtsStorageDeltaCollector + S2CRtsStorageSyncPayload + 分包 + 进度
5. 客户端 ClientStorageRepository + 查询引擎（展开平铺）+ 版本/分片
6. BD 集成（BdHandlerCache + addon 模块）
7. 非容器数据同步（linkedInfo/settings/quickSlots/guiBindings/funnel）
8. 操作链路改造（StableStackKey + revision 权威校验 + 失败反馈包）
9. 全量 sync 构建（含跨维度范围 + 13.6 快照构建复用）
10. ContainerPlayerIndex + 共享变更日志多播（挂载点见 15.3，先索引后日志共享）
11. 协议升级 `registrar("2")` + 删除旧机制（PagePayload/RtsPageCore/RtsPageCache 等，见 14.3）
12. 配方计算客户端化（见第十六章：迁移纯逻辑 + 删除服务端扫描链）
13. 流体处理同步（见第十七章：RtsFluidHandlerCache + RtsFluidAggregate + 内部缓冲虚拟容器 + Entry 协议含容量）
14. 数值超限处理（见第十八章：safeAdd 溢出检测 + 键值存储 long 直通 + 适配层分批 + SI 显示）
15. 远程菜单 / GUI 绑定同步（见第十九章：GuiBindingsUpdate 区段 + handleRemoteMenuHint 补齐）
16. （后续独立主题）绑定持久化迁移 global_bindings.json
17. （后续独立主题）跨维度访问功能本体（设计已预留，见 13.4）

**步骤 2/5 的前端依赖说明**：
- 步骤 2（现有类适配）涉及修改现有服务端类——按"纯新增优先"原则**延后**，可在步骤 11（协议切换）时与其他破坏性改动一并执行
- 步骤 5 的"查询引擎（展开平铺）"数据逻辑可做；UI 渲染层由前端后续接驳（数据层以 `StateEvent` 事件输出）

---

## 二十四、遗留待办

| 项目 | 状态 |
|---|---|
| 全量 sync 构建流程细化 | ✅ 已定稿（见第十三章，含跨维度调整 + 13.6 快照构建复用） |
| 操作链路 C2S 具体格式 | ✅ 已定稿（见第十二章：keyType+keyData 内嵌、客户端先行校验 + 失败反馈包） |
| 失败反馈包 `S2CRtsOperationFeedbackPayload` | ✅ 已设计（见 12.3），待实施 |
| 协议版本与升级策略 | ✅ 已定稿（见第十四章：channel version 强制，`registrar("2")`，旧机制升级时直接删除） |
| 多播 + ContainerPlayerIndex | ✅ 已定稿（见第十五章：挂载点 = RtsLinkedStorageBindingService + 玩家上线/下线钩子；共享变更日志按玩家窗口多播） |
| 全量快照构建复用 | ✅ 已定稿（见 13.6：条目列表缓存 1s 有效窗，省构建 CPU 50~70%，带宽零节省） |
| 配方计算客户端化 | ✅ 已定稿（见第十六章：ClientCraftableComputer 纯逻辑迁移 + 16.5.1 后台线程化 + 删除清单） |
| RTS 界面架构（推送驱动源） | ✅ 已定稿（见 11.0：BuilderScreen 生命周期驱动推送起止，无独立"面板关闭"状态） |
| RTS 关闭后在线玩家的推送处理 | ✅ 已定稿（见 11.1.1：soft stop + 降频维护 + 5 分钟懒释放兜底；`onRtsDisabled` 改造点已列） |
| 缓存释放边界（容器 vs 配方） | ✅ 已定稿（见 11.1.2：懒释放仅针对服务端容器缓存；ParsedRecipe 与 repository 同生命周期，保留至离开服务器） |
| 流体处理同步 | ✅ 已定稿（见第十七章：Entry 协议含容量 + RtsFluidHandlerCache/RtsFluidAggregate + 内部缓冲虚拟容器 + 客户端 aggregatedFluids 变体行） |
| 数值超限处理 | ✅ 已定稿（见第十八章：safeAdd 溢出检测 + 键值存储 long 直通 + 适配层分批 + 协议全 long + SI 显示 ∞/K/M/G/T/P/E + 饱和→全量兜底 + revision 防御） |
| 远程菜单 / GUI 绑定同步 | ✅ 已定稿（见第十九章：GuiBindingsUpdate 区段 + handleRemoteMenuHint 补齐 + vanilla 菜单并行 + 删除清单） |
| 实施策略（后端优先） | ✅ 已定稿（见 23.0：纯新增优先 + 前端路径保留 + 协议类型/SPI 放置决策 + 开发期版本不变 + 客户端数据层/UI 边界） |
| 事件体系定义 | ✅ 已定稿（见第二十章：10 个新增事件完整定义 + 触发源/消费方映射 + 走现有 kernel().dispatch() 机制） |
| UI 事件接口 | ✅ 已定稿（见 20.5.1/20.5.2：StateEventBus/StateEventListener 订阅契约 + 实现计划方式与效果 + RtsClientKernel 实现方案；ContainerKey/StateEventListener 已创建为纯新增文件） |
| 配置项设计 | ✅ 已定稿（见第二十一章：SyncConfig 新类 6 项服务端 + 2 项客户端参数；内部调优参数保持 RtsServiceConstants；热重载；21.4.1 NeoForge 配置自动同步；21.4.2 SyncConfigBridge 配置访问接口——common 模块跨版本共享，新版本默认实现零开销，旧版本（无 ConfigSync）自行实现含手动同步，客户端读取点经 bridge） |
| addon 适配路径 | ✅ 已定稿（见第二十二章：**当前 addon 为内置适配模块**——随主 mod 同版本构建，无版本错配；新接口纯新增不破坏既有 addon；BD/AE2/RS 新增 StorageCacheProvider；背包/FTB 无需适配；slot 降级仅作第三方模组防御性设计；RtsCompatRegistry 重载注册；接口结构保持开放可未来独立化） |
| `FUNNEL_TARGET` handler 补齐 | 已列入实施（见 8.4） |
| 跨维度功能 | 已预留设计（见 13.4），实际功能开发为独立主题 |
| AE2/RS 的 EntryChange 协议适配 | 已确认方向（键值 provider），具体实现待实施阶段 |
| AE2 权限处理文档并入 | 待办——`docs/ae2_permission_analysis.md` / `docs/ae2_permission_handling.md` 为独立文档，与二态协议/键值 provider 的衔接未并入主文档 |
| 未讨论议题（Q6/Q7/Q9） | 待补充——测试策略（Q6）、性能基准（Q7）、合成 UI 挂载位置（Q9）尚未定稿 |
