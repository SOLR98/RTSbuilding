package com.rtsbuilding.addon.beyonddimensions;

import com.rtsbuilding.rtsbuilding.api.storage.*;
import com.wintercogs.beyonddimensions.api.dimensionnet.UnifiedStorage;
import com.wintercogs.beyonddimensions.api.storage.key.KeyAmount;
import com.wintercogs.beyonddimensions.api.storage.key.impl.FluidStackKey;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.fluids.FluidUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * BD 网络流体的 StorageCache 实现（delta 订阅 + 现读绝对值）。
 *
 * <p>模式与物品侧 {@code BdHandlerCache} 完全一致：{@code subscribeDeltaWeak}
 * 只做"变更通知"（写入变更 key 集合），{@code update()} 时对每个变更 key
 * 通过 {@code getStackByKey()} O(1) 现读绝对值并输出 EntryChange；
 * {@code subscribeAnyWeak} 作为结构性变更兜底（全量重建）。非必要不扫描。
 *
 * <p>key 规范化为 {@code typeId="bd:fluid"} + fluidId UTF-8；IO 走
 * {@link UnifiedStorage} 原生 long 直通（零分批）。
 */
public final class BdFluidHandlerCache implements StorageCache {

    private static final Logger LOGGER = LoggerFactory.getLogger("RTSBuilding/BD");

    private final UnifiedStorage storage;
    private final ServerPlayer player;

    private AutoCloseable deltaSub;
    private AutoCloseable anySub;

    /** 变更通知集合（任意线程写入，update() 消费后清空）。 */
    private final Set<FluidStackKey> changedKeys = ConcurrentHashMap.newKeySet();

    private volatile boolean fullRebuildNeeded;

    /** 聚合计数（绝对值维护）。 */
    private final Map<StableStackKey, Long> countsByKey = new HashMap<>();
    private final Map<StableStackKey, ItemStack> prototypeByKey = new HashMap<>();

    public BdFluidHandlerCache(ServerPlayer player, UnifiedStorage storage) {
        this.player = player;
        this.storage = storage;
        this.deltaSub = storage.subscribeDeltaWeak(this, (owner, key, size, isInsert) -> {
            if (key instanceof FluidStackKey fluidKey) this.changedKeys.add(fluidKey);
        });
        this.anySub = storage.subscribeAnyWeak(this, self -> this.fullRebuildNeeded = true);
        rebuildAll();
    }

    // ======================================================================
    //  StorageCache —— 变更检测
    // ======================================================================

    @Override
    public List<Change> update() {
        if (this.fullRebuildNeeded) {
            this.fullRebuildNeeded = false;
            return rebuildAll();
        }
        if (this.changedKeys.isEmpty()) return List.of();

        long capacity = networkCapacity();
        List<Change> changes = new ArrayList<>();
        for (FluidStackKey key : this.changedKeys) {
            KeyAmount ka = safeGetStackByKey(key);
            long amount = ka == null ? 0L : ka.amount();
            StableStackKey sk = encodeKey(key);
            long old = this.countsByKey.getOrDefault(sk, 0L);

            // 现读绝对值 → 输出（数量归零 = 删除）
            applyAggregation(sk, old, amount, amount > 0L ? prototypeOf(key) : null);
            changes.add(new EntryChange(sk, Math.max(0L, amount), capacity,
                    amount > 0L ? prototypeOf(key) : null));
        }
        this.changedKeys.clear();
        return changes;
    }

    /** 全量重建：经 {@link UnifiedStorage#getStorage()} 单次取回全部条目，输出完整 EntryChange 列表。 */
    private List<Change> rebuildAll() {
        this.countsByKey.clear();
        this.prototypeByKey.clear();

        long capacity = networkCapacity();
        List<Change> changes = new ArrayList<>();
        for (KeyAmount ka : this.storage.getStorage()) {
            if (ka == null || ka.isEmpty()) continue;
            if (!(ka.key() instanceof FluidStackKey key)) continue;

            StableStackKey sk = encodeKey(key);
            this.countsByKey.put(sk, ka.amount());
            this.prototypeByKey.put(sk, prototypeOf(key));
            changes.add(new EntryChange(sk, ka.amount(), capacity, prototypeOf(key)));
        }
        return changes;
    }

    // ======================================================================
    //  StorageCache —— 全量导出 / 查询
    // ======================================================================

    @Override
    public List<? extends Snapshot> snapshotAll() {
        long capacity = networkCapacity();
        List<Snapshot.EntrySnapshot> out = new ArrayList<>();
        for (KeyAmount ka : this.storage.getStorage()) {
            if (ka == null || ka.isEmpty()) continue;
            if (!(ka.key() instanceof FluidStackKey key)) continue;
            out.add(new Snapshot.EntrySnapshot(encodeKey(key), ka.amount(), capacity, prototypeOf(key)));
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
    //  StorageCache —— 权威 IO（BD 原生 long 直通，零分批）
    // ======================================================================

    @Override
    public ExtractResult extract(ServerPlayer serverPlayer, StableStackKey key, long amount) {
        FluidStackKey bdKey = decodeKey(key);
        if (bdKey == null || amount <= 0L) return ExtractResult.failure(key, amount);
        KeyAmount result = this.storage.extract(bdKey, amount, false, false);
        if (result == null || result.isEmpty()) return ExtractResult.failure(key, amount);
        return new ExtractResult(key, result.amount(), Math.max(0L, amount - result.amount()));
    }

    @Override
    public long insert(ServerPlayer serverPlayer, StableStackKey key, long amount, boolean simulate) {
        FluidStackKey bdKey = decodeKey(key);
        if (bdKey == null || amount <= 0L) return amount;
        KeyAmount result = this.storage.insert(bdKey, amount, simulate);
        if (result == null || result.isEmpty()) return 0L;
        return result.amount();
    }

    // ======================================================================
    //  StorageCache —— 生命周期
    // ======================================================================

    @Override
    public void invalidate() {
        this.fullRebuildNeeded = true;
    }

    @Override
    public void release() {
        try {
            if (this.deltaSub != null) this.deltaSub.close();
        } catch (Exception ignored) {
        }
        try {
            if (this.anySub != null) this.anySub.close();
        } catch (Exception ignored) {
        }
        this.deltaSub = null;
        this.anySub = null;
        this.changedKeys.clear();
        this.countsByKey.clear();
        this.prototypeByKey.clear();
    }

    // ======================================================================
    //  Key 编解码（"bd:fluid"：fluidId UTF-8 明文）
    // ======================================================================

    private StableStackKey encodeKey(FluidStackKey key) {
        ResourceLocation id = BuiltInRegistries.FLUID.getKey(key.getSource());
        return StableStackKey.of(StableStackKey.TYPE_BD_FLUID,
                id.toString().getBytes(StandardCharsets.UTF_8));
    }

    private FluidStackKey decodeKey(StableStackKey key) {
        String fluidId = StackKeyCodec.fluidIdOf(key);
        if (fluidId == null) return null;
        ResourceLocation id = ResourceLocation.tryParse(fluidId);
        if (id == null || !BuiltInRegistries.FLUID.containsKey(id)) return null;
        return new FluidStackKey(new FluidStack(BuiltInRegistries.FLUID.get(id), 1));
    }

    // ======================================================================
    //  内部工具
    // ======================================================================

    private long networkCapacity() {
        try {
            return Math.max(0L, this.storage.getSlotCapacity(0));
        } catch (Exception e) {
            return 0L;
        }
    }

    private KeyAmount safeGetStackByKey(FluidStackKey key) {
        try {
            return this.storage.getStackByKey(key);
        } catch (Exception e) {
            return null;
        }
    }

    private static ItemStack prototypeOf(FluidStackKey key) {
        FluidStack stack = key.getRenderStack();
        if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
        return FluidUtil.getFilledBucket(stack);
    }

    private void applyAggregation(StableStackKey sk, long oldAmount, long newAmount, ItemStack prototype) {
        if (newAmount <= 0L) {
            this.countsByKey.remove(sk);
            this.prototypeByKey.remove(sk);
        } else {
            this.countsByKey.put(sk, newAmount);
            if (prototype != null && !prototype.isEmpty()) {
                this.prototypeByKey.put(sk, prototype);
            }
        }
    }
}
