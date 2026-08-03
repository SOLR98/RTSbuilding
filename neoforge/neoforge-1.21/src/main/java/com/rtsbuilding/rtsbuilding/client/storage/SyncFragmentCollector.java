package com.rtsbuilding.rtsbuilding.client.storage;

import com.rtsbuilding.rtsbuilding.network.sync.S2CRtsStorageSyncPayload;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 同步分片收集器（客户端数据层）。
 *
 * <p>多分片包（超过 MTU 阈值被服务端拆分）按 sessionId 收集，收齐后合并
 * 为一个 payload 交给 {@link ClientStorageRepository} 统一应用；超过超时时间
 * （默认 5 秒）未收齐则丢弃并触发 {@code SyncFailed} 事件（数据层随后自动
 * 请求全量重同步）。
 *
 * <p>单分片包（总片数 1）直接透传，无额外开销。
 */
public final class SyncFragmentCollector {

    /** 分片超时（毫秒）。 */
    private static final long TIMEOUT_MS = 5000;

    private final ClientStorageRepository repository;

    /** 进行中的分片会话：sessionId → 会话状态。 */
    private final Map<Integer, SessionParts> sessions = new HashMap<>();

    public SyncFragmentCollector(ClientStorageRepository repository) {
        this.repository = repository;
    }

    /**
     * 处理一个到达的同步包。
     */
    public void onPayload(S2CRtsStorageSyncPayload payload) {
        if (payload == null) return;
        if (payload.totalSegments() <= 1) {
            // 单分片：直接应用
            repository.applySyncPayload(payload);
            return;
        }
        pruneExpired();

        int sessionId = payload.sessionId();
        SessionParts sp = this.sessions.computeIfAbsent(sessionId,
                k -> new SessionParts(payload.totalSegments(), System.currentTimeMillis()));
        sp.parts().add(payload);

        if (sp.parts().size() >= sp.total()) {
            this.sessions.remove(sessionId);
            repository.applySyncPayload(merge(sp.parts()));
        }
    }

    /**
     * 合并同会话分片：容器区段按顺序拼接，非容器区段取最后一个分片（服务端约定）。
     */
    private static S2CRtsStorageSyncPayload merge(List<S2CRtsStorageSyncPayload> parts) {
        List<S2CRtsStorageSyncPayload> ordered = new ArrayList<>(parts);
        ordered.sort((a, b) -> Integer.compare(a.segmentIndex(), b.segmentIndex()));

        List<com.rtsbuilding.rtsbuilding.api.storage.ContainerUpdate> containers = new ArrayList<>();
        S2CRtsStorageSyncPayload last = ordered.get(ordered.size() - 1);
        for (S2CRtsStorageSyncPayload part : ordered) {
            if (part.containers() != null) {
                containers.addAll(part.containers());
            }
        }
        return new S2CRtsStorageSyncPayload(
                last.sessionId(), last.totalSegments(), last.segmentIndex(),
                last.progressKind(), last.progressCurrent(), last.progressTotal(), last.progressName(),
                containers, last.linkedInfo(), last.settings(), last.quickSlots(),
                last.guiBindings(), last.funnel());
    }

    /** 清理超时会话（超时 → 丢弃 + 触发失败事件，数据层自动请求全量）。 */
    private void pruneExpired() {
        long now = System.currentTimeMillis();
        var it = this.sessions.entrySet().iterator();
        while (it.hasNext()) {
            SessionParts sp = it.next().getValue();
            if (now - sp.startMs() > TIMEOUT_MS) {
                it.remove();
                repository.dispatchSyncFailed("分片超时");
            }
        }
    }

    /** 会话状态：总片数 + 已收集分片 + 开始时间。 */
    private record SessionParts(int total, long startMs, List<S2CRtsStorageSyncPayload> parts) {
        SessionParts(int total, long startMs) {
            this(total, startMs, new ArrayList<>());
        }
    }
}
