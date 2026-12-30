package io.github.zhoutaoq.shadowflow.biz.assets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每天 15:10 收盘后落一次当日资产快照（中国权益资产 + 手工项 + 合计）。
 *
 * <p>资产快照原本只在有人打开「我的资产」页时顺手落一份 —— 那天没人看就整天没有记录。
 * 定在 15:10 是收盘（15:00）后十分钟，行情已经定盘，落下来的就是当日收盘值。
 */
@Component
@ConditionalOnProperty(name = "shadowflow.assets.snapshot-enabled", havingValue = "true", matchIfMissing = true)
public class AssetSnapshotTask {

    private static final Logger log = LoggerFactory.getLogger(AssetSnapshotTask.class);

    private final AssetSnapshotService service;

    public AssetSnapshotTask(AssetSnapshotService service) {
        this.service = service;
    }

    @Scheduled(cron = "${shadowflow.assets.snapshot-cron:0 10 15 * * MON-FRI}", zone = "Asia/Shanghai")
    public void snapshot() {
        try {
            service.snapshotAll();
        } catch (Exception e) {
            // 定时任务里把异常抛出去会让这个调度线程停掉、以后再也不触发，所以一律兜住
            log.error("[assets] 收盘快照任务失败：{}", e.getMessage(), e);
        }
    }
}
