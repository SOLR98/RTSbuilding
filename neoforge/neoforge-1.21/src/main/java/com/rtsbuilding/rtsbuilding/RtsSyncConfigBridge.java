package com.rtsbuilding.rtsbuilding;

import com.rtsbuilding.rtsbuilding.util.SyncConfigBridge;

/**
 * NeoForge 1.21 默认配置桥：直接读 {@link SyncConfig}（NeoForge ConfigSync
 * 自动同步服务端参数，无需手动传输）。旧版本可替换为本类的其他实现。
 */
public final class RtsSyncConfigBridge implements SyncConfigBridge {

    public static final RtsSyncConfigBridge INSTANCE = new RtsSyncConfigBridge();

    private RtsSyncConfigBridge() {
    }

    @Override
    public int packetMtuThreshold() {
        return SyncConfig.SYNC_PACKET_MTU_THRESHOLD.get();
    }

    @Override
    public int fragmentTimeoutMs() {
        return SyncConfig.SYNC_FRAGMENT_TIMEOUT_MS.get();
    }

    @Override
    public int changeLogWindow() {
        return SyncConfig.SYNC_CHANGE_LOG_WINDOW.get();
    }

    @Override
    public int idleTimeoutSeconds() {
        return SyncConfig.SYNC_IDLE_TIMEOUT_SECONDS.get();
    }

    @Override
    public int fullSnapshotCacheMs() {
        return SyncConfig.SYNC_FULL_SNAPSHOT_CACHE_MS.get();
    }

    @Override
    public int maxSegments() {
        return SyncConfig.SYNC_MAX_SEGMENTS.get();
    }

    @Override
    public int maxUpdateIntervalTicks() {
        return SyncConfig.SYNC_MAX_UPDATE_INTERVAL_TICKS.get();
    }
}
