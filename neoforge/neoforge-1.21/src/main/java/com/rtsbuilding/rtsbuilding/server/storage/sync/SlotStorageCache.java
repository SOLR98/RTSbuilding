package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.api.compat.RefreshableSnapshotHandler;
import com.rtsbuilding.rtsbuilding.api.storage.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.*;

/**
 * 普通 {@link IItemHandler} 容器（箱子/熔炉/抽屉/背包等）的内置
 * {@link StorageCache} 实现 —— 槽位协议变更检测。
 *
 * <p>这是兜底 provider 缓存：凡是没有键值 addon 认领的 handler 都由这里
 * 以槽位 diff 处理。它完全不触碰旧页面管线使用的
 * {@code RtsHandlerCache} / {@code RtsAggregateStorage} 路径——两者并存。
 *
 * <p>key 规范化为 {@code typeId="rts:vanilla"} + 序列化的
 * {@code (itemId + DataComponentPatch)} 身份，因此 NBT 变体是独立 key，
 * IO 仍保持完整组件精度。
 */
public final class SlotStorageCache implements StorageCache {

    private final ServerPlayer player;
    private final IItemHandler handler;

    /** 上一次扫描的快照：slotIndex → 条目。 */
    private SlotEntry[] front = new SlotEntry[0];

    /** 按稳定 key 累计的数量。 */
    private final Map<StableStackKey, Long> countsByKey = new HashMap<>();

    /** 按稳定 key 的代表栈（count=1）。 */
    private final Map<StableStackKey, ItemStack> prototypeByKey = new HashMap<>();

    /** 按规范物品注册 ID 的聚合数量（查询索引）。 */
    private final Map<String, Long> countsByItem = new HashMap<>();

    public SlotStorageCache(ServerPlayer player, IItemHandler handler) {
        this.player = player;
        this.handler = handler;
    }

    // ======================================================================
    //  StorageCache —— 变更检测
    // ======================================================================

    @Override
    public List<Change> update() {
        if (handler instanceof RefreshableSnapshotHandler refreshable) {
            refreshable.ensureFreshSnapshot();
        }

        int slots = numSlots();
        if (slots > this.front.length) {
            this.front = Arrays.copyOf(this.front, slots);
        }

        List<Change> changes = new ArrayList<>();

        for (int slot = 0; slot < slots; slot++) {
            SlotEntry oldEntry = this.front[slot];
            SlotEntry newEntry = readSlot(slot);
            this.front[slot] = newEntry;

            if (oldEntry == null && newEntry == null) continue;
            if (oldEntry != null && newEntry != null
                    && oldEntry.itemId.equals(newEntry.itemId)
                    && oldEntry.count == newEntry.count
                    && ItemStack.isSameItemSameComponents(oldEntry.prototype, newEntry.prototype)) {
                continue;
            }

            // 移除旧槽位的贡献
            if (oldEntry != null && !oldEntry.isEmpty()) {
                applyDelta(oldEntry, -oldEntry.count);
            }
            // 加入新槽位的贡献
            if (newEntry != null && !newEntry.isEmpty()) {
                applyDelta(newEntry, newEntry.count);
            }

            changes.add(new SlotChange(
                    slot,
                    oldEntry == null || oldEntry.isEmpty() ? null : oldEntry.itemId,
                    newEntry == null || newEntry.isEmpty() ? null : newEntry.itemId,
                    newEntry == null ? 0L : newEntry.count,
                    newEntry == null ? null : newEntry.prototype.copy()));
        }

        if (slots < this.front.length) {
            for (int slot = slots; slot < this.front.length; slot++) {
                SlotEntry oldEntry = this.front[slot];
                if (oldEntry != null && !oldEntry.isEmpty()) {
                    applyDelta(oldEntry, -oldEntry.count);
                    changes.add(SlotChange.removal(slot, oldEntry.itemId));
                }
                this.front[slot] = null;
            }
            this.front = Arrays.copyOf(this.front, slots);
        }

        return changes;
    }

    // ======================================================================
    //  StorageCache —— 全量导出 / 查询
    // ======================================================================

    @Override
    public List<? extends Snapshot> snapshotAll() {
        List<Snapshot.SlotSnapshot> out = new ArrayList<>();
        for (int slot = 0; slot < this.front.length; slot++) {
            SlotEntry entry = this.front[slot];
            if (entry == null || entry.isEmpty()) continue;
            out.add(new Snapshot.SlotSnapshot(slot, entry.itemId, entry.count, entry.prototype.copy()));
        }
        return out;
    }

    @Override
    public long getCount(StableStackKey key) {
        return this.countsByKey.getOrDefault(key, 0L);
    }

    @Override
    public ItemStack getPrototype(StableStackKey key) {
        ItemStack proto = this.prototypeByKey.get(key);
        return proto == null ? ItemStack.EMPTY : proto.copy();
    }

    @Override
    public void getAvailableItems(Map<String, Long> out) {
        for (var e : this.countsByItem.entrySet()) {
            out.merge(e.getKey(), e.getValue(), Long::sum);
        }
    }

    @Override
    public void getAvailableEntries(Map<ItemStack, Long> out) {
        for (var e : this.prototypeByKey.entrySet()) {
            out.merge(e.getValue().copy(), this.countsByKey.getOrDefault(e.getKey(), 0L), Long::sum);
        }
    }

    // ======================================================================
    //  StorageCache —— 权威 IO（long 数量，在 handler 边界做 int 分批）
    // ======================================================================

    @Override
    public ExtractResult extract(ServerPlayer serverPlayer, StableStackKey key, long amount) {
        ItemStack proto = this.prototypeByKey.get(key);
        if (proto == null || proto.isEmpty() || amount <= 0L) {
            return ExtractResult.failure(key, amount);
        }

        long extracted = 0L;
        long remaining = amount;
        int slots = numSlots();
        for (int slot = 0; slot < slots && remaining > 0L; slot++) {
            ItemStack stack = handler.getStackInSlot(slot);
            if (stack.isEmpty() || !stack.is(proto.getItem())) continue;
            if (!ItemStack.isSameItemSameComponents(stack, proto)) continue;

            int batch = (int) Math.min(remaining, Integer.MAX_VALUE);
            ItemStack part = handler.extractItem(slot, batch, false);
            if (part.isEmpty()) continue;
            extracted += part.getCount();
            remaining -= part.getCount();
        }

        if (extracted > 0L) invalidate();
        return new ExtractResult(key, extracted, remaining);
    }

    @Override
    public long insert(ServerPlayer serverPlayer, StableStackKey key, long amount, boolean simulate) {
        if (amount <= 0L) return 0L;
        ItemStack proto = this.prototypeByKey.get(key);
        ItemStack base = proto != null && !proto.isEmpty()
                ? proto.copy()
                : StackKeyCodec.decodePrototype(key, this.player.level().registryAccess());
        if (base == null || base.isEmpty()) {
            return amount; // 未知变体 —— 无法存入
        }
        base.setCount(1);

        long remaining = amount;
        while (remaining > 0L) {
            int batch = (int) Math.min(remaining, Integer.MAX_VALUE);
            ItemStack part = base.copy();
            part.setCount(batch);
            ItemStack left = insertToHandler(part, simulate);
            long stored = batch - left.getCount();
            remaining -= stored;
            if (stored <= 0L) break; // 未存入任何数量
        }

        if (!simulate && remaining < amount) invalidate();
        return remaining;
    }

    // ======================================================================
    //  StorageCache —— 生命周期
    // ======================================================================

    @Override
    public void invalidate() {
        this.front = new SlotEntry[0];
        this.countsByKey.clear();
        this.prototypeByKey.clear();
        this.countsByItem.clear();
    }

    @Override
    public void release() {
        invalidate();
    }

    // ======================================================================
    //  Key codec（"rts:vanilla" —— 委托 api/storage 共享工具，客户端服务端一致）
    // ======================================================================

    // ======================================================================
    //  内部工具
    // ======================================================================

    private int numSlots() {
        try {
            return handler.getSlots();
        } catch (Exception e) {
            return 0;
        }
    }

    private SlotEntry readSlot(int slot) {
        try {
            ItemStack stack = handler.getStackInSlot(slot);
            if (stack == null || stack.isEmpty()) return SlotEntry.EMPTY;
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            long count = stack.getCount();
            ItemStack prototype = stack.copy();
            prototype.setCount(1);
            return new SlotEntry(id.toString(), count, prototype);
        } catch (Exception e) {
            return SlotEntry.EMPTY;
        }
    }

    private void applyDelta(SlotEntry entry, long delta) {
        StableStackKey key = StackKeyCodec.keyOf(entry.prototype, this.player.level().registryAccess());
        long current = this.countsByKey.getOrDefault(key, 0L);
        long next = current + delta;
        if (next <= 0L) {
            this.countsByKey.remove(key);
            this.prototypeByKey.remove(key);
        } else {
            this.countsByKey.put(key, next);
            this.prototypeByKey.putIfAbsent(key, entry.prototype.copy());
        }

        long itemCurrent = this.countsByItem.getOrDefault(entry.itemId, 0L);
        long itemNext = itemCurrent + delta;
        if (itemNext <= 0L) {
            this.countsByItem.remove(entry.itemId);
        } else {
            this.countsByItem.put(entry.itemId, itemNext);
        }
    }

    private ItemStack insertToHandler(ItemStack stack, boolean simulate) {
        ItemStack remain = stack.copy();
        int slots = numSlots();
        for (int slot = 0; slot < slots && !remain.isEmpty(); slot++) {
            remain = handler.insertItem(slot, remain, simulate);
        }
        return remain;
    }

    // ======================================================================
    //  值类型
    // ======================================================================

    private static final class SlotEntry {
        static final SlotEntry EMPTY = new SlotEntry("", 0L, ItemStack.EMPTY);

        final String itemId;
        final long count;
        final ItemStack prototype;

        SlotEntry(String itemId, long count, ItemStack prototype) {
            this.itemId = itemId;
            this.count = count;
            this.prototype = prototype;
        }

        boolean isEmpty() {
            return itemId.isEmpty();
        }
    }
}
