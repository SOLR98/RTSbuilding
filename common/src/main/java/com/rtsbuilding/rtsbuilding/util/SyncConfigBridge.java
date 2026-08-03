package com.rtsbuilding.rtsbuilding.util;

/**
 * 同步配置访问桥（跨游戏版本共享）。
 *
 * <p>NeoForge 1.21 的 ConfigSync 自动同步服务端参数到客户端，默认实现直接读
 * 本地配置即可；旧版本（Forge 1.20 等，无 ConfigSync）需自行实现本接口并
 * 手动同步服务端参数。客户端读取点一律经本桥（为新版本留出替换点）。
 */
public interface SyncConfigBridge {

    /** 分包阈值（字节）。 */
    int packetMtuThreshold();

    /** 分片超时（毫秒）。 */
    int fragmentTimeoutMs();

    /** 每容器变更日志窗口。 */
    int changeLogWindow();

    /** soft stop 懒释放超时（秒）。 */
    int idleTimeoutSeconds();

    /** 全量快照构建复用有效窗（毫秒）。 */
    int fullSnapshotCacheMs();

    /** 单次全量最大分片数。 */
    int maxSegments();

    /** 推送扫描的最大更新间隔（tick）：有变更每 tick，空闲逐步放宽至此上限。 */
    int maxUpdateIntervalTicks();

    /** 加入服务器时被调用（旧版本：同步配置后缓存；新版本：NeoForge 已同步，空操作）。 */
    default void onServerJoin() {
    }

    /** 服务器配置变更时（旧版本：拉取最新值；新版本：Reloading 事件已处理）。 */
    default void onConfigReload() {
    }

    /** 是否已获得服务器配置（旧版本：手动同步缓存后为 true；新版本：恒 true）。 */
    default boolean hasServerConfig() {
        return true;
    }
}
