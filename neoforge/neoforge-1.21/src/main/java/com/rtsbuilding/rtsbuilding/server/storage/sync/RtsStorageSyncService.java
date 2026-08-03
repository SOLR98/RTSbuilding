package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.RtsSyncConfigBridge;
import com.rtsbuilding.rtsbuilding.api.compat.RtsCompatRegistry;
import com.rtsbuilding.rtsbuilding.api.storage.*;
import com.rtsbuilding.rtsbuilding.network.sync.S2CRtsOperationFeedbackPayload;
import com.rtsbuilding.rtsbuilding.network.sync.S2CRtsStorageSyncPayload;
import com.rtsbuilding.rtsbuilding.server.RtsServer;
import com.rtsbuilding.rtsbuilding.server.camera.RtsCameraManager;
import com.rtsbuilding.rtsbuilding.server.service.resolver.RtsLinkedHandlerResolutionService;
import com.rtsbuilding.rtsbuilding.server.storage.model.LinkedHandler;
import com.rtsbuilding.rtsbuilding.server.storage.model.LinkedFluidHandler;
import com.rtsbuilding.rtsbuilding.server.storage.model.LinkedStorageRef;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 容器级存储同步服务 —— 新推送管线（后台化 + 容器级共享检测）。
 *
 * <p>职责划分：
 * <ul>
 *   <li><b>主线程（tick）</b>：容器 handler 读取与 diff（每容器一次，共享检测）、
 *       共享 {@link ContainerSyncState} 日志 append、区段缓存重建（仅标记时）、
 *       全量快照构建（读 handler）并入队</li>
 *   <li><b>后台线程（{@link SyncBackgroundWorker}）</b>：按玩家窗口提取变更、
 *       构建/序列化/分包/发送、消费指针推进、全量任务发送（限速）</li>
 * </ul>
 *
 * <p>容器级共享检测：全局 {@code sharedCaches} 每容器一个检测实例（首个绑定玩家
 * 创建），一次检测 append 一次 —— 多玩家绑定时消除 ×N 重复检测/订阅/日志膨胀。
 */
public final class RtsStorageSyncService {

    private static final Logger LOG = LoggerFactory.getLogger("RtsSync");

    public static final RtsStorageSyncService INSTANCE = new RtsStorageSyncService();

    /** soft stop 降频维护间隔（tick）。 */
    private static final int SOFT_STOP_TICK_INTERVAL = 60;

    /** 连续空闲多少次后开始降频。 */
    private static final int IDLE_THRESHOLD = 40;

    /** 兼容旧调用方的默认分包阈值（实际以 SyncConfig 为准）。 */
    public static final int DEFAULT_MTU_THRESHOLD = 16_384;

    /** 共享容器 → 共享检测缓存（每容器一个实例，多玩家共享）。 */
    private final Map<ContainerKey, StorageCache> sharedCaches = new ConcurrentHashMap<>();

    /** 共享容器 → 同步状态（多播的权威来源）。 */
    private final Map<ContainerKey, ContainerSyncState> containerStates = new ConcurrentHashMap<>();

    /** 每玩家同步会话。 */
    private final Map<UUID, PlayerSyncSession> players = new ConcurrentHashMap<>();

    /** 全量快照构建复用缓存：key → (revision, builtAtMs, entries)。 */
    private final Map<ContainerKey, FullSnapshotCache> snapshotReuse = new ConcurrentHashMap<>();

    /** 全量后台任务队列（主线程入队、后台消费）。 */
    private final Queue<FullSyncJob> fullSyncQueue = new ConcurrentLinkedQueue<>();

    /** 后台线程。 */
    private final SyncBackgroundWorker worker = new SyncBackgroundWorker(this);

    /** 全局扫描闸门（自适应：有变更每 tick，空闲逐步放宽至配置上限）。 */
    private volatile int scanInterval = 1;
    private volatile long lastGlobalScanTick = 0L;
    private int consecutiveIdle;

    private RtsStorageSyncService() {
    }

    /** 服务端启动挂载（ServerTickOrchestrator）。 */
    public void start() {
        this.worker.start();
    }

    /** 服务端停止挂载（ServerStoppedEvent）。 */
    public void stop() {
        this.worker.stop();
    }

    // ======================================================================
    //  注册（由 REQUEST_PAGE 触发）
    // ======================================================================

    public void onPageRequested(ServerPlayer player) {
        if (player == null) return;
        RtsStorageSession session = RtsServer.get().session().getIfPresent(player);
        if (session == null) return;

        List<LinkedHandler> handlers = RtsLinkedHandlerResolutionService.resolveLinkedHandlers(player, session);
        List<LinkedFluidHandler> fluidHandlers = RtsLinkedHandlerResolutionService.resolveLinkedFluidHandlers(player, session);
        UUID uuid = player.getUUID();
        PlayerSyncSession ps = this.players.get(uuid);
        if (ps != null && !ps.cacheKeys.isEmpty()) {
            // 已注册：容器集合相同 → 仅恢复活跃；变化 → 重注册 + 全量
            Set<ContainerKey> existing = ps.cacheKeys;
            Set<ContainerKey> expected = expectedKeys(handlers, fluidHandlers, session, player);
            if (existing.equals(expected)) {
                ps.playerRef = player;
                ps.active = true;
                ps.softStoppedAt = 0L;
                ps.pendingChanged.addAll(ps.cacheKeys); // 后台按窗口续接（有变更才推）
                return;
            }
        }
        registerPlayer(player, handlers, fluidHandlers, session);
        requestFullSync(player);
    }

    /** 玩家应有的容器集合：物品 + 流体 + 内部缓冲虚拟容器。 */
    private static Set<ContainerKey> expectedKeys(List<LinkedHandler> handlers,
                                                  List<LinkedFluidHandler> fluidHandlers,
                                                  RtsStorageSession session, ServerPlayer player) {
        Set<ContainerKey> expected = new LinkedHashSet<>();
        for (LinkedHandler lh : handlers) {
            expected.add(toContainerKey(lh, session));
        }
        for (LinkedFluidHandler lfh : fluidHandlers) {
            expected.add(toFluidContainerKey(lfh, session));
        }
        expected.add(internalFluidKey(player));
        return expected;
    }

    private void registerPlayer(ServerPlayer player, List<LinkedHandler> handlers,
                                List<LinkedFluidHandler> fluidHandlers, RtsStorageSession session) {
        UUID uuid = player.getUUID();
        PlayerSyncSession ps = this.players.computeIfAbsent(uuid, k -> new PlayerSyncSession(k));
        ps.playerRef = player;

        // 重建该玩家的容器集合；检测缓存全局共享（每容器一个实例）
        Set<ContainerKey> nextKeys = new LinkedHashSet<>();
        for (LinkedHandler lh : handlers) {
            ContainerKey key = toContainerKey(lh, session);
            nextKeys.add(key);
            IItemHandler raw = rawHandler(lh);
            if (raw == null) continue;
            this.sharedCaches.computeIfAbsent(key, k -> createCache(player, raw));
        }
        for (LinkedFluidHandler lfh : fluidHandlers) {
            ContainerKey key = toFluidContainerKey(lfh, session);
            nextKeys.add(key);
            IFluidHandler raw = rawFluidHandler(lfh);
            if (raw == null) continue;
            this.sharedCaches.computeIfAbsent(key, k -> createFluidCache(player, raw));
        }
        ContainerKey internalFluid = internalFluidKey(player);
        nextKeys.add(internalFluid);
        this.sharedCaches.computeIfAbsent(internalFluid,
                k -> new InternalFluidBufferCache(player, session));

        // 释放不再绑定的共享缓存（无其他玩家引用时）
        Set<ContainerKey> removed = new HashSet<>(ps.cacheKeys);
        removed.removeAll(nextKeys);
        for (ContainerKey key : removed) {
            releaseSharedCache(key);
        }
        ps.cacheKeys.clear();
        ps.cacheKeys.addAll(nextKeys);

        // 播种：首次扫描，保证第一次全量能看到真实数据
        for (ContainerKey key : ps.cacheKeys) {
            StorageCache cache = this.sharedCaches.get(key);
            if (cache == null) continue;
            cache.update();
            this.containerStates.computeIfAbsent(key,
                    k -> new ContainerSyncState(RtsSyncConfigBridge.INSTANCE.changeLogWindow()));
        }

        // 多播索引
        ContainerPlayerIndex.reindex(player, new ArrayList<>(ps.cacheKeys));

        ps.active = true;
        ps.softStoppedAt = 0L;
        ps.released = false;
    }

    /** 释放共享检测缓存（引用计数：无任何玩家绑定 → 释放并移除）。 */
    private void releaseSharedCache(ContainerKey key) {
        boolean stillUsed = this.players.values().stream()
                .anyMatch(ps -> ps.cacheKeys.contains(key));
        if (stillUsed) return;
        StorageCache cache = this.sharedCaches.remove(key);
        if (cache != null) {
            try {
                cache.release();
            } catch (Exception ignored) {
            }
        }
        this.containerStates.remove(key);
        this.snapshotReuse.remove(key);
    }

    private static IItemHandler rawHandler(LinkedHandler lh) {
        IItemHandler h = lh.handler();
        if (h instanceof com.rtsbuilding.rtsbuilding.server.storage.view.LinkedItemHandlerView view) {
            return view.getRawHandler();
        }
        return h;
    }

    private static IFluidHandler rawFluidHandler(LinkedFluidHandler lfh) {
        IFluidHandler h = lfh.handler();
        if (h instanceof com.rtsbuilding.rtsbuilding.server.storage.view.LinkedFluidHandlerView view) {
            return view.getRawHandler();
        }
        return h;
    }

    private static StorageCache createCache(ServerPlayer player, IItemHandler handler) {
        for (var provider : RtsCompatRegistry.getStorageCacheProviders()) {
            try {
                if (provider.canHandle(handler)) {
                    StorageCache cache = provider.createCache(player, handler);
                    if (cache != null) return cache;
                }
            } catch (Exception e) {
                LOG.debug("StorageCacheProvider {} rejected handler: {}", provider.providerId(), e.getMessage());
            }
        }
        return new SlotStorageCache(player, handler);
    }

    /** 创建流体容器缓存：键值流体 provider 优先（delta 订阅），否则通用 tank 兜底。 */
    private static StorageCache createFluidCache(ServerPlayer player, IFluidHandler handler) {
        for (var provider : RtsCompatRegistry.getFluidStorageCacheProviders()) {
            try {
                if (provider.canHandle(handler)) {
                    StorageCache cache = provider.createCache(player, handler);
                    if (cache != null) return cache;
                }
            } catch (Exception e) {
                LOG.debug("FluidStorageCacheProvider {} rejected handler: {}", provider.providerId(), e.getMessage());
            }
        }
        return new FluidTankStorageCache(player, handler);
    }

    /** 将解析后的 handler 映射回稳定的容器 key。 */
    public static ContainerKey toContainerKey(LinkedHandler lh, RtsStorageSession session) {
        LinkedStorageRef ref = lh.ref();
        if (ref == null || ref.pos() == null) {
            return ContainerKey.virtual(ContainerKey.SOURCE_INTERNAL, Level.OVERWORLD);
        }
        if (ref.pos().equals(BlockPos.ZERO)) {
            return ContainerKey.virtual(ContainerKey.SOURCE_BEYOND_DIMENSIONS, ref.dimension());
        }
        UUID bpUuid = session != null ? session.linkedStorageInfo.getBackpackUuid(ref) : null;
        if (bpUuid != null) {
            return ContainerKey.backpack(ref.dimension(), ref.pos(), bpUuid);
        }
        return ContainerKey.vanilla(ref.dimension(), ref.pos());
    }

    /** 将流体 handler 映射回稳定的流体容器 key（与物品 key 靠 kind 区分）。 */
    public static ContainerKey toFluidContainerKey(LinkedFluidHandler lfh, RtsStorageSession session) {
        LinkedStorageRef ref = lfh.ref();
        if (ref == null || ref.pos() == null) {
            return ContainerKey.virtualFluid(ContainerKey.SOURCE_INTERNAL, Level.OVERWORLD);
        }
        if (ref.pos().equals(BlockPos.ZERO)) {
            return ContainerKey.virtualFluid(ContainerKey.SOURCE_BEYOND_DIMENSIONS, ref.dimension());
        }
        return ContainerKey.vanillaFluid(ref.dimension(), ref.pos());
    }

    /** 内部流体缓冲虚拟容器 key（按玩家当前维度，跨维度自动重注册）。 */
    private static ContainerKey internalFluidKey(ServerPlayer player) {
        return ContainerKey.virtualFluid(ContainerKey.SOURCE_INTERNAL_FLUID, player.level().dimension());
    }

    // ======================================================================
    //  Tick（状态机 + 全局共享检测 + 区段重建 + 唤醒后台）
    // ======================================================================

    public void tick(MinecraftServer server) {
        // ── 玩家状态机：active / soft stop / resume ──
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PlayerSyncSession ps = this.players.get(player.getUUID());
            if (ps == null || ps.released) continue;

            boolean cameraActive = RtsCameraManager.isActive(player);
            if (cameraActive && !ps.active) {
                resume(player, ps);
            } else if (!cameraActive && ps.active) {
                ps.active = false;
                ps.softStoppedAt = server.getTickCount();
                LOG.debug("RtsSync soft stop for {}", player.getName().getString());
            }
        }

        // ── 懒释放（soft stop 超时）──
        long idleReleaseTicks = (long) RtsSyncConfigBridge.INSTANCE.idleTimeoutSeconds() * 20L;
        for (var e : this.players.entrySet()) {
            PlayerSyncSession ps = e.getValue();
            if (ps.active || ps.released) continue;
            if (ps.softStoppedAt + idleReleaseTicks <= server.getTickCount()) {
                releasePlayer(server.getPlayerList().getPlayer(e.getKey()), ps);
            }
        }

        // ── 全局扫描闸门（自适应；配置最大间隔）──
        if (server.getTickCount() - this.lastGlobalScanTick < this.scanInterval) return;
        this.lastGlobalScanTick = server.getTickCount();

        boolean changed = scanAllContainers();
        if (changed) {
            this.scanInterval = 1;
            this.consecutiveIdle = 0;
        } else {
            this.consecutiveIdle++;
            if (this.consecutiveIdle > IDLE_THRESHOLD) {
                int max = Math.max(1, RtsSyncConfigBridge.INSTANCE.maxUpdateIntervalTicks());
                this.scanInterval = Math.min(max, this.scanInterval + 1);
            }
        }

        // ── 区段缓存重建（仅标记置位）──
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            PlayerSyncSession ps = this.players.get(player.getUUID());
            if (ps == null || ps.released) continue;
            RtsStorageSession session = RtsServer.get().session().getIfPresent(player);
            if (session == null) continue;
            if (ps.collector.hasSectionChanges() && ps.active) {
                ps.collector.refreshSections(player, session, false);
            }
        }

        // ── 唤醒后台 ──
        this.worker.wake();
    }

    /**
     * 容器级共享检测：遍历所有活跃玩家容器并集，每容器检测一次（共享缓存），
     * 变更 append 一次到共享日志，并标记绑定玩家待推送。
     */
    private boolean scanAllContainers() {
        Set<ContainerKey> toScan = new LinkedHashSet<>();
        for (PlayerSyncSession ps : this.players.values()) {
            if (!ps.active || ps.released) continue;
            toScan.addAll(ps.cacheKeys);
        }
        if (toScan.isEmpty()) return false;

        boolean anyChange = false;
        for (ContainerKey key : toScan) {
            StorageCache cache = this.sharedCaches.get(key);
            if (cache == null) continue;
            List<Change> changes;
            try {
                changes = cache.update();
            } catch (Exception e) {
                LOG.debug("Cache update failed for {}: {}", key, e.getMessage());
                continue;
            }
            if (changes == null || changes.isEmpty()) continue;
            anyChange = true;

            ContainerSyncState state = this.containerStates.computeIfAbsent(key,
                    k -> new ContainerSyncState(RtsSyncConfigBridge.INSTANCE.changeLogWindow()));
            state.append(changes);
            for (PlayerSyncSession ps : this.players.values()) {
                if (ps.cacheKeys.contains(key)) ps.pendingChanged.add(key);
            }
        }
        return anyChange;
    }

    private void resume(ServerPlayer player, PlayerSyncSession ps) {
        ps.active = true;
        ps.softStoppedAt = 0L;
        ps.playerRef = player;
        // 后台按消费指针续接：soft stop 期间日志冻结（未消费），窗口覆盖则增量补推
        ps.pendingChanged.addAll(ps.cacheKeys);
        LOG.debug("RtsSync resume for {}", player.getName().getString());
    }

    private void releasePlayer(ServerPlayer player, PlayerSyncSession ps) {
        if (player == null || ps == null) return;
        LOG.debug("RtsSync lazy release for {} (idle)", player.getName().getString());
        for (ContainerKey key : ps.cacheKeys) {
            releaseSharedCache(key);
        }
        ps.cacheKeys.clear();
        ps.released = true;
        this.players.remove(ps.uuid);
        ContainerPlayerIndex.deindex(player);
    }

    // ======================================================================
    //  全量同步（快照主线程产出，序列化/发送后台执行）
    // ======================================================================

    /** 请求全部已注册容器的全量同步（进度 = counted）。 */
    public void requestFullSync(ServerPlayer player) {
        PlayerSyncSession ps = this.players.get(player.getUUID());
        if (ps == null || ps.cacheKeys.isEmpty()) return;
        RtsStorageSession session = RtsServer.get().session().getIfPresent(player);
        if (session != null) {
            ps.collector.refreshSections(player, session, true);
        }

        List<ContainerKey> ordered = new ArrayList<>(ps.cacheKeys);
        int total = ordered.size();
        int index = 0;
        for (ContainerKey key : ordered) {
            StorageCache cache = this.sharedCaches.get(key);
            if (cache == null) continue;
            ContainerSyncState state = this.containerStates.computeIfAbsent(key,
                    k -> new ContainerSyncState(RtsSyncConfigBridge.INSTANCE.changeLogWindow()));
            List<? extends Snapshot> snap = snapshotWithReuse(key, cache, state.currentRevision());
            this.fullSyncQueue.add(new FullSyncJob(player, key, state.currentRevision(), snap, index + 1, total));
            index++;
        }
        this.worker.wake();
    }

    /** 请求单个容器的全量同步（基线断裂）。 */
    public void requestContainerFullSync(ServerPlayer player, ContainerKey key) {
        PlayerSyncSession ps = this.players.get(player.getUUID());
        if (ps == null || !ps.cacheKeys.contains(key)) return;
        StorageCache cache = this.sharedCaches.get(key);
        if (cache == null) return;

        ContainerSyncState state = this.containerStates.computeIfAbsent(key,
                k -> new ContainerSyncState(RtsSyncConfigBridge.INSTANCE.changeLogWindow()));
        List<? extends Snapshot> snap = snapshotWithReuse(key, cache, state.currentRevision());
        this.fullSyncQueue.add(new FullSyncJob(player, key, state.currentRevision(), snap, 1, 1));
        this.worker.wake();
    }

    private List<? extends Snapshot> snapshotWithReuse(ContainerKey key, StorageCache cache, int revision) {
        FullSnapshotCache reuse = this.snapshotReuse.get(key);
        long now = System.currentTimeMillis();
        long reuseMs = RtsSyncConfigBridge.INSTANCE.fullSnapshotCacheMs();
        if (reuse != null && reuseMs > 0 && reuse.revision == revision && now - reuse.builtAtMs < reuseMs) {
            return reuse.entries;
        }
        List<? extends Snapshot> snap = cache.snapshotAll();
        this.snapshotReuse.put(key, new FullSnapshotCache(revision, now, snap));
        return snap;
    }

    // ======================================================================
    //  后台线程轮次（SyncBackgroundWorker 调用，不在主线程执行）
    // ======================================================================

    /** 后台一轮处理：全量任务批（限速）+ 增量玩家批。 */
    void processBackgroundRound() {
        int budget = Math.max(1, RtsSyncConfigBridge.INSTANCE.maxSegments());

        // 1. 全量任务（本轮 ≤ budget 个）
        for (int i = 0; i < budget && !this.fullSyncQueue.isEmpty(); i++) {
            FullSyncJob job = this.fullSyncQueue.poll();
            if (job == null) break;
            try {
                sendFullSyncJob(job);
            } catch (Exception e) {
                LOG.debug("Full sync send failed for {}: {}", job.key(), e.getMessage());
            }
        }

        // 2. 增量：遍历有待推送的玩家
        for (PlayerSyncSession ps : this.players.values()) {
            if (ps.released) continue;
            if (ps.pendingChanged.isEmpty() && ps.collector.pendingSectionFlags() == 0) continue;
            ServerPlayer player = ps.playerRef;
            if (player == null || player.connection == null) continue;
            try {
                sendPlayerDelta(player, ps);
            } catch (Exception e) {
                LOG.debug("Delta send failed for {}: {}", player.getName().getString(), e.getMessage());
            }
        }
    }

    /** 后台：构建并发送某玩家的增量包（窗口提取 → 发送 → 推进指针）。 */
    private void sendPlayerDelta(ServerPlayer player, PlayerSyncSession ps) {
        List<ContainerKey> broken = new ArrayList<>();
        List<ContainerUpdate> updates = new ArrayList<>();
        List<ContainerKey> applied = new ArrayList<>();
        List<Integer> appliedRevs = new ArrayList<>();

        for (ContainerKey key : ps.pendingChanged) {
            ContainerSyncState state = this.containerStates.get(key);
            if (state == null) continue;
            int base = ps.appliedRevisions.getOrDefault(key, 0);
            List<Change> window = state.window(base);
            if (window == null) {
                broken.add(key); // 基线断裂 → 单容器全量
                continue;
            }
            if (window.isEmpty()) continue;
            int newRevision = state.currentRevision();
            if (window.get(0) instanceof SlotChange) {
                @SuppressWarnings("unchecked")
                List<SlotChange> slotChanges = (List<SlotChange>) (List<?>) window;
                updates.add(new ContainerUpdate.SlotUpdate(key, base, newRevision, slotChanges));
            } else {
                @SuppressWarnings("unchecked")
                List<EntryChange> entryChanges = (List<EntryChange>) (List<?>) window;
                updates.add(new ContainerUpdate.EntryUpdate(key, base, newRevision, entryChanges));
            }
            applied.add(key);
            appliedRevs.add(newRevision);
        }

        RtsStorageDeltaCollector.SectionsSnapshot sections = ps.collector.takeSections();
        if (updates.isEmpty() && sections.isEmpty()) {
            ps.pendingChanged.clear();
            for (ContainerKey key : broken) requestContainerFullSync(player, key);
            return;
        }

        RtsStorageDeltaCollector.sendPayload(player, updates,
                sections.linkedInfo(), sections.settings(), sections.quickSlots(),
                sections.guiBindings(), sections.funnel(),
                new Random().nextInt(0x40000000),
                S2CRtsStorageSyncPayload.PROGRESS_NONE, 0, 0, null,
                RtsSyncConfigBridge.INSTANCE.packetMtuThreshold());

        // 发送成功后推进消费指针
        for (int i = 0; i < applied.size(); i++) {
            ps.appliedRevisions.put(applied.get(i), appliedRevs.get(i));
        }
        ps.pendingChanged.clear();
        for (ContainerKey key : broken) requestContainerFullSync(player, key);
    }

    /** 后台：发送一个全量任务（快照 → Change → 分包发送 → 推进 + trim）。 */
    private void sendFullSyncJob(FullSyncJob job) {
        ServerPlayer player = job.player();
        if (player == null || player.connection == null) return;
        PlayerSyncSession ps = this.players.get(player.getUUID());
        if (ps == null || !ps.cacheKeys.contains(job.key())) return; // 已解绑

        List<Change> changes = snapshotsToChanges(job.entries());
        List<ContainerUpdate> updates = new ArrayList<>();
        if (changes.isEmpty() || changes.get(0) instanceof SlotChange) {
            @SuppressWarnings("unchecked")
            List<SlotChange> slotChanges = (List<SlotChange>) (List<?>) changes;
            updates.add(new ContainerUpdate.SlotUpdate(job.key(),
                    S2CRtsStorageSyncPayload.FULL_SYNC_BASE, job.revision(), slotChanges));
        } else {
            @SuppressWarnings("unchecked")
            List<EntryChange> entryChanges = (List<EntryChange>) (List<?>) changes;
            updates.add(new ContainerUpdate.EntryUpdate(job.key(),
                    S2CRtsStorageSyncPayload.FULL_SYNC_BASE, job.revision(), entryChanges));
        }

        RtsStorageDeltaCollector.SectionsSnapshot sections = ps.collector.takeSections();
        RtsStorageDeltaCollector.sendPayload(player, updates,
                sections.linkedInfo(), sections.settings(), sections.quickSlots(),
                sections.guiBindings(), sections.funnel(),
                new Random().nextInt(0x40000000),
                S2CRtsStorageSyncPayload.PROGRESS_COUNTED,
                job.progressCurrent(), job.progressTotal(), null,
                RtsSyncConfigBridge.INSTANCE.packetMtuThreshold());

        ps.appliedRevisions.put(job.key(), job.revision());
        ContainerSyncState state = this.containerStates.get(job.key());
        if (state != null) state.trimTo(job.revision());
    }

    private static List<Change> snapshotsToChanges(List<? extends Snapshot> snap) {
        List<Change> out = new ArrayList<>(snap.size());
        for (Snapshot s : snap) {
            if (s instanceof Snapshot.SlotSnapshot ss) {
                out.add(new SlotChange(ss.slotIndex(), null, ss.itemId(), ss.count(), ss.prototype()));
            } else if (s instanceof Snapshot.EntrySnapshot es) {
                out.add(new EntryChange(es.key(), es.amount(), es.capacity(), es.prototype()));
            }
        }
        return out;
    }

    // ======================================================================
    //  权威操作（新协议：StableStackKey + long 数量）
    // ======================================================================

    /**
     * 处理 LINKED_PICKUP：跨玩家全部缓存查找目标 key，聚合提取。
     * 提取前先预算背包可容纳量；失败时回发轻量反馈包。
     */
    public void handlePickup(ServerPlayer player, StableStackKey key, long amount) {
        PlayerSyncSession ps = this.players.get(player.getUUID());
        if (ps == null) {
            sendOpFeedback(player, S2CRtsOperationFeedbackPayload.KIND_EXTRACT,
                    S2CRtsOperationFeedbackPayload.FAIL_CONTAINER_MISSING, key.typeId().toString());
            return;
        }
        // 流体 key：阶段 1 无桶装提取，拒绝并回发反馈（流体操作走 PLACE_FLUID/STORE_FLUID 权威链）
        if (StackKeyCodec.isFluidKey(key)) {
            sendOpFeedback(player, S2CRtsOperationFeedbackPayload.KIND_EXTRACT,
                    S2CRtsOperationFeedbackPayload.FAIL_UNKNOWN, key.typeId().toString());
            return;
        }
        // 1. 解析原型（rts:vanilla 需要解码；键值存储的原型由缓存侧提供）
        ItemStack proto = StackKeyCodec.decodePrototype(key, player.level().registryAccess());
        if (proto.isEmpty() && !key.typeId().toString().equals(StableStackKey.TYPE_RTS_VANILLA)) {
            proto = findPrototype(ps, key);
        }
        if (proto.isEmpty()) {
            sendOpFeedback(player, S2CRtsOperationFeedbackPayload.KIND_EXTRACT,
                    S2CRtsOperationFeedbackPayload.FAIL_UNKNOWN, key.typeId().toString());
            return;
        }

        // 2. 预算背包可容纳量
        long freeSpace = freeSpaceInInventory(player, proto);
        if (freeSpace <= 0L) {
            sendOpFeedback(player, S2CRtsOperationFeedbackPayload.KIND_EXTRACT,
                    S2CRtsOperationFeedbackPayload.FAIL_INSUFFICIENT, key.typeId().toString());
            return;
        }
        long extractAmount = Math.min(amount, freeSpace);

        // 3. 权威提取（跨共享缓存聚合）
        long remaining = extractAmount;
        long extracted = 0L;
        for (ContainerKey ck : ps.cacheKeys) {
            if (remaining <= 0L) break;
            StorageCache cache = this.sharedCaches.get(ck);
            if (cache == null || cache.getCount(key) <= 0L) continue;
            ExtractResult result = cache.extract(player, key, remaining);
            extracted += result.extracted();
            remaining = result.failed();
        }

        // 4. 入包（预算过容量，必然成功）
        if (extracted > 0L) {
            giveToPlayer(player, proto, extracted);
        } else {
            sendOpFeedback(player, S2CRtsOperationFeedbackPayload.KIND_EXTRACT,
                    S2CRtsOperationFeedbackPayload.FAIL_EMPTY, key.typeId().toString());
        }
    }

    /** 从玩家全部缓存中查找目标 key 的原型栈。 */
    private static ItemStack findPrototype(PlayerSyncSession ps, StableStackKey key) {
        for (ContainerKey ck : ps.cacheKeys) {
            StorageCache cache = RtsStorageSyncService.INSTANCE.sharedCaches.get(ck);
            if (cache == null) continue;
            ItemStack proto = cache.getPrototype(key);
            if (!proto.isEmpty()) return proto;
        }
        return ItemStack.EMPTY;
    }

    /** 估算玩家背包对该原型的可容纳总量（空槽 + 同物品部分槽的剩余空间）。 */
    private static long freeSpaceInInventory(ServerPlayer player, ItemStack proto) {
        int maxStack = proto.getMaxStackSize();
        long space = 0L;
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot.isEmpty()) {
                space += maxStack;
            } else if (ItemStack.isSameItemSameComponents(slot, proto) && slot.getCount() < maxStack) {
                space += maxStack - slot.getCount();
            }
        }
        return space;
    }

    /** 将提取的物品放入玩家背包（容量已预算，不会溢出）。 */
    private static void giveToPlayer(ServerPlayer player, ItemStack proto, long amount) {
        long remaining = amount;
        while (remaining > 0L) {
            int batch = (int) Math.min(remaining, proto.getMaxStackSize());
            ItemStack stack = proto.copy();
            stack.setCount(batch);
            if (!player.getInventory().add(stack)) {
                break;
            }
            remaining -= batch;
        }
    }

    /** 回发轻量操作反馈包（权威操作失败兜底）。 */
    private static void sendOpFeedback(ServerPlayer player, byte kind, byte failureCode, String detail) {
        net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(player,
                new S2CRtsOperationFeedbackPayload(kind, failureCode, detail));
    }

    // ======================================================================
    //  生命周期
    // ======================================================================

    /** Soft-stops the player's push (keeps caches, degraded maintenance). */
    public void softStop(ServerPlayer player) {
        PlayerSyncSession ps = this.players.get(player.getUUID());
        if (ps == null) return;
        ps.active = false;
        ps.softStoppedAt = player.getServer() == null ? 0L : player.getServer().getTickCount();
    }

    /** Fully releases the player's sync state (logout). */
    public void unregister(ServerPlayer player) {
        PlayerSyncSession ps = this.players.remove(player.getUUID());
        if (ps == null) return;
        for (ContainerKey key : ps.cacheKeys) {
            releaseSharedCache(key);
        }
        ps.cacheKeys.clear();
        ps.pendingChanged.clear();
        ContainerPlayerIndex.deindex(player);
    }

    /** Clears shared container states whose bound players are all gone. */
    public void pruneContainerStates(MinecraftServer server) {
        ContainerPlayerIndex.prune();
        this.containerStates.entrySet().removeIf(e -> ContainerPlayerIndex.getBoundPlayers(e.getKey()).isEmpty());
    }

    // ======================================================================
    //  值类型
    // ======================================================================

    private static final class PlayerSyncSession {
        final UUID uuid;
        final RtsStorageDeltaCollector collector = new RtsStorageDeltaCollector();
        final Set<ContainerKey> cacheKeys = ConcurrentHashMap.newKeySet();
        final Map<ContainerKey, Integer> appliedRevisions = new ConcurrentHashMap<>();
        final Set<ContainerKey> pendingChanged = ConcurrentHashMap.newKeySet();
        volatile ServerPlayer playerRef;
        volatile boolean active;
        volatile boolean released;
        volatile long softStoppedAt;

        PlayerSyncSession(UUID uuid) {
            this.uuid = uuid;
        }
    }

    private record FullSnapshotCache(int revision, long builtAtMs, List<? extends Snapshot> entries) {
    }
}
