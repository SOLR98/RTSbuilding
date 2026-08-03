package com.rtsbuilding.addon.beyonddimensions;

import com.rtsbuilding.rtsbuilding.api.compat.*;
import com.rtsbuilding.rtsbuilding.api.storage.FluidStorageCacheProvider;
import com.rtsbuilding.rtsbuilding.api.storage.StorageCache;
import com.rtsbuilding.rtsbuilding.api.storage.StorageCacheProvider;
import com.wintercogs.beyonddimensions.api.capability.helper.unordered.FluidUnifiedStorageHandler;
import com.wintercogs.beyonddimensions.api.dimensionnet.DimensionsNet;
import com.wintercogs.beyonddimensions.api.dimensionnet.UnifiedStorage;
import com.wintercogs.beyonddimensions.api.storage.handler.impl.AbstractUnorderedStackHandler;
import com.wintercogs.beyonddimensions.api.storage.key.KeyAmount;
import com.wintercogs.beyonddimensions.api.storage.key.impl.ItemStackKey;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Mod("rtsbuilding_addon_beyonddimensions")
public class RtsBeyondDimensionsAddon {

    private static final Logger LOGGER = LoggerFactory.getLogger("RTSBuilding/BD");

    public RtsBeyondDimensionsAddon(IEventBus modEventBus, ModContainer modContainer) {
        var modFile = FMLLoader.getLoadingModList().getModFileById("beyonddimensions");
        if (modFile == null) {
            LOGGER.info("Beyond Dimensions not detected — addon will not register");
            return;
        }
        RtsCompatRegistry.register(new BdStorageProvider());
        RtsCompatRegistry.register(new BdFluidProvider());
        // 新协议（容器级推送）：BD 键值缓存接入
        RtsCompatRegistry.register(new BdStorageCacheProvider());
        RtsCompatRegistry.register(new BdFluidStorageCacheProvider());
        LOGGER.info("Beyond Dimensions storage/fluid providers registered");
    }

    /**
     * 新协议 StorageCacheProvider：识别 BdDirectItemHandler，创建 delta 订阅缓存。
     */
    private static final class BdStorageCacheProvider implements StorageCacheProvider {
        @Override public String providerId() { return "beyonddimensions"; }

        @Override
        public boolean canHandle(net.neoforged.neoforge.items.IItemHandler handler) {
            return handler instanceof BdDirectItemHandler;
        }

        @Override
        public StorageCache createCache(ServerPlayer player, net.neoforged.neoforge.items.IItemHandler handler) {
            if (!(handler instanceof BdDirectItemHandler bd)) return null;
            UnifiedStorage storage = bd.getStorage();
            if (storage == null) return null;
            return new BdHandlerCache(player, storage);
        }

        @Override
        public void releaseCache(StorageCache cache) {
            cache.release();
        }
    }

    private static final class BdStorageProvider implements RtsStorageNetworkProvider {
        @Override public String getModId() { return "beyonddimensions"; }
        @Override public boolean isAvailable() { return true; }

        @Override @Nullable
        public IItemHandler createItemHandler(ServerPlayer player, BlockPos pos) {
            if (player == null || player.getServer() == null) return null;
            DimensionsNet net = DimensionsNet.getPrimaryNetFromPlayer(player);
            if (net == null) return null;
            return new BdDirectItemHandler(net.getUnifiedStorage());
        }

        @Override
        public void releaseItemHandler(IItemHandler handler) {
            if (handler instanceof BdDirectItemHandler bd) bd.release();
        }

        @Override
        public boolean isNetworkNode(ServerPlayer player, BlockPos pos) {
            return hasPrimaryNetwork(player);
        }

        @Override @Nullable
        public String getNetworkDisplayName(ServerPlayer player) {
            if (player == null || player.getServer() == null) return "Beyond Dimensions Network";
            DimensionsNet net = DimensionsNet.getPrimaryNetFromPlayer(player);
            if (net == null) return "Beyond Dimensions Network";
            try {
                String name = net.getCustomName();
                return (name != null && !name.isEmpty()) ? name : "Beyond Dimensions Network";
            } catch (NoSuchMethodError e) {
                return "Beyond Dimensions Network";
            }
        }

        public static boolean hasPrimaryNetwork(ServerPlayer player) {
            if (player == null || player.getServer() == null) return false;
            return DimensionsNet.getPrimaryNetFromPlayer(player) != null;
        }
    }

    private static final class BdFluidProvider implements RtsFluidNetworkProvider {
        @Override public String getModId() { return "beyonddimensions"; }
        @Override public boolean isAvailable() { return true; }

        @Override @Nullable
        public IFluidHandler createFluidHandler(ServerPlayer player) {
            if (player == null || player.getServer() == null) return null;
            DimensionsNet net = DimensionsNet.getPrimaryNetFromPlayer(player);
            if (net == null) return null;
            return new BdFluidHandler(net.getUnifiedStorage());
        }

        @Override
        public List<FluidStack> collectFluids(ServerPlayer player, @Nullable BlockPos pos, @Nullable BlockEntity blockEntity) {
            return List.of();
        }
    }

    /**
     * 新协议 FluidStorageCacheProvider：识别本 addon 的 {@link BdFluidHandler}，
     * 创建 delta 订阅流体缓存（非必要不扫描）。
     */
    private static final class BdFluidStorageCacheProvider implements FluidStorageCacheProvider {
        @Override public String providerId() { return "beyonddimensions"; }

        @Override
        public boolean canHandle(net.neoforged.neoforge.fluids.capability.IFluidHandler handler) {
            return handler instanceof BdFluidHandler;
        }

        @Override
        public StorageCache createCache(ServerPlayer player, net.neoforged.neoforge.fluids.capability.IFluidHandler handler) {
            if (!(handler instanceof BdFluidHandler bd)) return null;
            UnifiedStorage storage = bd.getStorage();
            if (storage == null) return null;
            return new BdFluidHandlerCache(player, storage);
        }

        @Override
        public void releaseCache(StorageCache cache) {
            cache.release();
        }
    }

    /**
     * 暴露底层 {@link UnifiedStorage} 的流体 handler 包装（基类字段私有，
     * 通过子类携带引用供新协议缓存订阅 delta）。
     */
    private static final class BdFluidHandler extends FluidUnifiedStorageHandler {
        private final UnifiedStorage storage;

        BdFluidHandler(UnifiedStorage storage) {
            super(storage);
            this.storage = storage;
        }

        UnifiedStorage getStorage() {
            return storage;
        }
    }

    private static final class BdDirectItemHandler
            implements IItemHandler, ReportedCountItemHandler, DirectExtractHandler, AnySlotInsertItemHandler {

        private final UnifiedStorage storage;
        private final Map<Item, ItemStackKey> itemToKey = new HashMap<>();
        private final Map<ItemStackKey, Integer> keyToSlot = new HashMap<>();
        private final List<ItemStackKey> keys = new ArrayList<>();
        private final List<ItemStack> displayStacks = new ArrayList<>();
        private final List<Long> counts = new ArrayList<>();

        /** BD 订阅句柄（弱引用订阅，本类须被外部强引用）。 */
        private AutoCloseable deltaSub;
        private AutoCloseable anySub;

        /** 变更通知集合（任意线程写入，读取路径消费后清空）。 */
        private final Set<ItemStackKey> changedKeys = ConcurrentHashMap.newKeySet();

        private volatile boolean fullRebuildNeeded;

        BdDirectItemHandler(UnifiedStorage storage) {
            this.storage = storage;
            // 订阅 BD 变更：delta 只作通知，值在读取时现读（与 BD 自身模式一致），
            // 避免每次 insert/extract 后全量 rebuildCache() 遍历整个网络
            this.deltaSub = storage.subscribeDeltaWeak(this, (owner, key, size, isInsert) -> {
                if (key instanceof ItemStackKey itemKey) this.changedKeys.add(itemKey);
            });
            this.anySub = storage.subscribeAnyWeak(this, self -> this.fullRebuildNeeded = true);
            rebuildCache();
        }

        private void rebuildCache() {
            itemToKey.clear();
            keyToSlot.clear();
            keys.clear();
            displayStacks.clear();
            counts.clear();
            var bucket = storage.<AbstractUnorderedStackHandler.TypeBucket>getBucket(ItemStackKey.ID);
            if (bucket.isEmpty()) return;
            var tb = bucket.get();
            for (int i = 0; i < tb.size(); i++) {
                if (!(tb.get(i) instanceof ItemStackKey key)) continue;
                KeyAmount entry = storage.getStackByKey(key);
                long amount = entry.amount();
                if (amount <= 0L) continue;
                if (!(storage.getOutStackByKey(key) instanceof ItemStack itemStack) || itemStack.isEmpty()) continue;
                itemToKey.put(itemStack.getItem(), key);
                keyToSlot.put(key, keys.size());
                keys.add(key);
                displayStacks.add(itemStack.copyWithCount(1));
                counts.add(amount);
            }
        }

        /**
         * 读取路径前置：应用订阅到的待处理变更（现读绝对值，coalesce）。
         * 结构性变更（any 兜底）→ 全量重建；普通变更 → 逐 key 更新槽位视图。
         */
        private void applyPendingChanges() {
            if (this.fullRebuildNeeded) {
                this.fullRebuildNeeded = false;
                this.changedKeys.clear();
                rebuildCache();
                return;
            }
            if (this.changedKeys.isEmpty()) return;
            for (ItemStackKey key : this.changedKeys) {
                KeyAmount ka = safeGetStackByKey(key);
                long amount = ka == null ? 0L : ka.amount();
                Integer idx = this.keyToSlot.get(key);
                if (idx != null && idx >= 0 && idx < this.keys.size()) {
                    if (amount <= 0L) {
                        removeSlot(idx);
                    } else {
                        this.counts.set(idx, amount);
                        ItemStack out = readOutStack(key);
                        if (out != null && !out.isEmpty()) {
                            this.displayStacks.set(idx, out.copyWithCount(1));
                        }
                    }
                } else if (amount > 0L) {
                    ItemStack out = readOutStack(key);
                    if (out != null && !out.isEmpty()) {
                        this.itemToKey.put(out.getItem(), key);
                        this.keyToSlot.put(key, this.keys.size());
                        this.keys.add(key);
                        this.displayStacks.add(out.copyWithCount(1));
                        this.counts.add(amount);
                    }
                }
            }
            this.changedKeys.clear();
        }

        private void removeSlot(int idx) {
            ItemStackKey removed = this.keys.remove(idx);
            this.displayStacks.remove(idx);
            this.counts.remove(idx);
            if (removed != null) {
                this.keyToSlot.remove(removed);
                this.itemToKey.entrySet().removeIf(e -> e.getValue() == removed);
            }
            // 后续索引位移：重建 keyToSlot 映射
            for (int i = 0; i < this.keys.size(); i++) {
                this.keyToSlot.put(this.keys.get(i), i);
            }
        }

        @Override public int getSlots() {
            applyPendingChanges();
            return keys.size();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            applyPendingChanges();
            if (slot < 0 || slot >= keys.size()) return ItemStack.EMPTY;
            long amount = counts.get(slot);
            if (amount <= 0L) return ItemStack.EMPTY;
            ItemStack result = displayStacks.get(slot).copy();
            result.setCount((int) Math.min(Integer.MAX_VALUE, amount));
            return result;
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
            ItemStackKey key = new ItemStackKey(stack);
            KeyAmount remainder = storage.insert(key, stack.getCount(), simulate);
            if (!simulate) this.changedKeys.add(key);
            return remainder.isEmpty() ? ItemStack.EMPTY :
                    remainder.toStack() instanceof ItemStack result ? result : stack.copy();
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            applyPendingChanges();
            if (slot < 0 || slot >= keys.size() || amount <= 0) return ItemStack.EMPTY;
            ItemStackKey key = keys.get(slot);
            if (key == null) return ItemStack.EMPTY;
            KeyAmount extracted = storage.extract(key, amount, simulate, false);
            if (!simulate) this.changedKeys.add(key);
            return extracted.isEmpty() ? ItemStack.EMPTY :
                    extracted.toStack() instanceof ItemStack result ? result : ItemStack.EMPTY;
        }

        @Override
        public ItemStack tryExtractItem(Item target, int amount, boolean simulate) {
            applyPendingChanges();
            if (target == null || amount <= 0) return ItemStack.EMPTY;
            ItemStackKey key = itemToKey.get(target);
            if (key == null) return ItemStack.EMPTY;
            KeyAmount result = storage.extract(key, amount, simulate, false);
            if (!simulate) this.changedKeys.add(key);
            return result.isEmpty() ? ItemStack.EMPTY :
                    result.toStack() instanceof ItemStack stack ? stack : ItemStack.EMPTY;
        }

        @Override
        public ItemStack insertItemAnywhere(ItemStack stack, boolean simulate) {
            return insertItem(0, stack, simulate);
        }

        @Override
        public long getReportedCount(int slot) {
            applyPendingChanges();
            return (slot >= 0 && slot < counts.size()) ? Math.max(0L, counts.get(slot)) : 0L;
        }

        void release() {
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
            itemToKey.clear();
            keyToSlot.clear();
            keys.clear();
            displayStacks.clear();
            counts.clear();
        }

        @Override public int getSlotLimit(int slot) { return 64; }
        @Override public boolean isItemValid(int slot, ItemStack stack) { return true; }

        /** 供新协议缓存访问底层网络存储。 */
        UnifiedStorage getStorage() {
            return storage;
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
    }
}
