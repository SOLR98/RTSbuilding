package com.rtsbuilding.rtsbuilding.client.storage;

import com.rtsbuilding.rtsbuilding.api.storage.ContainerKey;
import com.rtsbuilding.rtsbuilding.api.storage.StableStackKey;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;

/**
 * 客户端容器数据（二态实现）。
 *
 * <p>普通容器按槽位保存（{@link SlotContainerData}），键值存储按条目保存
 * （{@link EntryContainerData}）——身份模型各自独立，不做强一致化。
 */
public sealed interface ContainerData permits SlotContainerData, EntryContainerData {

    ContainerKey key();

    /**
     * 槽位数据：itemId + 绝对数量 + count=1 原型栈。
     */
    record SlotData(String itemId, long count, ItemStack prototype) {
        public static final SlotData EMPTY = new SlotData("", 0L, ItemStack.EMPTY);

        public boolean isEmpty() {
            return itemId == null || itemId.isEmpty();
        }
    }

    /**
     * 条目数据：绝对数量 + 容量（流体）+ 原型栈。
     */
    record EntryData(long amount, long capacity, ItemStack prototype) {
        public static final EntryData EMPTY = new EntryData(0L, 0L, ItemStack.EMPTY);
    }

    /**
     * 变体行条目（查询引擎输出，平铺显示单位）。
     */
    record FlatDisplayEntry(
            StableStackKey key,
            String itemId,
            String label,
            ItemStack prototype,
            long count,
            long capacity
    ) {
        public boolean isFluid() {
            return key != null && key.typeId() != null
                    && key.typeId().getPath().contains("fluid");
        }
    }

    /** 快捷槽位条目（非容器区段）。 */
    record QuickSlotData(String itemId, ItemStack preview) {
        public static final QuickSlotData EMPTY = new QuickSlotData("", ItemStack.EMPTY);
    }

    /** GUI 绑定条目（非容器区段）。 */
    record GuiBindingData(BlockPos pos, String dimension, String label, String itemId, byte face) {
        public static final GuiBindingData NONE = new GuiBindingData(BlockPos.ZERO, "", "", "", (byte) 0);
    }
}
