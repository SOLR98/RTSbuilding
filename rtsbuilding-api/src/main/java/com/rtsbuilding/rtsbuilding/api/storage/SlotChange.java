package com.rtsbuilding.rtsbuilding.api.storage;

import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;

/**
 * 普通容器中单个槽位的变更（槽位索引身份）。
 *
 * <p>值为绝对值：{@code newCount} / {@code newPrototype} 描述变更后槽位的
 * 状态；{@code oldItemId} 用于交叉验证（变更前为空时取 null）。
 */
public record SlotChange(
        int slotIndex,
        @Nullable String oldItemId,
        @Nullable String newItemId,
        long newCount,
        @Nullable ItemStack newPrototype
) implements Change {

    /** 该变更是否使槽位变为空。 */
    public boolean isRemoval() {
        return newItemId == null || newCount <= 0L;
    }

    public static SlotChange removal(int slotIndex, @Nullable String oldItemId) {
        return new SlotChange(slotIndex, oldItemId, null, 0L, null);
    }
}
