package com.rtsbuilding.rtsbuilding.server.service;

import com.rtsbuilding.rtsbuilding.compat.remote.RtsRemoteMenuCompat;
import com.rtsbuilding.rtsbuilding.server.pipeline.core.TickablePipelineRegistry;
import com.rtsbuilding.rtsbuilding.server.progression.RtsFeature;
import com.rtsbuilding.rtsbuilding.server.progression.RtsProgressionManager;
import com.rtsbuilding.rtsbuilding.server.service.destruction.RtsDestructionBatch;
import com.rtsbuilding.rtsbuilding.server.service.mining.RtsMiningStateMachine;
import com.rtsbuilding.rtsbuilding.server.service.placement.RtsPlacementBatch;
import com.rtsbuilding.rtsbuilding.server.storage.RtsStoragePageBuilder;
import com.rtsbuilding.rtsbuilding.server.storage.session.RtsStorageSession;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import com.rtsbuilding.rtsbuilding.server.RtsServer;

/**
 * Server-wide global Tick orchestrator — manages all tick loop logic not tied to player lifecycle.
 *
 * <p>Global tick dispatch center extracted from {@code RtsRtsSessionServiceImpl} during Phase 3 refactoring.
 * Singleton pattern, accessed via {@link #getInstance()}.
 *
 * <p><b>Core dispatch methods:</b>
 * <ul>
 *   <li>{@link #onPlayerTickPost(ServerPlayer)} — Player post-tick processing:
 *       <ul>
 *         <li>Remote menu validation — clears validation state if remote menu container ID doesn't match or is closed</li>
 *         <li>Batch placement tick — {@link RtsPlacementBatch#tickPlaceBatchJobs}</li>
 *       </ul>
 *   </li>
 *   <li>{@link #tickMining(MinecraftServer)} — Server global tick:
 *       <ul>
 *         <li>Storage cache refresh — {@link RtsStorageTickService#tick()},
 *             increments data version on changes, pushes refreshed page, attempts to resume pending jobs</li>
 *         <li>Per-player tick — iterates over all sessions: mining state machine tick, funnel tick, placement recovery tick</li>
 *         <li>Pipeline instance tick — {@link TickablePipelineRegistry#tickAll()}</li>
 *       </ul>
 *   </li>
 *   <li>{@link #warmCreativeTabCaches(MinecraftServer)} — Warms up creative tab caches:
 *       clears cache state, then warms once each in normal mode and search mode</li>
 * </ul>
 */
public final class ServerTickOrchestrator {

    private static final ServerTickOrchestrator INSTANCE = new ServerTickOrchestrator();

    private ServerTickOrchestrator() {
    }

    public static ServerTickOrchestrator getInstance() {
        return INSTANCE;
    }

    // ======================================================================
    //  Lifecycle Tick
    // ======================================================================

    /**
     * Player Post-Tick — handles remote menu validation and batch placement tick.
     */
    public void onPlayerTickPost(ServerPlayer player) {
        var registry = RtsServer.get();
        RtsStorageSession session = registry.session().getIfPresent(player);
        if (session == null) {
            return;
        }
        if (session.transfer.remoteMenuContainerId < 0
                && !RtsRemoteMenuCompat.isSupportedRemoteMenu(player.containerMenu)) {
            RtsRemoteMenuService.clearValidation(player, session);
        }
        if (session.transfer.remoteMenuContainerId >= 0
                && (player.containerMenu == null || player.containerMenu.containerId != session.transfer.remoteMenuContainerId)) {
            RtsRemoteMenuService.clearValidation(player, session);
        }
        RtsPlacementBatch.tickPlaceBatchJobs(player, session);
        RtsDestructionBatch.tickDestroyJobs(player, session);
    }

    // ======================================================================
    //  Server Global Tick
    // ======================================================================

    /**
     * Global tick — storage cache refresh + per-player tick (mining, funnel, placement recovery) + Pipeline tick.
     */
    public void tickMining(MinecraftServer server) {
        var registry = RtsServer.get();
        var RtsSessionServiceImpl = registry.session();
        var RtsFunnelServiceImpl = registry.funnel();
        var serviceOp = registry.serviceOp();

        // 旧缓存 tick（transfer/放置提取依赖 RtsAggregateStorage 缓存；不再驱动页面刷新）
        var changes = RtsStorageTickService.INSTANCE.tick();

        // 存储变更 → 仅恢复挂起作业（页面刷新已由新容器级推送管线接管）
        if (!changes.isEmpty()) {
            for (var entry : changes.entrySet()) {
                ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
                if (player == null) continue;
                RtsStorageSession session = RtsSessionServiceImpl.getIfPresent(player);
                if (session == null) continue;
                // Automatically attempt to resume pending placement jobs after storage changes
                RtsPendingPlacementService.tryResumeAfterStorageChange(player);
                // Also attempt to resume pending destruction jobs after storage changes (new tools may have been stored)
                RtsDestructionBatch.tryResumePendingDestroyJobs(player, session);
            }
        }

        // Iterate over online players instead of allSessions(), to avoid iterating over expired offline sessions
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            RtsStorageSession session = RtsSessionServiceImpl.getIfPresent(player);
            if (session == null) continue;
            RtsMiningStateMachine.tickActiveMining(player, session);
            RtsFunnelServiceImpl.tick(player, session);
            RtsPlacedRecoveryService.tick(player, session);
        }

        // Tick all active tickable pipeline instances (ultimine/area-mine monitoring)
        TickablePipelineRegistry.tickAll();

        // 新存储同步管线（容器级推送；纯新增，旧链路不受影响）
        com.rtsbuilding.rtsbuilding.server.storage.sync.RtsStorageSyncService.INSTANCE.tick(server);
        com.rtsbuilding.rtsbuilding.server.storage.sync.RtsStorageSyncService.INSTANCE.pruneContainerStates(server);
        com.rtsbuilding.rtsbuilding.server.storage.sync.RtsStorageDeltaCollector.setServerRef(server);
        // 容器可用性检测（区块粒度，低频；方块损坏自动解绑 / 失效标记）
        com.rtsbuilding.rtsbuilding.server.storage.sync.ContainerAvailabilityTracker.INSTANCE.tick(server);
    }

    // ======================================================================
    //  Cache Warming
    // ======================================================================

    /**
     * Warms up creative tab caches.
     */
    public void warmCreativeTabCaches(MinecraftServer server) {
        if (server == null) {
            return;
        }
        synchronized (ServerTickOrchestrator.class) {
            RtsStoragePageBuilder.clearCreativeTabCacheState();
            ServerLevel level = server.overworld();
            if (level == null) {
                return;
            }
            RtsStoragePageBuilder.warmCreativeTabCacheMode(level, false);
            RtsStoragePageBuilder.warmCreativeTabCacheMode(level, true);
        }
    }
}
