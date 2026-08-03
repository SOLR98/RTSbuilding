package com.rtsbuilding.rtsbuilding.client.storage;

import com.rtsbuilding.rtsbuilding.api.storage.*;
import com.rtsbuilding.rtsbuilding.client.kernel.RtsClientKernel;
import com.rtsbuilding.rtsbuilding.client.kernel.StateEvent;
import com.rtsbuilding.rtsbuilding.network.sync.S2CRtsStorageSyncPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

import java.util.*;

/**
 * 客户端存储仓库（数据层核心，容器级推送架构的客户端聚合端）。
 *
 * <p>整个游戏会话存活：开关 RTS 仅隐藏 UI，仓库保留；离开服务器时
 * {@link #clearAll()} 释放。持有：
 * <ul>
 *   <li>容器级数据（二态：槽位/条目）</li>
 *   <li>变体条目聚合索引（绝对值覆盖 + 差值维护，饱和值兜底全量重算）</li>
 *   <li>各容器消费指针（revision 校验）</li>
 *   <li>非容器区段状态（linkedInfo / settings / quickSlots / guiBindings / funnel）</li>
 * </ul>
 *
 * <p>数据变更后通过 {@link StateEvent} 通知 UI 层（前端自行决定刷新时机）。
 * 本类不包含任何渲染/交互逻辑。
 */
public final class ClientStorageRepository {

    public static final ClientStorageRepository INSTANCE = new ClientStorageRepository();

    /** 容器数据：key → 二态容器数据。 */
    private final Map<ContainerKey, ContainerData> containers = new HashMap<>();

    /** 基于容器的聚合贡献：key → 该容器对全局索引的贡献（key 级绝对值）。 */
    private final Map<ContainerKey, ContainerContrib> containerContribs = new HashMap<>();

    /** 变体条目聚合（绝对值，跨容器合并）：key → 总量。 */
    private final Map<StableStackKey, Long> entryAmounts = new HashMap<>();

    /** 变体条目容量（流体）：key → 总容量。 */
    private final Map<StableStackKey, Long> entryCapacities = new HashMap<>();

    /** 变体条目原型栈：key → count=1 原型。 */
    private final Map<StableStackKey, ItemStack> entryPrototypes = new HashMap<>();

    /** itemId 聚合索引（差值维护，索引服务）：itemId → 总量。 */
    private final Map<String, Long> aggregatedItems = new HashMap<>();

    /** 玩家消费指针：key → 已应用 revision。 */
    private final Map<ContainerKey, Integer> appliedRevision = new HashMap<>();

    /** 最近条目（客户端由容器 delta 的 changedItemIds 推导，队首去重，上限 16）。 */
    private final List<RecentEntryData> recentEntries = new ArrayList<>();

    /** 失效容器位置（区块加载但能力暂时失败）。 */
    private final Set<BlockPos> invalidLinkedPositions = new HashSet<>();

    // ── 非容器区段 ──
    private List<S2CRtsStorageSyncPayload.LinkedEntry> linkedInfo = List.of();
    private Boolean autoStoreMinedDrops;
    private Boolean useBdNetwork;
    private Boolean funnelEnabled;
    private final ContainerData.QuickSlotData[] quickSlots = new ContainerData.QuickSlotData[27];
    private final ContainerData.GuiBindingData[] guiBindings = new ContainerData.GuiBindingData[8];
    private boolean funnelTargetPresent;
    private long funnelTargetPacked;

    /** 数据版本（每次应用变更 +1，UI 层据此刷新）。 */
    private int dataVersion;

    private final SyncFragmentCollector fragmentCollector = new SyncFragmentCollector(this);
    private final RtsClientStorageQueryEngine queryEngine = new RtsClientStorageQueryEngine(this);

    private ClientStorageRepository() {
        Arrays.fill(quickSlots, ContainerData.QuickSlotData.EMPTY);
        Arrays.fill(guiBindings, ContainerData.GuiBindingData.NONE);
    }

    // ======================================================================
    //  同步包入口
    // ======================================================================

    /** 网络层入口：先过线程检查，再交给分片收集器。 */
    public void onSyncPayload(S2CRtsStorageSyncPayload payload) {
        if (payload == null) return;
        this.fragmentCollector.onPayload(payload);
    }

    /**
     * 应用一个同步包（单分片或已合并）。
     */
    public void applySyncPayload(S2CRtsStorageSyncPayload payload) {
        // 1. 进度事件（全量 sync 时驱动"正在同步"指示器）
        dispatch(new StateEvent.SyncProgress(
                payload.progressKind(), payload.progressCurrent(), payload.progressTotal(), payload.progressName()));

        // 2. 容器区段
        Set<String> changedItemIds = new HashSet<>();
        if (payload.containers() != null) {
            for (ContainerUpdate update : payload.containers()) {
                applyContainerUpdate(update, changedItemIds);
            }
        }

        // 3. 非容器区段
        applyNonContainerSections(payload);

        // 4. 最近条目推导（操作/变更回流 → 队首去重，上限 16）
        updateRecentEntries(changedItemIds);

        // 5. 版本推进 + 事件
        this.dataVersion++;
        dispatch(new StateEvent.StorageDataRefreshed(this.dataVersion));
        if (!changedItemIds.isEmpty()) {
            // 事件仅携带汇总集合（快照拷贝，避免并发修改）
            dispatch(new StateEvent.ContainerItemsChanged(null, Set.copyOf(changedItemIds)));
        }
    }

    // ======================================================================
    //  容器区段应用
    // ======================================================================

    private void applyContainerUpdate(ContainerUpdate update, Set<String> changedItemIds) {
        ContainerKey key = update.key();
        boolean full = update.baseRevision() == S2CRtsStorageSyncPayload.FULL_SYNC_BASE;

        if (update instanceof ContainerUpdate.SlotUpdate su) {
            if (full) {
                // 全量：整体替换该容器
                SlotContainerData data = new SlotContainerData(key);
                for (SlotChange c : su.changes()) {
                    if (!c.isRemoval()) {
                        data.slots.put(c.slotIndex(), new ContainerData.SlotData(
                                c.newItemId(), c.newCount(), c.newPrototype() == null ? ItemStack.EMPTY : c.newPrototype()));
                    }
                }
                replaceContainer(key, data);
                rebuildAggregation(key);
                changedItemIds.addAll(collectItemIds(data));
            } else {
                if (!checkBaseline(key, su.baseRevision())) return;
                SlotContainerData data = getOrCreateSlotContainer(key);
                for (SlotChange c : su.changes()) {
                    applySlotChange(data, c, changedItemIds);
                }
                this.appliedRevision.put(key, su.newRevision());
            }
        } else if (update instanceof ContainerUpdate.EntryUpdate eu) {
            if (full) {
                EntryContainerData data = new EntryContainerData(key);
                for (EntryChange c : eu.changes()) {
                    if (!c.isRemoval()) {
                        data.entries.put(c.key(), new ContainerData.EntryData(
                                c.newAmount(), c.newCapacity(),
                                c.prototype() == null ? ItemStack.EMPTY : c.prototype()));
                    }
                }
                replaceContainer(key, data);
                rebuildAggregation(key);
                changedItemIds.addAll(collectItemIds(data));
            } else {
                if (!checkBaseline(key, eu.baseRevision())) return;
                EntryContainerData data = getOrCreateEntryContainer(key);
                for (EntryChange c : eu.changes()) {
                    applyEntryChange(data, c, changedItemIds);
                }
                this.appliedRevision.put(key, eu.newRevision());
            }
        }
    }

    private boolean checkBaseline(ContainerKey key, int baseRevision) {
        int applied = this.appliedRevision.getOrDefault(key, 0);
        if (applied != baseRevision) {
            // 基线断裂：丢弃该增量，请求该容器局部全量
            dispatch(new StateEvent.FullSyncRequired(key));
            return false;
        }
        return true;
    }

    private void applySlotChange(SlotContainerData data, SlotChange c, Set<String> changedItemIds) {
        ContainerData.SlotData old = data.slots.get(c.slotIndex());
        StableStackKey oldKey = old == null || old.isEmpty() ? null : StackKeyCodec.keyOf(old.prototype(), registryAccess());

        if (c.isRemoval()) {
            data.slots.remove(c.slotIndex());
            if (oldKey != null) adjustAggregation(data.key(), oldKey, old.count(), 0L, null, 0L, 0L);
            if (old != null && !old.isEmpty()) changedItemIds.add(old.itemId());
            return;
        }
        ItemStack prototype = c.newPrototype() == null ? ItemStack.EMPTY : c.newPrototype();
        ContainerData.SlotData next = new ContainerData.SlotData(c.newItemId(), c.newCount(), prototype);
        data.slots.put(c.slotIndex(), next);

        StableStackKey newKey = StackKeyCodec.keyOf(prototype, registryAccess());
        adjustAggregation(data.key(), newKey, old == null || old.isEmpty() ? 0L : old.count(),
                c.newCount(), prototype, 0L, 0L);
        if (old != null && !old.isEmpty()) changedItemIds.add(old.itemId());
        if (c.newItemId() != null) changedItemIds.add(c.newItemId());
    }

    private void applyEntryChange(EntryContainerData data, EntryChange c, Set<String> changedItemIds) {
        ContainerData.EntryData old = data.entries.get(c.key());
        long oldAmount = old == null ? 0L : old.amount();
        long oldCapacity = old == null ? 0L : old.capacity();

        if (c.isRemoval()) {
            data.entries.remove(c.key());
            adjustAggregation(data.key(), c.key(), oldAmount, 0L, null, oldCapacity, 0L);
            if (c.prototype() != null && !c.prototype().isEmpty()) {
                changedItemIds.add(StackKeyCodec.isFluidKey(c.key())
                        ? StackKeyCodec.fluidIdOf(c.key())
                        : StackKeyCodec.itemIdOf(c.prototype()));
            }
            return;
        }
        ItemStack prototype = c.prototype() == null ? ItemStack.EMPTY : c.prototype();
        data.entries.put(c.key(), new ContainerData.EntryData(c.newAmount(), c.newCapacity(), prototype));
        adjustAggregation(data.key(), c.key(), oldAmount, c.newAmount(), prototype, oldCapacity, c.newCapacity());
        if (!prototype.isEmpty()) {
            changedItemIds.add(StackKeyCodec.isFluidKey(c.key())
                    ? StackKeyCodec.fluidIdOf(c.key())
                    : StackKeyCodec.itemIdOf(c.prototype()));
        }
    }

    // ======================================================================
    //  聚合索引维护（基于容器的聚合：容器侧绝对值 + 全局差值合并）
    // ======================================================================

    /**
     * 调整某容器条目的聚合贡献与全局索引。
     * <p>容器贡献按绝对值维护（该容器当前值）；全局索引（entryAmounts /
     * entryCapacities / aggregatedItems）按差值合并 —— 全局恒等于各容器
     * 贡献之和，移除容器/全量重建时按贡献精确扣减，无 double count。
     * <p>流体条目（typeId 含 "fluid"）不写入 itemId 聚合（aggregatedItems），
     * 由流体查询路径单独聚合。
     */
    private void adjustAggregation(ContainerKey containerKey, StableStackKey key,
                                   long oldAmount, long newAmount, ItemStack prototype,
                                   long oldCapacity, long newCapacity) {
        boolean fluid = StackKeyCodec.isFluidKey(key);
        if (oldAmount == Long.MAX_VALUE || newAmount == Long.MAX_VALUE) {
            // 饱和兜底：直接覆盖 + 该 itemId 全量重算
            if (newAmount == Long.MAX_VALUE) {
                this.entryAmounts.put(key, newAmount);
            } else {
                this.entryAmounts.remove(key);
            }
            if (prototype != null && !prototype.isEmpty() && !fluid) {
                this.aggregatedItems.remove(StackKeyCodec.itemIdOf(prototype));
            }
            return;
        }

        ContainerContrib contrib = this.containerContribs.computeIfAbsent(containerKey, k -> new ContainerContrib());
        long amountDiff = newAmount - oldAmount;
        long capacityDiff = newCapacity - oldCapacity;

        if (newAmount <= 0L) {
            contrib.entryAmounts.remove(key);
            contrib.entryPrototypes.remove(key);
        } else {
            contrib.entryAmounts.put(key, newAmount);
            if (!fluid && prototype != null && !prototype.isEmpty()) {
                contrib.entryPrototypes.put(key, prototype.copy());
            }
        }
        if (newCapacity > 0L) {
            contrib.entryCapacities.put(key, newCapacity);
        } else if (newAmount <= 0L) {
            contrib.entryCapacities.remove(key);
        }

        mergeDelta(this.entryAmounts, key, amountDiff);
        if (capacityDiff != 0L) mergeDelta(this.entryCapacities, key, capacityDiff);

        if (prototype != null && !prototype.isEmpty()) {
            if (newAmount > 0L) this.entryPrototypes.putIfAbsent(key, prototype.copy());
            else this.entryPrototypes.remove(key);
            if (!fluid) {
                mergeDelta(this.aggregatedItems, StackKeyCodec.itemIdOf(prototype), amountDiff);
            }
        }
    }

    /** 全量替换容器数据。 */
    private void replaceContainer(ContainerKey key, ContainerData data) {
        this.containers.put(key, data);
    }

    /**
     * 重建某容器的聚合贡献与全局索引（全量 sync / 饱和兜底时使用）。
     * 先按容器贡献扣减全局（修复历史 merge 累加 double count），再重放容器数据。
     */
    private void rebuildAggregation(ContainerKey containerKey) {
        ContainerContrib old = this.containerContribs.remove(containerKey);
        if (old != null) {
            for (var e : old.entryAmounts.entrySet()) {
                mergeDelta(this.entryAmounts, e.getKey(), -e.getValue());
                ItemStack proto = old.entryPrototypes.get(e.getKey());
                if (proto != null && !proto.isEmpty() && !StackKeyCodec.isFluidKey(e.getKey())) {
                    mergeDelta(this.aggregatedItems, StackKeyCodec.itemIdOf(proto), -e.getValue());
                }
            }
            for (var e : old.entryCapacities.entrySet()) {
                mergeDelta(this.entryCapacities, e.getKey(), -e.getValue());
            }
        }

        ContainerData data = this.containers.get(containerKey);
        if (data instanceof SlotContainerData slotData) {
            for (var e : slotData.slots.entrySet()) {
                ContainerData.SlotData sd = e.getValue();
                if (sd.isEmpty()) continue;
                adjustAggregation(containerKey, StackKeyCodec.keyOf(sd.prototype(), registryAccess()),
                        0L, sd.count(), sd.prototype(), 0L, 0L);
            }
        } else if (data instanceof EntryContainerData entryData) {
            for (var e : entryData.entries.entrySet()) {
                ContainerData.EntryData ed = e.getValue();
                adjustAggregation(containerKey, e.getKey(), 0L, ed.amount(), ed.prototype(),
                        ed.capacity(), ed.capacity());
            }
        }
    }

    /** 移除一个容器（解绑/失效清理）：按容器贡献精确扣减全局索引。 */
    public void removeContainer(ContainerKey containerKey) {
        this.containers.remove(containerKey);
        rebuildAggregation(containerKey);
        this.appliedRevision.remove(containerKey);
    }

    private Set<String> collectItemIds(ContainerData data) {
        Set<String> ids = new HashSet<>();
        if (data instanceof SlotContainerData slotData) {
            for (ContainerData.SlotData sd : slotData.slots.values()) {
                if (!sd.isEmpty()) ids.add(sd.itemId());
            }
        } else if (data instanceof EntryContainerData entryData) {
            for (ContainerData.EntryData ed : entryData.entries.values()) {
                if (!ed.prototype().isEmpty()) ids.add(StackKeyCodec.itemIdOf(ed.prototype()));
            }
        }
        return ids;
    }

    // ======================================================================
    //  非容器区段应用
    // ======================================================================

    private void applyNonContainerSections(S2CRtsStorageSyncPayload payload) {
        if (payload.linkedInfo() != null) {
            this.linkedInfo = List.copyOf(payload.linkedInfo().entries());
            // 失效标记集合（区块加载但能力暂时失败）
            this.invalidLinkedPositions.clear();
            for (var e : this.linkedInfo) {
                if (e.invalid()) this.invalidLinkedPositions.add(BlockPos.of(e.posPacked()));
            }
            // 解绑清理：不在新链接集合的方块容器（物品/流体 kind）移除数据
            pruneContainersByLinkedInfo();
        }
        if (payload.settings() != null) {
            var s = payload.settings();
            if (s.autoStoreMinedDrops() != null) this.autoStoreMinedDrops = s.autoStoreMinedDrops();
            if (s.useBdNetwork() != null) this.useBdNetwork = s.useBdNetwork();
            if (s.funnelEnabled() != null) this.funnelEnabled = s.funnelEnabled();
        }
        if (payload.quickSlots() != null) {
            for (var entry : payload.quickSlots().entries()) {
                int slot = entry.slotIndex() & 0xFF;
                if (slot < 0 || slot >= this.quickSlots.length) continue;
                if (entry.itemId() == null) {
                    this.quickSlots[slot] = ContainerData.QuickSlotData.EMPTY;
                } else {
                    this.quickSlots[slot] = new ContainerData.QuickSlotData(
                            entry.itemId(), entry.preview() == null ? ItemStack.EMPTY : entry.preview());
                }
            }
        }
        if (payload.guiBindings() != null) {
            for (var entry : payload.guiBindings().entries()) {
                int slot = entry.slotIndex() & 0xFF;
                if (slot < 0 || slot >= this.guiBindings.length) continue;
                var data = entry.data();
                if (data == null) {
                    this.guiBindings[slot] = ContainerData.GuiBindingData.NONE;
                } else {
                    this.guiBindings[slot] = new ContainerData.GuiBindingData(
                            net.minecraft.core.BlockPos.of(data.posPacked()),
                            data.dimension(), data.label(), data.itemId(), data.face());
                }
            }
        }
        if (payload.funnel() != null) {
            this.funnelTargetPresent = payload.funnel().present();
            this.funnelTargetPacked = payload.funnel().targetPosPacked();
        }
    }

    // ======================================================================
    //  事件与生命周期
    // ======================================================================

    /** 数据层事件出口：统一走 kernel().dispatch()。 */
    public void dispatch(StateEvent event) {
        RtsClientKernel.get().dispatch(event);
    }

    /** 分片超时回调。 */
    void dispatchSyncFailed(String reason) {
        dispatch(new StateEvent.SyncFailed(reason));
        // 超时 → 自动请求全量重同步
        com.rtsbuilding.rtsbuilding.client.network.RtsClientPacketGateway.sendRequestFullSync();
    }

    /** 离开服务器 / 会话结束：整体释放。 */
    public void clearAll() {
        this.containers.clear();
        this.containerContribs.clear();
        this.entryAmounts.clear();
        this.entryCapacities.clear();
        this.entryPrototypes.clear();
        this.aggregatedItems.clear();
        this.appliedRevision.clear();
        this.recentEntries.clear();
        this.invalidLinkedPositions.clear();
        this.linkedInfo = List.of();
        this.autoStoreMinedDrops = null;
        this.useBdNetwork = null;
        this.funnelEnabled = null;
        Arrays.fill(this.quickSlots, ContainerData.QuickSlotData.EMPTY);
        Arrays.fill(this.guiBindings, ContainerData.GuiBindingData.NONE);
        this.funnelTargetPresent = false;
        this.funnelTargetPacked = 0L;
        // 数据版本归零：新会话 repository 为空，先走旧页面路径，
        // 待新协议全量到达后再切换 repository 模式
        this.dataVersion = 0;
        dispatch(new StateEvent.StorageDataCleared());
    }

    // ======================================================================
    //  数据层查询接口
    // ======================================================================

    public int dataVersion() {
        return this.dataVersion;
    }

    public Map<ContainerKey, ContainerData> containers() {
        return Collections.unmodifiableMap(this.containers);
    }

    public Map<StableStackKey, Long> entryAmounts() {
        return Collections.unmodifiableMap(this.entryAmounts);
    }

    public Map<StableStackKey, ItemStack> entryPrototypes() {
        return Collections.unmodifiableMap(this.entryPrototypes);
    }

    public Map<StableStackKey, Long> entryCapacities() {
        return Collections.unmodifiableMap(this.entryCapacities);
    }

    public Map<String, Long> aggregatedItems() {
        return Collections.unmodifiableMap(this.aggregatedItems);
    }

    public List<S2CRtsStorageSyncPayload.LinkedEntry> linkedInfo() {
        return this.linkedInfo;
    }

    /** 失效容器位置集合（区块加载但能力暂时失败，UI 警示用）。 */
    public Set<BlockPos> invalidLinkedPositions() {
        return Collections.unmodifiableSet(this.invalidLinkedPositions);
    }

    /** 最近条目 id 列表（队首最新，上限 16；物品 itemId / 流体 fluidId）。 */
    public List<String> recentIds() {
        List<String> out = new ArrayList<>(this.recentEntries.size());
        for (RecentEntryData r : this.recentEntries) out.add(r.id);
        return out;
    }

    public Boolean autoStoreMinedDrops() {
        return this.autoStoreMinedDrops;
    }

    public Boolean useBdNetwork() {
        return this.useBdNetwork;
    }

    public Boolean funnelEnabled() {
        return this.funnelEnabled;
    }

    public ContainerData.QuickSlotData quickSlot(int slot) {
        if (slot < 0 || slot >= this.quickSlots.length) return ContainerData.QuickSlotData.EMPTY;
        return this.quickSlots[slot];
    }

    public ContainerData.GuiBindingData guiBinding(int slot) {
        if (slot < 0 || slot >= this.guiBindings.length) return ContainerData.GuiBindingData.NONE;
        return this.guiBindings[slot];
    }

    public boolean funnelTargetPresent() {
        return this.funnelTargetPresent;
    }

    public long funnelTargetPacked() {
        return this.funnelTargetPacked;
    }

    public RtsClientStorageQueryEngine queryEngine() {
        return this.queryEngine;
    }

    // ======================================================================
    //  容器级内容读取接口（按 ContainerKey 定向查询，供操作定位 / 局部渲染）
    // ======================================================================

    /** 该容器是否已有数据（全量或增量同步到达过）。 */
    public boolean hasContainer(ContainerKey key) {
        return this.containers.containsKey(key);
    }

    /** 获取容器数据（不存在返回 null）。 */
    public ContainerData getContainer(ContainerKey key) {
        return this.containers.get(key);
    }

    /** 该容器已应用的 revision（未同步返回 0）。 */
    public int getContainerRevision(ContainerKey key) {
        return this.appliedRevision.getOrDefault(key, 0);
    }

    /** 是否为槽位协议容器（普通容器 / 背包）。 */
    public boolean isSlotContainer(ContainerKey key) {
        return this.containers.get(key) instanceof SlotContainerData;
    }

    /** 普通容器：读取某槽位数据（越界/空槽返回 {@code SlotData.EMPTY}）。 */
    public ContainerData.SlotData getContainerSlot(ContainerKey key, int slotIndex) {
        if (!(this.containers.get(key) instanceof SlotContainerData data)) {
            return ContainerData.SlotData.EMPTY;
        }
        ContainerData.SlotData slot = data.slots.get(slotIndex);
        return slot == null ? ContainerData.SlotData.EMPTY : slot;
    }

    /** 普通容器：读取全部非空槽位（不可变视图，槽位协议消费用）。 */
    public Map<Integer, ContainerData.SlotData> getContainerSlots(ContainerKey key) {
        if (!(this.containers.get(key) instanceof SlotContainerData data)) {
            return Map.of();
        }
        return Collections.unmodifiableMap(data.slots);
    }

    /** 键值容器：读取某条目（缺失返回 {@code EntryData.EMPTY}）。 */
    public ContainerData.EntryData getContainerEntry(ContainerKey key, StableStackKey stackKey) {
        if (!(this.containers.get(key) instanceof EntryContainerData data)) {
            return ContainerData.EntryData.EMPTY;
        }
        ContainerData.EntryData entry = data.entries.get(stackKey);
        return entry == null ? ContainerData.EntryData.EMPTY : entry;
    }

    /** 键值容器：读取全部条目（不可变视图，条目协议消费用）。 */
    public Map<StableStackKey, ContainerData.EntryData> getContainerEntries(ContainerKey key) {
        if (!(this.containers.get(key) instanceof EntryContainerData data)) {
            return Map.of();
        }
        return Collections.unmodifiableMap(data.entries);
    }

    /** 该容器的物品/流体总量（跨槽位或跨条目求和；未知容器返回 0）。 */
    public long getContainerTotal(ContainerKey key) {
        ContainerData data = this.containers.get(key);
        if (data instanceof SlotContainerData slotData) {
            long total = 0L;
            for (ContainerData.SlotData slot : slotData.slots.values()) {
                if (!slot.isEmpty()) total += slot.count();
            }
            return total;
        }
        if (data instanceof EntryContainerData entryData) {
            long total = 0L;
            for (ContainerData.EntryData entry : entryData.entries.values()) {
                total += entry.amount();
            }
            return total;
        }
        return 0L;
    }

    /**
     * 槽位容器：槽位 → 变体 key（操作定位用；空槽返回 null）。
     * 变体 key 与服务器生成规则一致（"rts:vanilla"），可原样回传执行权威操作。
     */
    public StableStackKey slotKeyAt(ContainerKey key, int slotIndex) {
        ContainerData.SlotData slot = getContainerSlot(key, slotIndex);
        if (slot.isEmpty()) return null;
        return StackKeyCodec.keyOf(slot.prototype(), registryAccess());
    }

    // ======================================================================
    //  内部工具
    // ======================================================================

    /** 解绑清理：移除不在当前 linkedInfo 集合中的方块容器（物品/流体 kind）。 */
    private void pruneContainersByLinkedInfo() {
        Set<String> linkedKeys = new HashSet<>();
        for (var e : this.linkedInfo) {
            linkedKeys.add(e.dimension() + ":" + e.posPacked());
        }
        List<ContainerKey> toRemove = new ArrayList<>();
        for (ContainerKey key : this.containers.keySet()) {
            if (key.sourceType() != ContainerKey.SOURCE_VANILLA) continue;
            String k = key.dimension().location().toString() + ":" + key.pos().asLong();
            if (!linkedKeys.contains(k)) toRemove.add(key);
        }
        for (ContainerKey key : toRemove) {
            removeContainer(key);
        }
    }

    /** 最近条目推导：变更 itemId/fluidId 队首去重插入，上限 16。 */
    private void updateRecentEntries(Set<String> changedItemIds) {
        if (changedItemIds == null || changedItemIds.isEmpty()) return;
        for (String id : changedItemIds) {
            if (id == null || id.isBlank()) continue;
            this.recentEntries.removeIf(r -> r.id.equals(id));
            this.recentEntries.add(0, new RecentEntryData(id));
        }
        while (this.recentEntries.size() > RECENT_LIMIT) {
            this.recentEntries.remove(this.recentEntries.size() - 1);
        }
    }

    private static void mergeDelta(Map<String, Long> map, String key, long delta) {
        long current = map.getOrDefault(key, 0L);
        long next = current + delta;
        if (next <= 0L) map.remove(key);
        else map.put(key, next);
    }

    private static void mergeDelta(Map<StableStackKey, Long> map, StableStackKey key, long delta) {
        long current = map.getOrDefault(key, 0L);
        long next = current + delta;
        if (next <= 0L) map.remove(key);
        else map.put(key, next);
    }

    private SlotContainerData getOrCreateSlotContainer(ContainerKey key) {
        ContainerData existing = this.containers.get(key);
        if (existing instanceof SlotContainerData slotData) return slotData;
        SlotContainerData data = new SlotContainerData(key);
        this.containers.put(key, data);
        return data;
    }

    private EntryContainerData getOrCreateEntryContainer(ContainerKey key) {
        ContainerData existing = this.containers.get(key);
        if (existing instanceof EntryContainerData entryData) return entryData;
        EntryContainerData data = new EntryContainerData(key);
        this.containers.put(key, data);
        return data;
    }

    private static net.minecraft.core.RegistryAccess registryAccess() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level == null ? net.minecraft.core.RegistryAccess.EMPTY : mc.level.registryAccess();
    }

    // ======================================================================
    //  值类型
    // ======================================================================

    /** 最近条目上限。 */
    private static final int RECENT_LIMIT = 16;

    /** 最近条目（id 足够，preview 由 UI 主线程构建）。 */
    private record RecentEntryData(String id) {
    }

    /** 某容器对全局聚合索引的贡献（key 级绝对值，remove/rebuild 时精确扣减）。 */
    private static final class ContainerContrib {
        final Map<StableStackKey, Long> entryAmounts = new HashMap<>();
        final Map<StableStackKey, Long> entryCapacities = new HashMap<>();
        final Map<StableStackKey, ItemStack> entryPrototypes = new HashMap<>();
    }
}
