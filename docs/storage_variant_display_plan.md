# 存储条目变体显示方案

## 概述

在存储系统改造为"容器级推送 + 客户端聚合仓库"后，客户端存储面板的条目显示粒度成为一个关键设计决策。核心问题是：**同一 `itemId`（注册名）下存在多个 NBT 变体（附魔等级、药水效果、耐久度等）时，如何展示与操作？**

本文档对比两种显示方案——**折叠聚合**与**展开平铺**——并详细说明各自的优劣、实现难度与代码改动范围。

> **✅ 决策（定稿）：采用方案 B（展开平铺）**——每个变体独立成行，聚合层仅作为索引服务（分类/统计），不做展示归并。详见第七章。

---

## 一、背景：数据模型与变体来源

### 1.1 二态容器协议

改造后的存储协议区分两类容器（详见 `storage_optimization_plan.md` 及汇总文档）：

| 容器类型 | 协议 | 身份模型 | 示例 |
|---|---|---|---|
| 普通存储 | Slot 协议 | `slotIndex → ItemStack` | 箱子、熔炉、精妙背包 |
| 键值存储 | Entry 协议 | `StableStackKey → long amount` | BD、AE2、RS 网络 |

### 1.2 StableStackKey 与变体

```java
record StableStackKey(
    ResourceLocation typeId,    // "bd:item" / "ae2:key" / "rts:vanilla" ...
    byte[] serializedKey        // item + DataComponentPatch 规范化序列化
) {}
```

`StableStackKey` 的相等性基于 **item + DataComponentPatch**。因此：

```
minecraft:diamond_sword + (无组件)        → StableStackKey₁
minecraft:diamond_sword + (附魔 锋利V)     → StableStackKey₂
minecraft:diamond_sword + (附魔 耐久III)   → StableStackKey₃
minecraft:potion + (效果 治疗II)           → StableStackKey₄
```

同一 `itemId`（`minecraft:diamond_sword`）可对应**多个变体**。

### 1.3 客户端数据层（两种方案共用的底层）

```
ClientStorageRepository
├── containers: Map<ContainerKey, ContainerData>
│     ├── SlotContainer: List<SlotData>
│     └── EntryContainer: Map<StableStackKey, EntryData>
├── aggregateAmounts: Map<String, Long>        // itemId → 总量（增量维护）
├── variantLocator: Map<StableStackKey, List<VariantRef>>  // 精确 key → 容器定位
├── categories: List<String>                    // 创造标签页分类
└── queryEngine: RtsClientStorageQueryEngine    // 本地查询
```

两个方案**共用同一份底层数据**，差异仅在"如何把这些数据渲染成面板条目"以及"点击后如何定位精确变体"。

---

## 二、方案 A：折叠聚合显示（默认折叠 + 变体下钻）

### 2.1 显示形态

```
存储面板（默认视图）:

  ⚔ 钻石剑                ×10   ▸     ← 聚合行（所有变体合计）
  ⚔ 铁剑                  ×2    ▸
  🧪 治疗药水              ×9    ▸
  ...

点击"钻石剑"行的展开箭头:

  ⚔ 钻石剑                ×10   ▾
    ├─ 附魔 锋利V          ×5         ← 变体子行
    ├─ 附魔 耐久III        ×3
    └─ 无附魔              ×2
```

### 2.2 显示条目结构

```java
// 聚合行（面板主列表条目）
class AggregatedDisplayEntry {
    final String itemId;              // 聚合身份
    final String namespace, path, label;
    final ItemStack prototype;        // 代表性渲染栈（数量最多的变体）
    long totalCount;                  // 所有变体 count 之和
    byte bestMode;                    // 最宽松权限
    int variantCount;                 // 变体数（>1 时显示展开箭头）
    boolean expanded;                 // UI 状态
}

// 变体子行（展开后显示）
class VariantRow {
    final StableStackKey key;         // 精确身份
    final ItemStack prototype;        // 变体渲染栈
    final long count;
    final byte mode;
}
```

### 2.3 数据流

```
containers (Entry|Slot)
  → rebuildAggregation() / 增量差值维护
    → aggregateAmounts (itemId → total)          ← 聚合行计数
    → aggregatedPrototypes (itemId → prototype)  ← 聚合行渲染
    → variantLocator (StableStackKey → VariantRef) ← 变体子行数据源

面板主列表   ← 查询 engine 作用于聚合条目
展开变体列表  ← 点击时从 variantLocator 按 itemId 过滤
```

### 2.4 操作流程

```
点击聚合行（variantCount == 1）:
  → 直接发送该唯一变体的 StableStackKey + count

点击聚合行（variantCount > 1）:
  → 展开子列表 → 用户选中某变体 → 发送该变体 key + count

聚合行上的"全部取出"（可选）:
  → 遍历该 itemId 下所有变体，逐个发送提取请求
```

### 2.5 搜索 / 排序 / 分类 / 分页

| 环节 | 行为 |
|---|---|
| 搜索 | 按 itemId/label 匹配，命中则显示**聚合行**（不展开） |
| 排序 | 数量按 totalCount；名称按 label；modid 按 namespace |
| 分类 | 聚合行按 itemId → 创造标签页映射过滤 |
| 分页 | **以聚合行为单位**分页（行数 = 唯一 itemId 数） |

---

## 三、方案 B：展开平铺显示（每个变体独立成行）

### 3.1 显示形态

```
存储面板（平铺视图）:

  ⚔ 钻石剑（附魔 锋利V）   ×5
  ⚔ 钻石剑（附魔 耐久III） ×3
  ⚔ 钻石剑                 ×2
  ⚔ 铁剑                   ×2
  🧪 治疗药水II             ×7
  🧪 治疗药水               ×2
  ...
```

### 3.2 显示条目结构

```java
// 每个变体一行（无聚合行概念）
class FlatDisplayEntry {
    final StableStackKey key;     // 精确身份（操作直接使用）
    final String itemId;          // 注册名（搜索/分类用）
    final String label;           // 显示名（可含变体描述）
    final ItemStack prototype;    // 渲染栈（count=1）
    long count;
    byte mode;
}
```

### 3.3 数据流

```
containers (Entry|Slot)
  → 展开为变体列表（不归并！）
    → flatEntries: List<FlatDisplayEntry>      ← 展示直接数据源
    → aggregateAmounts 仍维护（辅助索引服务）:
         namespace totals / 创造标签页分类 / "全部同类"操作

面板列表 ← 查询 engine 直接作用于变体行
```

### 3.4 操作流程

```
点击任意变体行:
  → 直接发送该行 StableStackKey + count
  → 无展开/选择步骤，一步完成
```

### 3.5 搜索 / 排序 / 分类 / 分页

| 环节 | 行为 |
|---|---|
| 搜索 | 按 itemId/label 匹配 → 命中则该 itemId 的**所有变体行**全部显示 |
| 排序 | 数量按各行 count；名称按 label；modid 按 namespace；**同 itemId 变体相邻排列** |
| 分类 | itemId → 创造标签页映射命中 → 显示该 itemId 全部变体 |
| 分页 | **以变体行为单位**分页（行数 = 变体总数） |

---

## 四、方案对比

### 4.1 优劣对比表

| 维度 | A：折叠聚合 | B：展开平铺 |
|---|---|---|
| **列表紧凑度** | ⭐⭐⭐⭐⭐ 行数 = 唯一 itemId 数 | ⭐⭐ 行数 = 变体数（可爆炸） |
| **信息直观性** | 只看到总量，变体需下钻 | ⭐⭐⭐⭐⭐ 每个变体独立可见 |
| **操作便捷** | 单变体一步；多变体需两步 | ⭐⭐⭐⭐⭐ 一律一步 |
| **搜索命中体验** | 命中显示聚合总量，信息不足 | 命中显示全部变体明细 |
| **大量变体场景** | ⭐⭐⭐⭐⭐ 分页稳定 | ⭐ 行数爆炸，分页需兜底 |
| **客户端索引复杂度** | 高（聚合层 + 变体层双层维护） | 低（变体行直接展示） |
| **聚合层角色** | 展示主源 | 仅索引服务（分类/统计） |
| **UI 交互复杂度** | 高（展开箭头、子列表状态管理） | 低（纯列表） |
| **与旧 UI 兼容** | 高（近似现有按 itemId 聚合展示） | 中（行形态变化） |

### 4.2 实现难度对比

| 工作项 | A：折叠聚合 | B：展开平铺 |
|---|---|---|
| 客户端查询引擎 | 中——聚合 + 展开两层查询 | 低——单层变体查询 |
| 聚合索引维护 | 高——增量差值 + 变体归并 + prototype 选择 | 低——增量差值即可 |
| 变体定位 | 高——variantLocator 反向索引 | 低——变体行自带 key |
| UI 渲染 | 高——聚合行 + 展开子列表 + 状态管理 | 低——纯列表渲染 |
| 操作发送 | 中——变体选择步骤 | 低——直接发送 |
| 分页逻辑 | 低——聚合行分页 | 中——变体行分页 + 行数爆炸兜底 |
| 排序逻辑 | 低——聚合条目排序 | 中——变体排序 + itemId 相邻分组 |
| 未来扩展（流体/能量） | 中——需为每类定义聚合规则 | 低——变体行天然支持 |

### 4.3 代码改动范围对比

**方案 A 改动清单：**

| 文件/组件 | 改动 |
|---|---|
| `RtsClientStorageQueryEngine` | 查询返回聚合条目；新增 `queryVariants(itemId)` |
| `ClientStorageRepository` | 聚合索引完整实现（总量/原型/变体计数/归并规则） |
| `variantLocator` | 必须实现（聚合 → 精确变体的定位链） |
| 存储面板 UI | 聚合行 + 展开箭头 + 子列表 + 展开状态管理 |
| 操作 gateway | 发送前解析变体选择结果 |

**方案 B 改动清单：**

| 文件/组件 | 改动 |
|---|---|
| `RtsClientStorageQueryEngine` | 查询直接作用于变体行；新增 itemId 相邻排序规则 |
| `ClientStorageRepository` | 聚合层降级为索引服务（分类/统计），不做展示归并 |
| `variantLocator` | 无需单独实现（变体行自带 key） |
| 存储面板 UI | 纯列表渲染，无展开交互 |
| 操作 gateway | 直接发送行内 key |

**方案 A 预估工作量约为方案 B 的 1.5~2 倍**，主要集中在聚合归并逻辑与展开 UI。

---

## 五、推荐方案：混合模式（A+B 可配置）

### 5.1 设计

两种方案共用同一底层数据，仅在渲染层切换：

```
默认视图（方案 A）:
  聚合行（itemId 粒度） + 展开箭头
  → 满足绝大多数浏览场景（列表紧凑、一眼看到所有物品类型）

用户偏好"始终展开"（方案 B）:
  所有变体平铺
  → 满足需要精确变体管理的场景（附魔书交易、药水调配）
```

### 5.2 自动阈值策略（进阶）

```
variantCount <= 3:  默认展开平铺（变体少，平铺直观）
variantCount > 3:   默认折叠（变体多，平铺爆炸）
用户可手动覆盖单行展开状态
```

### 5.3 实现路径

```
阶段 1: 实现方案 A（聚合行 + 展开子列表）       ← 兼容现有 UI 习惯
阶段 2: 实现方案 B 渲染层（变体平铺视图）       ← 复用同一底层数据
阶段 3: 增加用户偏好开关 + 阈值策略
```

---

## 六、两种方案共用的底层基础设施

无论选择哪种方案，以下部分**必须实现且共用**：

### 6.1 增量差值维护

```java
void applyEntryChange(StableStackKey key, long newAmount, ItemStack prototype) {
    long oldAmount = variantLocator.getAmount(key);   // 无则 0
    long diff = newAmount - oldAmount;
    String itemId = extractItemId(key);
    aggregateAmounts.merge(itemId, diff, Long::sum);  // 差值增量维护
    // ...
}
```

### 6.2 变体数据源

```java
// 从容器层提取某 itemId 的全部变体（两种方案都要）
List<VariantRow> variantsOf(String itemId) {
    // Slot 容器: 遍历 slots 按 itemId 过滤
    // Entry 容器: 按 itemId 前缀过滤 keys
}
```

### 6.3 搜索/分类映射

- 搜索匹配：`RtsPinyinSearch` + label 匹配（现有逻辑迁移）
- 分类映射：`RtsPageCreativeTabIndexer` 客户端版本（itemId → tab）

### 6.4 权威操作链路

```java
// 两种方案的操作最终都收敛为:
C2SAction(LINKED_PICKUP, {
    containerKey,           // 容器定位（可选，服务端也可自行路由）
    stableStackKey,         // 精确变体（byte[] 原样回传）
    amount,
    clientRevision          // 客户端版本号，服务端校验
})
```

---

## 七、结论

| 决策 | 建议 |
|---|---|
| 快速落地 | 方案 A（折叠聚合）——工作量可控，兼容现有 UI 习惯 |
| 长期目标 | 混合模式（默认 A + 可切 B + 阈值策略） |
| 不应做的事 | 只做 B 不做 A（大量变体场景行数爆炸无法兜底）；或两套数据层并行维护（应共用底层） |

底层 `ClientStorageRepository` 与增量协议**与显示方案解耦**——显示方案的选择不影响存储同步架构，只影响查询引擎与 UI 渲染层。

---

## 八、相关文档

- `docs/storage_optimization_plan.md` — 存储系统整体改造方案（容器级推送 + 客户端聚合）
- 本方案为上述文档在"条目显示粒度"上的细化决策

---

## 九、最终决策（定稿）

**采用方案 B（展开平铺）作为唯一显示模式。**

### 决策内容

- 存储面板**不提供折叠聚合视图**，所有条目按变体（StableStackKey）粒度平铺显示
- 聚合层（`aggregateAmounts` / `aggregatedItems`）保留，但仅作为**索引服务**：
  - namespace totals（mod 分类统计）
  - 创造标签页分类映射（itemId → tab）
  - "全部同类"批量操作定位
- 搜索：按 itemId/label 匹配，命中则该 itemId 的**所有变体行**全部显示
- 排序：数量按各行 count；名称按 label；modid 按 namespace；同 itemId 变体相邻排列
- 分页：以变体行为单位（行数 = 变体总数）
- 操作：点击任意变体行 → 直接发送该行 `StableStackKey + count`，无变体选择步骤

### 采用原因

1. **操作链路最简**——点击即发送精确 key，无展开/选择中间态，杜绝"取错变体"风险
2. **实现成本最低**——展示层单层变体列表，无需聚合行 + 子列表 + 展开状态管理（约为方案 A 的 50~66% 工作量）
3. **信息完整**——每个变体的精确数量与渲染栈直接可见，附魔书/药水等场景无需下钻
4. **与 Entry 协议天然契合**——变体行直接映射 `StableStackKey`，无身份转换损耗
5. **未来扩展**——流体/能量/Mana 等非物品资源同样以"行"呈现，无需定义聚合规则

### 行数爆炸的应对（既定策略）

| 策略 | 说明 |
|---|---|
| 分页兜底 | 变体行参与分页，单页最多 N 行（现有 pageSize 机制） |
| 搜索过滤 | 搜索按 itemId/label 过滤，未搜索时变体多也不影响操作 |
| 相邻排列 | 排序规则：先 itemId 后数量，同 itemId 变体聚簇显示 |

### 变更后的代码改动清单（方案 B 定稿）

| 文件/组件 | 改动 |
|---|---|
| `RtsClientStorageQueryEngine` | 查询直接作用于变体行；新增 itemId 相邻排序规则 |
| `ClientStorageRepository` | 聚合层降级为索引服务（分类/统计），不做展示归并 |
| `variantLocator` | 无需单独实现（变体行自带 key） |
| 存储面板 UI | 纯列表渲染，无展开交互 |
| 操作 gateway | 直接发送行内 key |

### 与折叠方案（方案 A）的关系

- 方案 A 的详细设计保留在本文档第二、四章，作为**未来可选增强**（如需紧凑视图可在此基础上加回折叠模式）
- 方案 A 与方案 B 共用同一底层数据（`ClientStorageRepository`），未来切换只影响查询引擎与渲染层
