package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;

/**
 * 流体存储缓存集成 SPI（与物品侧 {@link StorageCacheProvider} 对称）。
 *
 * <p>按注册顺序依次查询 provider，第一个 {@link #canHandle} 返回 true 的
 * 胜出。没有 provider 认领时，由内置通用 tank 缓存（tank diff 兜底）接管。
 *
 * <p>既有 addon 不受影响 —— 本接口纯新增；键值流体网络（BD/AE2/RS）可
 * 借此接入 delta 订阅缓存，避免每 tick 全量扫描。
 */
public interface FluidStorageCacheProvider {

    /** 稳定 provider id，如 "beyonddimensions"、"ae2"、"refinedstorage"。 */
    String providerId();

    /** 该 provider 是否认领给定流体 handler。 */
    boolean canHandle(IFluidHandler handler);

    /** 为 handler 创建变更追踪缓存（每容器一份，多玩家共享检测）。 */
    StorageCache createCache(ServerPlayer player, IFluidHandler handler);

    /** 释放本 provider 创建的缓存（默认空操作）。 */
    default void releaseCache(StorageCache cache) {
    }
}
