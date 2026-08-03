package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;

/**
 * 键值存储中单个条目的变更（网络身份）。
 *
 * <p>值为绝对值：{@code newAmount} 为 0 表示条目被删除。对流体而言，
 * {@code newAmount} / {@code newCapacity} 单位为毫桶（物品的容量恒为 0）。
 */
public record EntryChange(
        StableStackKey key,
        long newAmount,
        long newCapacity,
        @Nullable ItemStack prototype
) implements Change {

    /** 该条目是否被移除（数量归零）。 */
    public boolean isRemoval() {
        return newAmount <= 0L;
    }
}
