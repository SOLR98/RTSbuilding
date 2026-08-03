package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.items.IItemHandler;

/**
 * 键值存储集成的 addon SPI。
 *
 * <p>按注册顺序依次查询 provider，第一个 {@link #canHandle} 返回 true 的
 * 胜出。没有 provider 认领时，由内置槽位 provider（普通 {@code IItemHandler}
 * diff）兜底。
 *
 * <p>既有 addon 不受影响 —— 本接口纯新增；只有需要条目级变更追踪的存储
 * （网络、大数量栈、流体聚合）才值得实现。
 */
public interface StorageCacheProvider {

    /** 稳定 provider id，如 "rts:slot"、"beyonddimensions"、"ae2"、"refinedstorage"。 */
    String providerId();

    /** 该 provider 是否认领给定 handler。 */
    boolean canHandle(IItemHandler handler);

    /** 为 handler 创建变更追踪缓存（每玩家 × 每容器）。 */
    StorageCache createCache(ServerPlayer player, IItemHandler handler);

    /** 释放本 provider 创建的缓存（默认空操作）。 */
    default void releaseCache(StorageCache cache) {
    }
}
