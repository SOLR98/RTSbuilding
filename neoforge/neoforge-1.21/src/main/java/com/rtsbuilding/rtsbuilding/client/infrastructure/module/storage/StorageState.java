package com.rtsbuilding.rtsbuilding.client.infrastructure.module.storage;

import com.rtsbuilding.rtsbuilding.client.domain.state.FluidEntry;
import com.rtsbuilding.rtsbuilding.client.domain.state.LinkedStorageEntry;
import com.rtsbuilding.rtsbuilding.client.domain.state.RecentEntry;
import com.rtsbuilding.rtsbuilding.client.network.RtsClientPacketGateway;
import com.rtsbuilding.rtsbuilding.client.storage.ClientStorageRepository;
import com.rtsbuilding.rtsbuilding.client.storage.RtsPageSharedHelpersClient;
import com.rtsbuilding.rtsbuilding.network.craft.S2CRtsCraftFeedbackPayload;
import com.rtsbuilding.rtsbuilding.network.craft.S2CRtsCraftablesPayload;
import com.rtsbuilding.rtsbuilding.network.storage.S2CRtsStorageDirtyPayload;
import com.rtsbuilding.rtsbuilding.network.storage.S2CRtsStoragePagePayload;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;
import net.neoforged.neoforge.fluids.FluidUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class StorageState {

    
    
    

    private boolean storageCollapsed;
    private boolean storageLinked;
    private boolean bdNetworkEnabled = true;
    private String linkedStorageName = "No Storage";
    private final List<BlockPos> linkedPositions = new ArrayList<>();
    
    private final List<LinkedStorageEntry> linkedStorageEntries = new ArrayList<>();
    
    private final List<String> linkedDisplayNames = new ArrayList<>();
    
    private final List<String> linkedIconItemIds = new ArrayList<>();
    
    private final List<Integer> linkedPriorities = new ArrayList<>();
    private int storagePage, storagePageSize = 100000, storageTotalPages = 1, storageTotalEntries;
    private int storageRevision;
    
    private int pageRequestCount;
    private String storageSearch = "", storageCategory = "all";
    private int storageSort;
    private boolean storageSortAscending;
    private final List<String> storageCategories = new ArrayList<>();
    private final List<Object> storageEntries = new ArrayList<>();
    private final Map<String, Long> totalCounts = new HashMap<>();
    private final List<Object> fluidEntries = new ArrayList<>();
    private final List<Object> recentEntries = new ArrayList<>();
    private boolean scanRunning;
    private long scanStartedMs, scanVisibleUntilMs;
    private boolean viewDirty;
    private long viewDirtySinceMs;

    /** 失效容器位置（区块加载但能力暂时失败）——链接列表警示用。 */
    private final Set<BlockPos> invalidLinkedPositions = new HashSet<>();

    /** 新协议仓库模式标记：repository 数据可用后启用（条目本地查询，零网络）。 */
    private boolean repositoryMode;

    
    
    

    private String craftablesSearch = "";
    private boolean craftablesShowUnavailable;
    private final List<Object> craftableEntries = new ArrayList<>();
    private int craftablesRevision;
    private boolean craftablesHasMore;

    
    
    

    private boolean funnelEnabled;
    private final List<Object> funnelBuffer = new ArrayList<>();

    
    
    

    static final int QUICK_SLOT_COUNT = 27;
    static final int GUI_BINDING_COUNT = 8;
    private final String[] quickSlotIds = new String[QUICK_SLOT_COUNT];
    private final ItemStack[] quickSlotPreviews = new ItemStack[QUICK_SLOT_COUNT];
    private final String[] guiBindingLabels = new String[GUI_BINDING_COUNT];
    private final String[] guiBindingIds = new String[GUI_BINDING_COUNT];
    private final ItemStack[] guiBindingPreviews = new ItemStack[GUI_BINDING_COUNT];

    
    
    

    private static final long AUTO_REFRESH_MS = 30_000L;
    
    private static final long SCAN_TIMEOUT_MS = 10_000L;
    private boolean autoRefreshEnabled;

    StorageState() {
        for (int i = 0; i < QUICK_SLOT_COUNT; i++) {
            quickSlotIds[i] = "";
            quickSlotPreviews[i] = ItemStack.EMPTY;
        }
        for (int i = 0; i < GUI_BINDING_COUNT; i++) {
            guiBindingLabels[i] = "";
            guiBindingIds[i] = "";
            guiBindingPreviews[i] = ItemStack.EMPTY;
        }
        storageCategories.add("all");
    }

    
    
    

    void requestStoragePage(int page) {
        if (this.repositoryMode) {
            // 新协议：本地查询（零网络）
            refreshFromRepository(page);
            return;
        }
        this.scanRunning = true;
        this.scanStartedMs = System.currentTimeMillis();
        this.pageRequestCount++;
        RtsClientPacketGateway.sendRequestStoragePage(page, storageSearch, storageCategory,
                com.rtsbuilding.rtsbuilding.network.storage.RtsStorageSort.byId(storageSort), storageSortAscending, storagePageSize);
    }

    void applyStoragePage(S2CRtsStoragePagePayload payload) {
        // 旧页面链路已废弃（服务端不再发送）：收到的任何旧页面数据一律忽略，
        // 条目/链接均由新协议仓库驱动（重定向到 repository）
        this.scanRunning = false;
        this.scanVisibleUntilMs = System.currentTimeMillis() + 450L;
        this.viewDirty = false;
        this.repositoryMode = true;
        refreshFromRepository(this.storagePage);
    }

    /**
     * 仅应用旧页面的非条目区段（链接/流体/最近条目）。
     */
    private void applyPayloadNonEntries(S2CRtsStoragePagePayload payload) {
        this.linkedPositions.clear();
        this.linkedStorageEntries.clear();
        this.linkedDisplayNames.clear();
        this.linkedIconItemIds.clear();
        this.linkedPriorities.clear();
        int linkedSize = Math.min(payload.linkedPositions().size(), payload.linkedWorldAvailable().size());
        for (int i = 0; i < linkedSize; i++) {
            Long packed = payload.linkedPositions().get(i);
            if (packed == null) continue;
            BlockPos pos = BlockPos.of(packed);
            this.linkedPositions.add(pos);
            byte mode = i < payload.linkedModes().size() ? payload.linkedModes().get(i) : 0;
            boolean available = i < payload.linkedWorldAvailable().size()
                    ? Boolean.TRUE.equals(payload.linkedWorldAvailable().get(i)) : false;
            this.linkedStorageEntries.add(new LinkedStorageEntry(pos, mode, available));
            String name = i < payload.linkedNames().size() ? payload.linkedNames().get(i) : "";
            this.linkedDisplayNames.add(name.isBlank() ? pos.toShortString() : name);
            this.linkedIconItemIds.add(i < payload.linkedIconItemIds().size()
                    ? (payload.linkedIconItemIds().get(i) == null ? "" : payload.linkedIconItemIds().get(i)) : "");
            this.linkedPriorities.add(i < payload.linkedPriorities().size()
                    ? (payload.linkedPriorities().get(i) == null ? 0 : payload.linkedPriorities().get(i)) : 0);
        }

        this.fluidEntries.clear();
        int fluidSize = Math.min(payload.fluidIds().size(),
                Math.min(payload.fluidAmounts().size(),
                        Math.min(payload.fluidCapacities().size(), payload.fluidModes().size())));
        for (int i = 0; i < fluidSize; i++) {
            String fluidId = payload.fluidIds().get(i);
            ResourceLocation id = ResourceLocation.tryParse(fluidId);
            if (id == null || !BuiltInRegistries.FLUID.containsKey(id)) continue;
            Fluid fluid = BuiltInRegistries.FLUID.get(id);
            FluidStack fluidStack = new FluidStack(fluid, FluidType.BUCKET_VOLUME);
            ItemStack preview = FluidUtil.getFilledBucket(fluidStack);
            String label = fluid.getFluidType().getDescription(fluidStack).getString();
            byte mode = i < payload.fluidModes().size() ? payload.fluidModes().get(i) : 0;
            this.fluidEntries.add(new FluidEntry(
                    fluidId, label,
                    payload.fluidAmounts().get(i),
                    payload.fluidCapacities().get(i),
                    id.getNamespace(), id.getPath(), preview, mode));
        }

        this.recentEntries.clear();
        int recentSize = Math.min(payload.recentIds().size(),
                Math.min(payload.recentAmounts().size(), payload.recentKinds().size()));
        recentSize = Math.min(recentSize, 16);
        for (int i = 0; i < recentSize; i++) {
            String recentId = payload.recentIds().get(i);
            if (recentId == null || recentId.isBlank()) continue;
            ResourceLocation rl = ResourceLocation.tryParse(recentId);
            if (rl == null) continue;
            ItemStack preview = ItemStack.EMPTY;
            if (BuiltInRegistries.ITEM.containsKey(rl)) {
                preview = new ItemStack(BuiltInRegistries.ITEM.get(rl), 1);
            } else if (BuiltInRegistries.FLUID.containsKey(rl)) {
                var fluid = BuiltInRegistries.FLUID.get(rl);
                var fluidStack = new FluidStack(fluid, net.neoforged.neoforge.fluids.FluidType.BUCKET_VOLUME);
                preview = net.neoforged.neoforge.fluids.FluidUtil.getFilledBucket(fluidStack);
            }
            this.recentEntries.add(new RecentEntry(
                    recentId,
                    payload.recentAmounts().get(i),
                    i < payload.recentCapacities().size() ? payload.recentCapacities().get(i) : 0,
                    payload.recentKinds().get(i),
                    preview));
        }
    }

    /**
     * 从新协议仓库刷新条目（本地查询，保持 itemId 聚合行显示形态）。
     */
    void refreshFromRepository() {
        refreshFromRepository(this.storagePage);
    }

    void refreshFromRepository(int page) {
        ClientStorageRepository repo = ClientStorageRepository.INSTANCE;
        if (repo.dataVersion() <= 0) return;
        this.repositoryMode = true;

        // 链接信息：从仓库 linkedInfo 区段构建（旧页面已废弃）
        this.linkedPositions.clear();
        this.linkedStorageEntries.clear();
        this.linkedDisplayNames.clear();
        this.linkedIconItemIds.clear();
        this.linkedPriorities.clear();
        for (var e : repo.linkedInfo()) {
            BlockPos pos = BlockPos.of(e.posPacked());
            this.linkedPositions.add(pos);
            this.linkedStorageEntries.add(new LinkedStorageEntry(pos, e.mode(), e.worldAvailable()));
            this.linkedDisplayNames.add(e.name() == null || e.name().isBlank() ? pos.toShortString() : e.name());
            this.linkedIconItemIds.add(e.iconItemId() == null ? "" : e.iconItemId());
            this.linkedPriorities.add(e.priority());
        }
        this.invalidLinkedPositions.clear();
        this.invalidLinkedPositions.addAll(repo.invalidLinkedPositions());

        // 本地聚合查询（itemId 粒度；分类暂不过滤，保持 "all"）
        var queryEngine = repo.queryEngine();
        String search = this.storageSearch;
        java.util.function.Predicate<String> categoryFilter = null;
        List<com.rtsbuilding.rtsbuilding.client.storage.RtsClientStorageQueryEngine.AggregatedEntry> rows =
                queryEngine.queryAggregated(search, categoryFilter,
                        com.rtsbuilding.rtsbuilding.network.storage.RtsStorageSort.byId(storageSort),
                        this.storageSortAscending, page * Math.max(1, this.storagePageSize), this.storagePageSize);

        this.storageEntries.clear();
        this.totalCounts.clear();
        for (var row : rows) {
            this.storageEntries.add(new com.rtsbuilding.rtsbuilding.client.domain.state.StorageEntry(
                    row.prototype().copy(), row.itemId(), row.count(),
                    row.namespace(), row.path(), (byte) 0));
        }

        // 流体行（fluidId 聚合行，mode 统一双向 —— 与物品行现状一致）
        this.fluidEntries.clear();
        List<com.rtsbuilding.rtsbuilding.client.storage.RtsClientStorageQueryEngine.FluidRow> fluidRows =
                queryEngine.queryFluids(search,
                        com.rtsbuilding.rtsbuilding.network.storage.RtsStorageSort.byId(storageSort),
                        this.storageSortAscending, page * Math.max(1, this.storagePageSize), this.storagePageSize);
        for (var row : fluidRows) {
            this.fluidEntries.add(new FluidEntry(
                    row.fluidId(), row.label(), row.amount(), row.capacity(),
                    row.namespace(), row.path(), row.preview(), FluidEntry.MODE_BIDIRECTIONAL));
        }

        // 最近条目（客户端推导自容器 delta 的变更 id）
        this.recentEntries.clear();
        for (String id : repo.recentIds()) {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            ItemStack preview = ItemStack.EMPTY;
            if (rl != null && BuiltInRegistries.ITEM.containsKey(rl)) {
                preview = new ItemStack(BuiltInRegistries.ITEM.get(rl), 1);
            } else if (rl != null && BuiltInRegistries.FLUID.containsKey(rl)) {
                var fluid = BuiltInRegistries.FLUID.get(rl);
                var fluidStack = new FluidStack(fluid, FluidType.BUCKET_VOLUME);
                preview = FluidUtil.getFilledBucket(fluidStack);
            }
            this.recentEntries.add(new RecentEntry(id, 0L, 0L, (byte) 0, preview));
        }

        int total = queryEngine.countAggregated(search, categoryFilter);
        this.storageTotalEntries = total;
        int pageSize = Math.max(1, this.storagePageSize);
        this.storageTotalPages = Math.max(1, (int) Math.ceil((double) total / pageSize));
        this.storagePage = Math.min(page, Math.max(0, this.storageTotalPages - 1));
        this.storageLinked = !repo.linkedInfo().isEmpty() || !this.linkedPositions.isEmpty();
        this.storageRevision++;

        // 分类基础版：namespace 列表（"all" + 各 mod 命名空间）
        this.storageCategories.clear();
        this.storageCategories.add(RtsPageSharedHelpersClient.CATEGORY_ALL);
        for (String itemId : repo.aggregatedItems().keySet()) {
            int colon = itemId.indexOf(':');
            String ns = colon > 0 ? itemId.substring(0, colon) : itemId;
            String encoded = RtsPageSharedHelpersClient.encodeModCategory(ns);
            if (!this.storageCategories.contains(encoded)) this.storageCategories.add(encoded);
        }
    }

    private void applyPayloadEntries(S2CRtsStoragePagePayload payload) {
        
        this.storageEntries.clear();
        this.totalCounts.clear();
        this.fluidEntries.clear();
        this.recentEntries.clear();

        
        this.linkedPositions.clear();
        this.linkedStorageEntries.clear();
        this.linkedDisplayNames.clear();
        this.linkedIconItemIds.clear();
        this.linkedPriorities.clear();
        int linkedSize = Math.min(payload.linkedPositions().size(), payload.linkedWorldAvailable().size());
        for (int i = 0; i < linkedSize; i++) {
            Long packed = payload.linkedPositions().get(i);
            if (packed == null) continue;
            BlockPos pos = BlockPos.of(packed);
            this.linkedPositions.add(pos);
            byte mode = i < payload.linkedModes().size() ? payload.linkedModes().get(i) : 0;
            boolean available = i < payload.linkedWorldAvailable().size()
                    ? Boolean.TRUE.equals(payload.linkedWorldAvailable().get(i)) : false;
            this.linkedStorageEntries.add(new LinkedStorageEntry(pos, mode, available));
            String name = i < payload.linkedNames().size() ? payload.linkedNames().get(i) : "";
            this.linkedDisplayNames.add(name.isBlank() ? pos.toShortString() : name);
            this.linkedIconItemIds.add(i < payload.linkedIconItemIds().size()
                    ? (payload.linkedIconItemIds().get(i) == null ? "" : payload.linkedIconItemIds().get(i)) : "");
            this.linkedPriorities.add(i < payload.linkedPriorities().size()
                    ? (payload.linkedPriorities().get(i) == null ? 0 : payload.linkedPriorities().get(i)) : 0);
        }

        int size = Math.min(payload.itemStacks().size(), payload.counts().size());
        for (int i = 0; i < size; i++) {
            ItemStack stack = payload.itemStacks().get(i);
            if (stack == null || stack.isEmpty()) continue;
            ItemStack preview = stack.copy();
            preview.setCount(1);
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(preview.getItem());
            if (id == null) continue;
            byte mode = i < payload.itemModes().size() ? payload.itemModes().get(i) : 0;
            this.storageEntries.add(new com.rtsbuilding.rtsbuilding.client.domain.state.StorageEntry(
                    preview, id.toString(), payload.counts().get(i), id.getNamespace(), id.getPath(),
                    mode));
        }

        
        int fluidSize = Math.min(payload.fluidIds().size(),
                Math.min(payload.fluidAmounts().size(),
                        Math.min(payload.fluidCapacities().size(), payload.fluidModes().size())));
        for (int i = 0; i < fluidSize; i++) {
            String fluidId = payload.fluidIds().get(i);
            ResourceLocation id = ResourceLocation.tryParse(fluidId);
            if (id == null || !BuiltInRegistries.FLUID.containsKey(id)) continue;
            Fluid fluid = BuiltInRegistries.FLUID.get(id);
            FluidStack fluidStack = new FluidStack(fluid, FluidType.BUCKET_VOLUME);
            ItemStack preview = FluidUtil.getFilledBucket(fluidStack);
            String label = fluid.getFluidType().getDescription(fluidStack).getString();
            byte mode = i < payload.fluidModes().size() ? payload.fluidModes().get(i) : 0;
            this.fluidEntries.add(new FluidEntry(
                    fluidId, label,
                    payload.fluidAmounts().get(i),
                    payload.fluidCapacities().get(i),
                    id.getNamespace(), id.getPath(), preview, mode));
        }

        
        int recentSize = Math.min(payload.recentIds().size(),
                Math.min(payload.recentAmounts().size(), payload.recentKinds().size()));
        recentSize = Math.min(recentSize, 16);
        for (int i = 0; i < recentSize; i++) {
            String recentId = payload.recentIds().get(i);
            if (recentId == null || recentId.isBlank()) continue;
            ResourceLocation rl = ResourceLocation.tryParse(recentId);
            if (rl == null) continue;
            ItemStack preview = ItemStack.EMPTY;
            if (BuiltInRegistries.ITEM.containsKey(rl)) {
                preview = new ItemStack(BuiltInRegistries.ITEM.get(rl), 1);
            } else if (BuiltInRegistries.FLUID.containsKey(rl)) {
                var fluid = BuiltInRegistries.FLUID.get(rl);
                var fluidStack = new FluidStack(fluid, net.neoforged.neoforge.fluids.FluidType.BUCKET_VOLUME);
                preview = net.neoforged.neoforge.fluids.FluidUtil.getFilledBucket(fluidStack);
            }
            this.recentEntries.add(new RecentEntry(
                    recentId,
                    payload.recentAmounts().get(i),
                    i < payload.recentCapacities().size() ? payload.recentCapacities().get(i) : 0,
                    payload.recentKinds().get(i),
                    preview));
        }
    }

    
    
    

    void requestCraftables() {
        this.craftablesSearch = this.craftablesSearch.trim();
        this.craftableEntries.clear();
        if (this.craftablesSearch.isBlank()) return;
        RtsClientPacketGateway.sendRequestCraftables(this.craftablesSearch, this.craftablesShowUnavailable, 0, 12);
    }

    void applyCraftables(S2CRtsCraftablesPayload payload) {
        String search = payload.search() == null ? "" : payload.search().trim();
        if (!this.craftablesSearch.equals(search)) return;
        if (payload.offset() == 0) this.craftableEntries.clear();
        this.craftablesHasMore = payload.hasMore();
        this.craftablesRevision++;
    }

    void applyCraftFeedback(S2CRtsCraftFeedbackPayload payload) {
        
    }

    void applyStorageDirty(S2CRtsStorageDirtyPayload payload) {
        // 旧链路脏标记已废弃：忽略
    }

    
    
    

    void tickAutoRefresh(long now) {
        // 旧链路脏轮询已废弃：数据由容器级 delta 推送驱动
        if (this.scanRunning && now - this.scanStartedMs > SCAN_TIMEOUT_MS) {
            this.scanRunning = false;
        }
    }

    
    
    

    void clearSessionState() {
        this.storageEntries.clear();
        this.fluidEntries.clear();
        this.recentEntries.clear();
        this.linkedPositions.clear();
        this.linkedStorageEntries.clear();
        this.linkedDisplayNames.clear();
        this.linkedIconItemIds.clear();
        this.linkedPriorities.clear();
        this.storageLinked = false;
        this.storagePage = 0;
        this.storageTotalPages = 1;
        this.storageSearch = "";
        this.funnelEnabled = false;
        this.funnelBuffer.clear();
        this.craftableEntries.clear();
        this.scanRunning = false;
        this.viewDirty = false;
        this.repositoryMode = false;
        this.invalidLinkedPositions.clear();
        clearQuickSlots();
        clearGuiBindings();
    }

    private void clearQuickSlots() {
        for (int i = 0; i < QUICK_SLOT_COUNT; i++) {
            quickSlotIds[i] = "";
            quickSlotPreviews[i] = ItemStack.EMPTY;
        }
    }

    private void clearGuiBindings() {
        for (int i = 0; i < GUI_BINDING_COUNT; i++) {
            guiBindingLabels[i] = "";
            guiBindingIds[i] = "";
            guiBindingPreviews[i] = ItemStack.EMPTY;
        }
    }

    
    
    

    public boolean isStorageLinked() { return storageLinked; }
    public boolean isFunnelEnabled() { return funnelEnabled; }
    public boolean isStorageCollapsed() { return storageCollapsed; }
    public void toggleCollapsed() { this.storageCollapsed = !this.storageCollapsed; }
    public boolean hasAnyStorageContent() {
        return storageLinked || !linkedPositions.isEmpty() || !storageEntries.isEmpty() || !fluidEntries.isEmpty();
    }
    public int getRevision() { return storageRevision; }
    
    public int getPageRequestCount() { return pageRequestCount; }
    public List<Object> getStorageEntries() { return storageEntries; }
    public List<Object> getFluidEntries() { return fluidEntries; }
    public List<Object> getRecentEntries() { return recentEntries; }
    public List<RecentEntry> getRecentEntriesTyped() {
        List<RecentEntry> result = new ArrayList<>();
        for (Object obj : recentEntries) {
            if (obj instanceof RecentEntry re) result.add(re);
        }
        return result;
    }
    public List<Object> getFunnelBufferEntries() { return funnelBuffer; }
    public List<Object> getCraftableEntries() { return craftableEntries; }
    public List<String> getStorageCategories() { return storageCategories; }
    
    public List<LinkedStorageEntry> getLinkedStorageEntries() { return linkedStorageEntries; }
    
    public List<String> getLinkedDisplayNames() { return linkedDisplayNames; }
    
    public List<String> getLinkedIconItemIds() { return linkedIconItemIds; }
    
    public List<Integer> getLinkedPriorities() { return linkedPriorities; }

    /** 失效容器位置集合（链接列表警示用）。 */
    public Set<BlockPos> getInvalidLinkedPositions() { return invalidLinkedPositions; }
    public int getPage() { return storagePage; }
    public int getTotalPages() { return storageTotalPages; }
    public String getSearch() { return storageSearch; }
    public String getCategory() { return storageCategory; }
    public boolean isSortAscending() { return storageSortAscending; }

    
    
    

    public void setStorageSearch(String search) {
        this.storageSearch = search == null ? "" : search;
        if (this.repositoryMode) {
            // 新协议：本地查询（零网络）
            refreshFromRepository(0);
            return;
        }
        requestStoragePage(0);
    }

    public void setCraftablesSearch(String search) {
        this.craftablesSearch = search == null ? "" : search.trim();
        requestCraftables();
    }
}
