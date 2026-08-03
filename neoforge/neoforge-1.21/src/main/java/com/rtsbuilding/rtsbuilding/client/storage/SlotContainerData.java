package com.rtsbuilding.rtsbuilding.client.storage;

import com.rtsbuilding.rtsbuilding.api.storage.ContainerKey;
import net.minecraft.world.item.ItemStack;

import java.util.HashMap;
import java.util.Map;

/**
 * 槽位容器数据：slotIndex → 槽位数据（普通容器协议）。
 */
public final class SlotContainerData implements ContainerData {

    private final ContainerKey key;
    final Map<Integer, ContainerData.SlotData> slots = new HashMap<>();

    public SlotContainerData(ContainerKey key) {
        this.key = key;
    }

    @Override
    public ContainerKey key() {
        return key;
    }
}
