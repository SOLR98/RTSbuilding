package com.rtsbuilding.rtsbuilding.api.storage;

import java.util.List;

/**
 * 同步包携带的按容器更新区段的密封基类。
 *
 * <p>{@code baseRevision} 是客户端已应用的容器版本；{@code newRevision}
 * 是应用 {@code changes} 后的版本。客户端已应用版本与 {@code baseRevision}
 * 不一致时必须丢弃该更新并请求该容器的全量同步。
 */
public sealed interface ContainerUpdate permits ContainerUpdate.SlotUpdate, ContainerUpdate.EntryUpdate {

    ContainerKey key();

    int baseRevision();

    int newRevision();

    /** 槽位协议容器更新（普通容器 / 背包）。 */
    record SlotUpdate(
            ContainerKey key,
            int baseRevision,
            int newRevision,
            List<SlotChange> changes
    ) implements ContainerUpdate {
    }

    /** 条目协议容器更新（BD / AE2 / RS 网络、流体）。 */
    record EntryUpdate(
            ContainerKey key,
            int baseRevision,
            int newRevision,
            List<EntryChange> changes
    ) implements ContainerUpdate {
    }
}
