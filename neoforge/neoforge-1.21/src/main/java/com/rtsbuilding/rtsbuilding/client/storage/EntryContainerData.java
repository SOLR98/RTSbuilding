package com.rtsbuilding.rtsbuilding.client.storage;

import com.rtsbuilding.rtsbuilding.api.storage.ContainerKey;
import com.rtsbuilding.rtsbuilding.api.storage.StableStackKey;

import java.util.HashMap;
import java.util.Map;

/**
 * 条目容器数据：StableStackKey → 条目数据（键值存储协议）。
 */
public final class EntryContainerData implements ContainerData {

    private final ContainerKey key;
    final Map<StableStackKey, ContainerData.EntryData> entries = new HashMap<>();

    public EntryContainerData(ContainerKey key) {
        this.key = key;
    }

    @Override
    public ContainerKey key() {
        return key;
    }
}
