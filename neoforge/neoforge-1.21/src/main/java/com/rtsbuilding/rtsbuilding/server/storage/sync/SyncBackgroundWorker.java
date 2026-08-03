package com.rtsbuilding.rtsbuilding.server.storage.sync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * 存储同步后台线程：消费主线程产出的不可变快照，执行
 * 窗口提取 → 构建 ContainerUpdate → 序列化 → 分包 → 发送 → 消费指针推进。
 *
 * <p>调度：主线程 tick 末 {@link #wake()}（队列满则丢弃——后台仍在处理上轮，
 * 日志权威兜底，无丢变更）；后台线程每轮处理一次全量任务批 + 增量玩家批。
 *
 * <p>单 daemon 线程，随服务端生命周期启动/停止。
 */
public final class SyncBackgroundWorker implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger("RtsSyncWorker");

    private static final Object WAKE = new Object();

    private final RtsStorageSyncService service;
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(16);
    private final Thread thread;
    private volatile boolean running;

    public SyncBackgroundWorker(RtsStorageSyncService service) {
        this.service = service;
        this.thread = new Thread(this, "RtsSync-Worker");
        this.thread.setDaemon(true);
    }

    /** 服务端启动时调用。 */
    public void start() {
        if (this.running) return;
        this.running = true;
        this.thread.start();
    }

    /** 服务端停止时调用（interrupt + join）。 */
    public void stop() {
        this.running = false;
        this.queue.offer(WAKE);
        try {
            this.thread.join(2000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 主线程 tick 末唤醒（队列满则丢弃，下轮 tick 再次唤醒）。 */
    public void wake() {
        this.queue.offer(WAKE);
    }

    @Override
    public void run() {
        while (this.running) {
            try {
                this.queue.take();
            } catch (InterruptedException e) {
                break;
            }
            try {
                this.service.processBackgroundRound();
            } catch (Exception e) {
                LOG.debug("Background sync round failed: {}", e.getMessage());
            }
        }
    }
}
