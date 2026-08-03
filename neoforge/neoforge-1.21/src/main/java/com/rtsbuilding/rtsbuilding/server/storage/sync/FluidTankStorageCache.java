package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.api.storage.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.fluids.FluidUtil;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 普通方块 tank（{@link IFluidHandler}，无订阅源）的内置 {@link StorageCache}
 * 实现 —— tank 槽位 diff 变更检测。
 *
 * <p>这是流体侧的兜底缓存：凡是没有键值流体 addon 认领的 handler（第三方
 * 模组 tank、机器等）都以 tank diff 处理。tank 数量通常很少，O(tanks) 每轮
 * 扫描成本可忽略；容量变化（如科技树升级）同样输出 EntryChange。
 *
 * <p>key 规范化为 {@code typeId="rts:fluid"} + fluidId UTF-8；原型为桶物品栈
 * （渲染/操作定位用）。
 */
public final class FluidTankStorageCache implements StorageCache {

    private final ServerPlayer player;
    private final IFluidHandler handler;

    /** 上一次扫描的快照：tankIndex → 条目。 */
    private CachedTank[] front = new CachedTank[0];

    /** 按稳定 key 累计的数量与原型。 */
    private final Map<StableStackKey, Long> countsByKey = new HashMap<>();
    private final Map<StableStackKey, ItemStack> prototypeByKey = new HashMap<>();

    public FluidTankStorageCache(ServerPlayer player, IFluidHandler handler) {
        this.player = player;
        this.handler = handler;
    }

    // ======================================================================
    //  StorageCache —— 变更检测
    // ======================================================================

    @Override
    public List<Change> update() {
        int tanks = numTanks();
        if (tanks > this.front.length) {
            this.front = Arrays.copyOf(this.front, tanks);
        }

        List<Change> changes = new ArrayList<>();
        for (int tank = 0; tank < tanks; tank++) {
            CachedTank oldEntry = this.front[tank];
            CachedTank newEntry = readTank(tank);
            this.front[tank] = newEntry;

            if (oldEntry == null && newEntry == null) continue;
            if (oldEntry != null && newEntry != null && oldEntry.equals(newEntry)) continue;

            // 移除旧 tank 的贡献
            if (oldEntry != null && !oldEntry.isEmpty()) {
                applyDelta(oldEntry.fluidId(), -oldEntry.amount());
            }
            // 加入新 tank 的贡献（含容量变化 —— 容量不同即视为变更）
            if (newEntry != null && !newEntry.isEmpty()) {
                applyDelta(newEntry.fluidId(), newEntry.amount());
            }

            StableStackKey key = StackKeyCodec.fluidKey(newEntry == null || newEntry.isEmpty()
                    ? oldEntry.fluidId() : newEntry.fluidId());
            changes.add(new EntryChange(key,
                    newEntry == null ? 0L : newEntry.amount(),
                    newEntry == null ? 0L : newEntry.capacity(),
                    newEntry == null || newEntry.isEmpty() ? null : prototypeOf(newEntry.fluidId())));
        }

        if (tanks < this.front.length) {
            for (int tank = tanks; tank < this.front.length; tank++) {
                CachedTank oldEntry = this.front[tank];
                if (oldEntry != null && !oldEntry.isEmpty()) {
                    applyDelta(oldEntry.fluidId(), -oldEntry.amount());
                    changes.add(new EntryChange(StackKeyCodec.fluidKey(oldEntry.fluidId()), 0L, 0L, null));
                }
                this.front[tank] = null;
            }
            this.front = Arrays.copyOf(this.front, tanks);
        }

        return changes;
    }

    // ======================================================================
    //  StorageCache —— 全量导出 / 查询
    // ======================================================================

    @Override
    public List<? extends Snapshot> snapshotAll() {
        List<Snapshot.EntrySnapshot> out = new ArrayList<>();
        for (CachedTank entry : this.front) {
            if (entry == null || entry.isEmpty()) continue;
            out.add(new Snapshot.EntrySnapshot(
                    StackKeyCodec.fluidKey(entry.fluidId()), entry.amount(), entry.capacity(),
                    prototypeOf(entry.fluidId())));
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
        // 流体不参与物品聚合；空实现
    }

    @Override
    public void getAvailableEntries(Map<ItemStack, Long> out) {
        for (var e : this.prototypeByKey.entrySet()) {
            out.merge(e.getValue().copy(), this.countsByKey.getOrDefault(e.getKey(), 0L), Long::sum);
        }
    }

    // ======================================================================
    //  StorageCache —— 权威 IO（IFluidHandler 边界 int 分批）
    // ======================================================================

    @Override
    public ExtractResult extract(ServerPlayer serverPlayer, StableStackKey key, long amount) {
        Fluid fluid = fluidOf(key);
        if (fluid == null || amount <= 0L) return ExtractResult.failure(key, amount);

        long extracted = 0L;
        long remaining = amount;
        while (remaining > 0L) {
            int batch = (int) Math.min(remaining, Integer.MAX_VALUE);
            FluidStack drained = this.handler.drain(new FluidStack(fluid, batch),
                    IFluidHandler.FluidAction.EXECUTE);
            if (drained.isEmpty()) break;
            extracted += drained.getAmount();
            remaining -= drained.getAmount();
        }
        if (extracted > 0L) invalidate();
        return new ExtractResult(key, extracted, remaining);
    }

    @Override
    public long insert(ServerPlayer serverPlayer, StableStackKey key, long amount, boolean simulate) {
        Fluid fluid = fluidOf(key);
        if (fluid == null || amount <= 0L) return amount;

        long remaining = amount;
        while (remaining > 0L) {
            int batch = (int) Math.min(remaining, Integer.MAX_VALUE);
            int accepted = this.handler.fill(new FluidStack(fluid, batch),
                    simulate ? IFluidHandler.FluidAction.SIMULATE : IFluidHandler.FluidAction.EXECUTE);
            remaining -= accepted;
            if (accepted <= 0) break;
        }
        if (!simulate && remaining < amount) invalidate();
        return remaining;
    }

    // ======================================================================
    //  StorageCache —— 生命周期
    // ======================================================================

    @Override
    public void invalidate() {
        this.front = new CachedTank[0];
        this.countsByKey.clear();
        this.prototypeByKey.clear();
    }

    @Override
    public void release() {
        invalidate();
    }

    // ======================================================================
    //  内部工具
    // ======================================================================

    private int numTanks() {
        try {
            return this.handler.getTanks();
        } catch (Exception e) {
            return 0;
        }
    }

    private CachedTank readTank(int tank) {
        try {
            FluidStack stack = this.handler.getFluidInTank(tank);
            if (stack == null || stack.isEmpty()) return CachedTank.EMPTY;
            ResourceLocation id = BuiltInRegistries.FLUID.getKey(stack.getFluid());
            if (id == null) return CachedTank.EMPTY;
            return new CachedTank(id.toString(), stack.getAmount(),
                    Math.max(0L, this.handler.getTankCapacity(tank)));
        } catch (Exception e) {
            return CachedTank.EMPTY;
        }
    }

    private void applyDelta(String fluidId, long delta) {
        StableStackKey key = StackKeyCodec.fluidKey(fluidId);
        long current = this.countsByKey.getOrDefault(key, 0L);
        long next = current + delta;
        if (next <= 0L) {
            this.countsByKey.remove(key);
            this.prototypeByKey.remove(key);
        } else {
            this.countsByKey.put(key, next);
            this.prototypeByKey.putIfAbsent(key, prototypeOf(fluidId));
        }
    }

    private static Fluid fluidOf(StableStackKey key) {
        String fluidId = StackKeyCodec.fluidIdOf(key);
        if (fluidId == null) return null;
        ResourceLocation id = ResourceLocation.tryParse(fluidId);
        if (id == null || !BuiltInRegistries.FLUID.containsKey(id)) return null;
        return BuiltInRegistries.FLUID.get(id);
    }

    private static ItemStack prototypeOf(String fluidId) {
        ResourceLocation id = ResourceLocation.tryParse(fluidId);
        if (id == null || !BuiltInRegistries.FLUID.containsKey(id)) return ItemStack.EMPTY;
        Fluid fluid = BuiltInRegistries.FLUID.get(id);
        if (fluid == null) return ItemStack.EMPTY;
        return FluidUtil.getFilledBucket(new FluidStack(fluid, FluidType.BUCKET_VOLUME));
    }

    // ======================================================================
    //  值类型
    // ======================================================================

    private record CachedTank(String fluidId, long amount, long capacity) {
        static final CachedTank EMPTY = new CachedTank("", 0L, 0L);

        boolean isEmpty() {
            return fluidId.isEmpty();
        }
    }
}
