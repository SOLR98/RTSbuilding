package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.List;
import java.util.Map;

/**
 * 单个存储容器的统一"变更检测 + 权威 IO"契约，将同步引擎与底层存储类型
 * （普通 {@link IItemHandler}、BD / AE2 / RS 网络、流体 tank）解耦。
 *
 * <p><b>变更检测</b>返回携带绝对新值的 {@link Change} 列表；<b>全量导出</b>
 * 返回 {@link Snapshot} 条目用于初始同步。
 *
 * <p><b>操作</b>全程接受 long 数量 —— 键值存储原生直通；普通容器适配层在
 * 内部做 int 分批。
 */
public interface StorageCache {

    /** 变更检测 —— 返回自上次调用以来的绝对变更。 */
    List<Change> update();

    /** 全量导出所有非空条目（初始同步用）。 */
    List<? extends Snapshot> snapshotAll();

    /** 该容器中指定 key 的总量（缺失为 0）。 */
    long getCount(StableStackKey key);

    /** 按规范物品注册 ID 的聚合数量。 */
    void getAvailableItems(Map<String, Long> out);

    /** 按完整组件身份（保留变体）的聚合条目。 */
    void getAvailableEntries(Map<ItemStack, Long> out);

    /** 权威提取 {@code amount} 个物品（或 mb）。 */
    ExtractResult extract(ServerPlayer player, StableStackKey key, long amount);

    /** 权威存入 {@code amount} 个物品（或 mb）；返回未存入的数量。 */
    long insert(ServerPlayer player, StableStackKey key, long amount, boolean simulate);

    /** 返回指定 key 的 count=1 原型栈（未知返回 EMPTY；默认实现）。 */
    default ItemStack getPrototype(StableStackKey key) {
        return ItemStack.EMPTY;
    }

    /** 使缓存失效，强制下次 update 全量重建。 */
    void invalidate();

    /** 释放全部内部数据，让 GC 立即回收内存。 */
    void release();
}
