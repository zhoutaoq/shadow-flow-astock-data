package io.github.zhoutaoq.shadowflow.biz.watch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 板块监控的调度器：独立于盯盘的 {@link WatchScheduler}。
 *
 * <p>不能挂到盯盘那条调度上 —— 盯盘的节拍是「所有盯盘用户的最短间隔」，而且
 * 没人开盯盘时它直接停摆；板块监控是系统级配置，得有自己的开关与间隔，
 * 谁开谁的，互不牵连。
 *
 * <p>重排纪律与 {@link WatchScheduler} 相同：<b>只有「开关」和「间隔」真的变了才动定时器</b>。
 * 板块名单 / 阈值这些每轮都从 {@link BoardWatchStore} 现读，改它们不打断当前节奏 ——
 * 「补齐板块数量后自动开始监控」正是靠每轮现读兜住的，不需要重排。
 */
@Component
@ConditionalOnProperty(name = "watch.enabled", havingValue = "true", matchIfMissing = true)
public class BoardWatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(BoardWatchScheduler.class);

    private final BoardWatchStore store;
    private final BoardWatchTask task;
    private final ScheduledExecutorService exec;

    private volatile ScheduledFuture<?> future;
    /** 已排进定时任务的开关状态，用来判断这次配置变更要不要重排 */
    private volatile boolean appliedEnabled;
    /** 已排进定时任务的间隔；-1 表示还没排过 */
    private volatile long appliedInterval = -1;
    /** 是否已经排过至少一次（首次 apply 必须真的排） */
    private volatile boolean applied;

    public BoardWatchScheduler(BoardWatchStore store, BoardWatchTask task) {
        this.store = store;
        this.task = task;
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger();

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "board-sched-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
        // 单线程：一轮没跑完就不会开始下一轮，慢的时候不叠加
        this.exec = Executors.newSingleThreadScheduledExecutor(factory);
    }

    @PostConstruct
    public void start() {
        store.addListener(settings -> apply());
        apply();
    }

    @PreDestroy
    public void stop() {
        cancel();
        exec.shutdownNow();
    }

    /** 按当前配置重排定时任务：只有开关或间隔变化才动，名单/阈值类变更不打断节奏 */
    public synchronized void apply() {
        boolean enabled = store.snapshot().isEnabled();
        long seconds = Math.max(1, store.snapshot().getIntervalSeconds());

        if (applied && enabled == appliedEnabled && seconds == appliedInterval) {
            return;
        }

        cancel();
        applied = true;
        appliedEnabled = enabled;
        appliedInterval = seconds;

        if (!enabled) {
            log.info("[board] 板块监控已停用，停止调度");
            return;
        }
        future = exec.scheduleWithFixedDelay(() -> {
            try {
                task.runOnce();
            } catch (Exception e) {
                log.warn("[board] 板块监控执行异常: {}", e.getMessage());
            }
        }, seconds, seconds, TimeUnit.SECONDS);
        log.info("[board] 板块监控调度已生效：每 {} 秒一轮", seconds);
    }

    private void cancel() {
        if (future != null) {
            future.cancel(false);
            future = null;
        }
    }
}
