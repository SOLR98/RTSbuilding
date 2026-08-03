package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;

/**
 * 全量同步快照条目的密封基类 —— {@link StorageCache#snapshotAll()} 输出的
 * 每容器载荷，供客户端初始同步消费。
 */
public sealed interface Snapshot permits Snapshot.SlotSnapshot, Snapshot.EntrySnapshot {

    /** 普通容器槽位的快照条目。 */
    record SlotSnapshot(
            int slotIndex,
            String itemId,
            long count,
            @Nullable ItemStack prototype
    ) implements Snapshot {
    }

    /** 键值存储条目（或流体 tank）的快照条目。 */
    record EntrySnapshot(
            StableStackKey key,
            long amount,
            long capacity,
            @Nullable ItemStack prototype
    ) implements Snapshot {
    }
}
