package com.rtsbuilding.rtsbuilding;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * 存储同步协议参数配置（新推送架构）。
 *
 * <p>服务端参数（SERVER 类型由 NeoForge 自动同步到客户端）：
 * <ul>
 *   <li>{@link #SYNC_PACKET_MTU_THRESHOLD} — 分包阈值（字节）</li>
 *   <li>{@link #SYNC_FRAGMENT_TIMEOUT_MS} — 分片超时（客户端未收齐 → 请求全量）</li>
 *   <li>{@link #SYNC_CHANGE_LOG_WINDOW} — 每容器变更日志窗口（超出 → 该玩家该容器全量）</li>
 *   <li>{@link #SYNC_IDLE_TIMEOUT_SECONDS} — soft stop 懒释放超时</li>
 *   <li>{@link #SYNC_FULL_SNAPSHOT_CACHE_MS} — 全量快照构建复用有效窗</li>
 *   <li>{@link #SYNC_MAX_SEGMENTS} — 单次全量最大分片数（防御恶意超大包）</li>
 * </ul>
 *
 * <p>客户端参数（CLIENT 类型，仅本地）：配方后台线程化开关、SI 数值格式化开关。
 */
public final class SyncConfig {

    private static final ModConfigSpec.Builder SERVER_BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.IntValue SYNC_PACKET_MTU_THRESHOLD = SERVER_BUILDER
            .comment("存储同步包分片阈值（字节）。超过该大小的包会被拆分为分片。")
            .translation("rtsbuilding.configuration.syncPacketMtuThreshold")
            .defineInRange("syncPacketMtuThreshold", 16384, 1024, 131072);

    public static final ModConfigSpec.IntValue SYNC_FRAGMENT_TIMEOUT_MS = SERVER_BUILDER
            .comment("存储同步分片收集超时（毫秒）。超时后客户端丢弃该会话并请求全量重同步。")
            .translation("rtsbuilding.configuration.syncFragmentTimeoutMs")
            .defineInRange("syncFragmentTimeoutMs", 5000, 1000, 60000);

    public static final ModConfigSpec.IntValue SYNC_CHANGE_LOG_WINDOW = SERVER_BUILDER
            .comment("每容器变更日志窗口。玩家基线超出窗口时，该容器回退为全量同步。")
            .translation("rtsbuilding.configuration.syncChangeLogWindow")
            .defineInRange("syncChangeLogWindow", 64, 8, 1024);

    public static final ModConfigSpec.IntValue SYNC_IDLE_TIMEOUT_SECONDS = SERVER_BUILDER
            .comment("soft stop 懒释放超时（秒）。RTS 关闭超过该时长后释放服务端容器缓存。")
            .translation("rtsbuilding.configuration.syncIdleTimeoutSeconds")
            .defineInRange("syncIdleTimeoutSeconds", 300, 30, 3600);

    public static final ModConfigSpec.IntValue SYNC_FULL_SNAPSHOT_CACHE_MS = SERVER_BUILDER
            .comment("全量快照构建复用有效窗（毫秒，0 关闭复用）。")
            .translation("rtsbuilding.configuration.syncFullSnapshotCacheMs")
            .defineInRange("syncFullSnapshotCacheMs", 1000, 0, 10000);

    public static final ModConfigSpec.IntValue SYNC_MAX_SEGMENTS = SERVER_BUILDER
            .comment("单次全量同步的最大分片数（防御恶意超大包的保守上限）。")
            .translation("rtsbuilding.configuration.syncMaxSegments")
            .defineInRange("syncMaxSegments", 32, 4, 256);

    public static final ModConfigSpec.IntValue SYNC_MAX_UPDATE_INTERVAL_TICKS = SERVER_BUILDER
            .comment("存储同步推送的最大更新间隔（tick）。有变更时每 tick 推送，连续空闲时逐步放宽至此上限。")
            .translation("rtsbuilding.configuration.syncMaxUpdateIntervalTicks")
            .defineInRange("syncMaxUpdateIntervalTicks", 20, 1, 200);

    public static final ModConfigSpec SERVER_SPEC = SERVER_BUILDER.build();

    private static final ModConfigSpec.Builder CLIENT_BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.BooleanValue SYNC_RECIPE_BACKGROUND_COMPUTE = CLIENT_BUILDER
            .comment("在后台线程计算可合成配方（false = 主线程计算，供低配机器排查用）。")
            .translation("rtsbuilding.configuration.syncRecipeBackgroundCompute")
            .define("syncRecipeBackgroundCompute", true);

    public static final ModConfigSpec.BooleanValue SYNC_SI_NUMBER_FORMAT = CLIENT_BUILDER
            .comment("存储数量使用 SI 数值格式化（K/M/G/T/P/E；false = 原始数字）。")
            .translation("rtsbuilding.configuration.syncSiNumberFormat")
            .define("syncSiNumberFormat", true);

    public static final ModConfigSpec CLIENT_SPEC = CLIENT_BUILDER.build();

    private SyncConfig() {
    }
}
