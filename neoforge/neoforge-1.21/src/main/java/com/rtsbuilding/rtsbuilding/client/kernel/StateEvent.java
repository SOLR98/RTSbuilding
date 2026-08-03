package com.rtsbuilding.rtsbuilding.client.kernel;

import com.rtsbuilding.rtsbuilding.api.storage.ContainerKey;
import com.rtsbuilding.rtsbuilding.client.domain.state.CraftFeedbackInfo;
import com.rtsbuilding.rtsbuilding.common.build.BuilderMode;
import com.rtsbuilding.rtsbuilding.network.storage.S2CRtsStoragePagePayload;
import net.minecraft.core.BlockPos;

import javax.annotation.Nullable;
import java.util.Set;

public sealed interface StateEvent {

    
    record RtsToggled(boolean enabled) implements StateEvent {}

    
    record AnchorUpdated(double x, double y, double z, double maxRadius) implements StateEvent {}

    
    record BuilderModeChanged(BuilderMode mode) implements StateEvent {}

    
    record StoragePageLoaded(int revision, S2CRtsStoragePagePayload payload) implements StateEvent {}

    
    record CraftFeedbackReceived(CraftFeedbackInfo info) implements StateEvent {}

    
    record DamageTaken(float amount, boolean lowHealth, float health) implements StateEvent {}

    
    record WorkflowProgressed(int slot) implements StateEvent {}

    
    record PlayerDied() implements StateEvent {}

    
    record BlueprintCaptureComplete(BlockPos min, BlockPos max) implements StateEvent {}

    
    record ItemSelected(String itemId, String label) implements StateEvent {}

    
    record RemoteMenuOpened() implements StateEvent {}

    
    record RemoteMenuClosed() implements StateEvent {}

    
    record Custom(String type, Object data) implements StateEvent {}

    // ======================================================================
    //  存储同步协议事件（新推送管线 —— 数据层）
    // ======================================================================

    /** 仓库整体数据版本变化（任何容器/区段变更后）——UI 层据此决定是否刷新。 */
    record StorageDataRefreshed(int dataVersion) implements StateEvent {}

    /** 细粒度：某个容器的条目变更（局部刷新/配方重算判定用）。 */
    record ContainerItemsChanged(
            ContainerKey containerKey,
            Set<String> changedItemIds
    ) implements StateEvent {}

    /** 全量同步进度更新（驱动"正在同步"指示器）。 */
    record SyncProgress(
            byte progressKind,
            int progressCurrent,
            int progressTotal,
            @Nullable String progressName
    ) implements StateEvent {}

    /** 分片全部收齐并应用完成。 */
    record SyncCompleted() implements StateEvent {}

    /** 分片超时或版本异常。 */
    record SyncFailed(String reason) implements StateEvent {}

    /** 基线断裂 —— 需重新全量（整体或单容器）。 */
    record FullSyncRequired(@Nullable ContainerKey containerKey) implements StateEvent {}

    /** 服务端操作失败反馈到达（S2CRtsOperationFeedbackPayload）。 */
    record OperationFeedback(
            byte kind,
            byte failureCode,
            @Nullable String detail
    ) implements StateEvent {}

    /** 客户端先行校验拦截（本地拒绝，零网络）。 */
    record OperationRejected(
            byte kind,
            String reason
    ) implements StateEvent {}

    /** 仓库清空（离开服务器 / 会话结束）。 */
    record StorageDataCleared() implements StateEvent {}

    /** 仓库模式启用/降级（协议判定结果）。 */
    record RepositoryModeChanged(boolean repositoryEnabled) implements StateEvent {}
}
