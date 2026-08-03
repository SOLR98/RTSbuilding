package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.api.storage.*;
import com.rtsbuilding.rtsbuilding.server.service.fluids.RtsFluidBufferService;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.fluids.FluidUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 内部流体缓冲（虚拟容器）的 {@link StorageCache} 实现。
 *
 * <p>数据源为 {@code session.sessionFlags.internalFluidMb}（fluidId → mb），
 * 容量由 {@link RtsFluidBufferService#internalFluidCapacityMb} 动态决定
 * （科技树升级）。条目极少，每轮 map diff 成本≈0；容量变化同样输出
 * EntryChange（newCapacity 不同即视为变更）。
 *
 * <p>虚拟容器 key：{@code virtualFluid(SOURCE_INTERNAL_FLUID, 当前维度)}。
 */
public final class InternalFluidBufferCache implements StorageCache {

    private final ServerPlayer player;
    private final RtsStorageSession session;

    /** 上次扫描快照：fluidId → mb（不可变拷贝）。 */
    private Map<String, Long> lastMap = Map.of();
    private long lastCapacity = -1L;

    public InternalFluidBufferCache(ServerPlayer player, RtsStorageSession session) {
        this.player = player;
        this.session = session;
    }

    // ======================================================================
    //  StorageCache —— 变更检测
    // ======================================================================

    @Override
    public List<Change> update() {
        Map<String, Long> current = this.session.sessionFlags.internalFluidMb;
        long capacity = RtsFluidBufferService.internalFluidCapacityMb(this.player);
        boolean capacityChanged = capacity != this.lastCapacity;

        List<Change> changes = new ArrayList<>();

        // 移除的条目
        for (var e : this.lastMap.entrySet()) {
            Long now = current.get(e.getKey());
            if (now == null || now <= 0L) {
                changes.add(new EntryChange(StackKeyCodec.fluidKey(e.getKey()), 0L, 0L, null));
            }
        }

        // 新增/变化的条目（容量变化时全量输出）
        for (var e : current.entrySet()) {
            long amount = e.getValue();
            if (amount <= 0L) continue;
            Long old = this.lastMap.get(e.getKey());
            if (capacityChanged || old == null || old.longValue() != amount) {
                changes.add(new EntryChange(StackKeyCodec.fluidKey(e.getKey()),
                        amount, Math.max(0L, capacity), prototypeOf(e.getKey())));
            }
        }

        this.lastMap = Map.copyOf(current);
        this.lastCapacity = capacity;
        return changes;
    }

    // ======================================================================
    //  StorageCache —— 全量导出 / 查询
    // ======================================================================

    @Override
    public List<? extends Snapshot> snapshotAll() {
        long capacity = RtsFluidBufferService.internalFluidCapacityMb(this.player);
        List<Snapshot.EntrySnapshot> out = new ArrayList<>();
        for (var e : this.session.sessionFlags.internalFluidMb.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0L) continue;
            out.add(new Snapshot.EntrySnapshot(StackKeyCodec.fluidKey(e.getKey()),
                    e.getValue(), Math.max(0L, capacity), prototypeOf(e.getKey())));
        }
        return out;
    }

    @Override
    public long getCount(StableStackKey key) {
        String fluidId = StackKeyCodec.fluidIdOf(key);
        if (fluidId == null) return 0L;
        return this.session.sessionFlags.internalFluidMb.getOrDefault(fluidId, 0L);
    }

    @Override
    public ItemStack getPrototype(StableStackKey key) {
        String fluidId = StackKeyCodec.fluidIdOf(key);
        if (fluidId == null) return ItemStack.EMPTY;
        return prototypeOf(fluidId);
    }

    @Override
    public void getAvailableItems(Map<String, Long> out) {
        // 流体不参与物品聚合；空实现
    }

    @Override
    public void getAvailableEntries(Map<ItemStack, Long> out) {
        for (var e : this.session.sessionFlags.internalFluidMb.entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0L) continue;
            out.merge(prototypeOf(e.getKey()), e.getValue(), Long::sum);
        }
    }

    // ======================================================================
    //  StorageCache —— 权威 IO（委托 RtsFluidBufferService，int 边界）
    // ======================================================================

    @Override
    public ExtractResult extract(ServerPlayer serverPlayer, StableStackKey key, long amount) {
        Fluid fluid = fluidOf(key);
        if (fluid == null || amount <= 0L) return ExtractResult.failure(key, amount);
        int batch = (int) Math.min(amount, Integer.MAX_VALUE);
        int drained = RtsFluidBufferService.extractFromBuffer(this.session, fluid, batch, true);
        return new ExtractResult(key, drained, Math.max(0L, amount - drained));
    }

    @Override
    public long insert(ServerPlayer serverPlayer, StableStackKey key, long amount, boolean simulate) {
        Fluid fluid = fluidOf(key);
        if (fluid == null || amount <= 0L) return amount;
        int batch = (int) Math.min(amount, Integer.MAX_VALUE);
        return RtsFluidBufferService.insertIntoBuffer(this.session, serverPlayer,
                new FluidStack(fluid, batch), !simulate);
    }

    // ======================================================================
    //  StorageCache —— 生命周期
    // ======================================================================

    @Override
    public void invalidate() {
        this.lastMap = Map.of();
        this.lastCapacity = -1L;
    }

    @Override
    public void release() {
        invalidate();
    }

    // ======================================================================
    //  内部工具
    // ======================================================================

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
}
