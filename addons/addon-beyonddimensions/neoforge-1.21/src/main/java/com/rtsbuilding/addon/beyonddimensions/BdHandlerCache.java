package com.rtsbuilding.addon.beyonddimensions;

import com.rtsbuilding.rtsbuilding.api.storage.*;
import com.wintercogs.beyonddimensions.api.dimensionnet.UnifiedStorage;
import com.wintercogs.beyonddimensions.api.storage.key.KeyAmount;
import com.wintercogs.beyonddimensions.api.storage.key.impl.ItemStackKey;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * BD 网络的 StorageCache 实现（delta 订阅 + 现读绝对值）。
 *
 * <p>模式：{@code subscribeDeltaWeak} 只做"变更通知"（写入变更 key 集合），
 * {@code update()} 时对每个变更 key 通过 {@code getStackByKey()} O(1) 现读绝对
 * 值并输出 EntryChange；{@code subscribeAnyWeak} 作为结构性变更兜底（触发全量
 * 重建）。同一 tick 内同 key 多次变更自动 coalesce，无累计误差。
 *
 * <p>订阅采用弱引用，本类须被外部（sync 服务）强引用；释放时关闭订阅。
 */
public final class BdHandlerCache implements StorageCache {

    private static final Logger LOGGER = LoggerFactory.getLogger("RTSBuilding/BD");

    private final UnifiedStorage storage;
    private final ServerPlayer player;

    private AutoCloseable deltaSub;
    private AutoCloseable anySub;

    /** 变更通知集合（任意线程写入，update() 消费后清空）。 */
    private final Set<ItemStackKey> changedKeys = ConcurrentHashMap.newKeySet();

    private volatile boolean fullRebuildNeeded;

    /** 聚合计数（绝对值维护）。 */
    private final Map<StableStackKey, Long> countsByKey = new HashMap<>();
    private final Map<StableStackKey, ItemStack> prototypeByKey = new HashMap<>();
    private final Map<String, Long> countsByItem = new HashMap<>();

    /** 全量视图（重建时填充，供 snapshotAll）。 */
    private final List<ItemStackKey> allKeys = new ArrayList<>();

    public BdHandlerCache(ServerPlayer player, UnifiedStorage storage) {
        this.player = player;
        this.storage = storage;
        this.deltaSub = storage.subscribeDeltaWeak(this, (owner, key, size, isInsert) -> {
            if (key instanceof ItemStackKey itemKey) this.changedKeys.add(itemKey);
        });
        this.anySub = storage.subscribeAnyWeak(this, self -> this.fullRebuildNeeded = true);
        rebuildAll();
    }

    // ======================================================================
    //  BD 订阅回调
    // ======================================================================

    /** delta 事件：只记录变更 key（值在 update() 时现读）。 */
    private void onDelta(BdHandlerCache owner, com.wintercogs.beyonddimensions.api.storage.key.IStackKey<?> key,
                         Long size, Boolean isInsert) {
        if (key instanceof ItemStackKey itemKey) this.changedKeys.add(itemKey);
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

        List<Change> changes = new ArrayList<>();
        for (ItemStackKey key : this.changedKeys) {
            KeyAmount ka = safeGetStackByKey(key);
            long amount = ka == null ? 0L : ka.amount();
            ItemStack outStack = readOutStack(key);

            StableStackKey sk = encodeKey(key, outStack);
            long old = this.countsByKey.getOrDefault(sk, 0L);

            // 现读绝对值 → 输出（数量归零 = 删除）
            applyAggregation(sk, old, amount, outStack);
            changes.add(new EntryChange(sk, Math.max(0L, amount), 0L,
                    outStack == null || outStack.isEmpty() ? null : outStack.copy()));
        }
        this.changedKeys.clear();
        return changes;
    }

    /** 全量重建：经 {@link UnifiedStorage#getStorage()} 单次取回全部条目，输出完整 EntryChange 列表。 */
    private List<Change> rebuildAll() {
        this.countsByKey.clear();
        this.prototypeByKey.clear();
        this.countsByItem.clear();
        this.allKeys.clear();

        List<Change> changes = new ArrayList<>();
        for (KeyAmount ka : this.storage.getStorage()) {
            if (ka == null || ka.isEmpty()) continue;
            if (!(ka.key() instanceof ItemStackKey key)) continue;
            ItemStack outStack = readOutStack(key);
            if (outStack == null || outStack.isEmpty()) continue;

            this.allKeys.add(key);
            StableStackKey sk = encodeKey(key, outStack);
            this.countsByKey.put(sk, ka.amount());
            this.prototypeByKey.put(sk, outStack.copy());
            this.countsByItem.merge(itemIdOf(outStack), ka.amount(), Long::sum);
            changes.add(new EntryChange(sk, ka.amount(), 0L, outStack.copy()));
        }
        return changes;
    }

    // ======================================================================
    //  StorageCache —— 全量导出 / 查询
    // ======================================================================

    @Override
    public List<? extends Snapshot> snapshotAll() {
        List<Snapshot.EntrySnapshot> out = new ArrayList<>();
        for (KeyAmount ka : this.storage.getStorage()) {
            if (ka == null || ka.isEmpty()) continue;
            if (!(ka.key() instanceof ItemStackKey key)) continue;
            ItemStack outStack = readOutStack(key);
            if (outStack == null || outStack.isEmpty()) continue;
            out.add(new Snapshot.EntrySnapshot(encodeKey(key, outStack), ka.amount(), 0L, outStack.copy()));
        }
        return out;
    }

    @Override
    public long getCount(StableStackKey key) {
        return this.countsByKey.getOrDefault(key, 0L);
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

    @Override
    public ItemStack getPrototype(StableStackKey key) {
        ItemStack proto = this.prototypeByKey.get(key);
        return proto == null ? ItemStack.EMPTY : proto.copy();
    }

    // ======================================================================
    //  StorageCache —— 权威 IO（BD 原生 long 直通，零分批）
    // ======================================================================

    @Override
    public ExtractResult extract(ServerPlayer serverPlayer, StableStackKey key, long amount) {
        ItemStackKey bdKey = decodeKey(key);
        if (bdKey == null || amount <= 0L) return ExtractResult.failure(key, amount);
        KeyAmount result = this.storage.extract(bdKey, amount, false, false);
        if (result == null || result.isEmpty()) return ExtractResult.failure(key, amount);
        return new ExtractResult(key, result.amount(), Math.max(0L, amount - result.amount()));
    }

    @Override
    public long insert(ServerPlayer serverPlayer, StableStackKey key, long amount, boolean simulate) {
        ItemStackKey bdKey = decodeKey(key);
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
        this.countsByItem.clear();
        this.allKeys.clear();
    }

    // ======================================================================
    //  Key 编解码（"bd:item"：ItemStack NBT 文本形式）
    // ======================================================================

    /** 将 BD ItemStackKey 编码为稳定 key（用渲染栈完整序列化，含组件）。 */
    private StableStackKey encodeKey(ItemStackKey key, ItemStack outStack) {
        ItemStack base = outStack != null && !outStack.isEmpty()
                ? outStack : key.getRenderStack();
        if (base == null || base.isEmpty()) {
            // 兜底：仅物品 ID
            String id = BuiltInRegistries.ITEM.getKey(key.getSource()).toString();
            return StableStackKey.of(StableStackKey.TYPE_BD_ITEM, id.getBytes(StandardCharsets.UTF_8));
        }
        ItemStack proto = base.copy();
        proto.setCount(1);
        net.minecraft.nbt.Tag tag = proto.saveOptional(registryAccess());
        if (tag == null) {
            CompoundTag fallback = new CompoundTag();
            fallback.putString("i", BuiltInRegistries.ITEM.getKey(proto.getItem()).toString());
            tag = fallback;
        }
        return StableStackKey.of(StableStackKey.TYPE_BD_ITEM,
                tag.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** 将稳定 key 解码回 BD ItemStackKey（服务端权威操作使用）。 */
    private ItemStackKey decodeKey(StableStackKey key) {
        if (!StableStackKey.TYPE_BD_ITEM.equals(key.typeId().toString())) return null;
        try {
            net.minecraft.nbt.Tag parsed = TagParser.parseTag(new String(key.serializedKey(), StandardCharsets.UTF_8));
            if (!(parsed instanceof CompoundTag tag)) return null;
            ItemStack stack = ItemStack.parseOptional(registryAccess(), tag);
            if (stack == null || stack.isEmpty()) return null;
            stack.setCount(1);
            return new ItemStackKey(stack);
        } catch (Exception e) {
            return null;
        }
    }

    // ======================================================================
    //  内部工具
    // ======================================================================

    private RegistryAccess registryAccess() {
        return this.player.level().registryAccess();
    }

    private KeyAmount safeGetStackByKey(ItemStackKey key) {
        try {
            return this.storage.getStackByKey(key);
        } catch (Exception e) {
            return null;
        }
    }

    private ItemStack readOutStack(ItemStackKey key) {
        try {
            Object out = this.storage.getOutStackByKey(key);
            return out instanceof ItemStack stack ? stack : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String itemIdOf(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "";
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    private void applyAggregation(StableStackKey sk, long oldAmount, long newAmount, ItemStack prototype) {
        if (newAmount <= 0L) {
            this.countsByKey.remove(sk);
            this.prototypeByKey.remove(sk);
        } else {
            this.countsByKey.put(sk, newAmount);
            if (prototype != null && !prototype.isEmpty()) {
                this.prototypeByKey.put(sk, prototype.copy());
            }
        }
        if (prototype == null || prototype.isEmpty()) return;
        String itemId = itemIdOf(prototype);
        long current = this.countsByItem.getOrDefault(itemId, 0L);
        long next = current + (newAmount - oldAmount);
        if (next <= 0L) {
            this.countsByItem.remove(itemId);
        } else {
            this.countsByItem.put(itemId, next);
        }
    }
}
