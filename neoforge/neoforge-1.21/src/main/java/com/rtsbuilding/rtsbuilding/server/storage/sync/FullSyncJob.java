package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.api.storage.ContainerKey;
import com.rtsbuilding.rtsbuilding.api.storage.Snapshot;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;

/**
 * 全量同步后台任务：快照条目由主线程（读 handler）产出并入队，
 * 后台线程负责序列化/分包/发送与消费指针推进。
 *
 * @param revision 构建快照时的容器 revision（发送后按此记账，无错位）
 */
public record FullSyncJob(
        ServerPlayer player,
        ContainerKey key,
        int revision,
        List<? extends Snapshot> entries,
        int progressCurrent,
        int progressTotal
) {
}
