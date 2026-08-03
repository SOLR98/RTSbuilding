package com.rtsbuilding.rtsbuilding.server.storage.sync;

import com.rtsbuilding.rtsbuilding.api.storage.Change;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 容器侧共享同步状态 —— 单个容器的唯一权威版本源，
 * 被所有绑定玩家共享（多播）。
 *
 * <p>持有客观 revision 计数器与有界变更日志（{@link #windowLimit} 条，
 * 默认 64）。某玩家的消费指针落在保留窗口之外时，该容器需要请求全量同步。
 *
 * <p>纯运行时状态，不持久化。
 */
public final class ContainerSyncState {

    /** 变更日志条目：一个 revision 对应一批绝对变更。 */
    public record LogEntry(int revision, List<Change> changes) {
    }

    private final int windowLimit;
    private int revision;
    private final Deque<LogEntry> changeLog = new ArrayDeque<>();

    public ContainerSyncState() {
        this(64);
    }

    public ContainerSyncState(int windowLimit) {
        this.windowLimit = Math.max(4, windowLimit);
    }

    /** 追加一批变更并推进客观 revision。 */
    public synchronized int append(List<Change> changes) {
        this.revision++;
        this.changeLog.addLast(new LogEntry(this.revision, List.copyOf(changes)));
        while (this.changeLog.size() > this.windowLimit) {
            this.changeLog.removeFirst();
        }
        return this.revision;
    }

    /** 当前客观 revision（头部）。 */
    public synchronized int currentRevision() {
        return this.revision;
    }

    /**
     * 返回 revision 区间 {@code (baseRevision, current]} 的合并变更批次。
     * 当窗口不再覆盖 {@code baseRevision+1} 时返回 {@code null}
     * （玩家基线断裂 → 需要全量）。
     */
    public synchronized List<Change> window(int baseRevision) {
        if (baseRevision >= this.revision) return List.of();
        LogEntry first = this.changeLog.peekFirst();
        if (first == null || first.revision() > baseRevision + 1) {
            return null; // 窗口不再覆盖基线
        }
        List<Change> merged = new ArrayList<>();
        for (LogEntry entry : this.changeLog) {
            if (entry.revision() > baseRevision) {
                merged.addAll(entry.changes());
            }
        }
        return merged;
    }

    /** 日志是否仍覆盖 {@code baseRevision+1}（无需全量）。 */
    public synchronized boolean covers(int baseRevision) {
        if (baseRevision >= this.revision) return true;
        LogEntry first = this.changeLog.peekFirst();
        return first != null && first.revision() <= baseRevision + 1;
    }

    /** 全量同步快捷路径：不改变客观 revision（见设计 4.2）。 */
    public synchronized void markFullySynced() {
        // 空操作：全量同步不推进客观 revision
    }

    /** 外部触发容器全量时修剪日志。 */
    public synchronized void trimTo(int baseRevision) {
        while (!this.changeLog.isEmpty() && this.changeLog.peekFirst().revision() <= baseRevision) {
            this.changeLog.removeFirst();
        }
    }

    public synchronized void reset() {
        this.revision = 0;
        this.changeLog.clear();
    }

    public synchronized int logSize() {
        return this.changeLog.size();
    }
}
