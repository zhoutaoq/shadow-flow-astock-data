package io.github.zhoutaoq.shadowflow.biz.assets;

import io.github.zhoutaoq.shadowflow.biz.account.AccountService;
import io.github.zhoutaoq.shadowflow.biz.account.AccountSummary;
import io.github.zhoutaoq.shadowflow.biz.watch.TradeSessions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 我的资产每日快照：把「中国权益资产」实时汇总 + 手工项 + 负债落成当天记录。
 *
 * <p>页面访问（{@code /api/assets/summary}）与每天 15:10 的定时任务都走这里，
 * 两条路径落下来的值同一口径，不会出现「访问落一份、任务落一份」两套数。
 */
@Service
public class AssetSnapshotService {

    private static final Logger log = LoggerFactory.getLogger(AssetSnapshotService.class);
    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final AssetStore store;
    private final AccountService accounts;

    public AssetSnapshotService(AssetStore store, AccountService accounts) {
        this.store = store;
        this.accounts = accounts;
    }

    /** 落某用户当天的三份快照：权益行 / 手工项 / 合计行（含当日负债） */
    public void record(long userId, String today, AccountSummary equity, AssetSettings cfg) {
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        BigDecimal sumInitial = nz(equity.getInitValue());
        BigDecimal sumProfit = nz(equity.getTotalProfit());
        BigDecimal totalMv = nz(equity.getTotalValue());
        for (AssetSettings.AssetItem r : cfg.getItems()) {
            BigDecimal mv = nz(r.getMarketValue());
            values.put(r.getName(), mv);
            totalMv = totalMv.add(mv);
            sumInitial = sumInitial.add(nz(r.getInitial()));
            sumProfit = sumProfit.add(mv.subtract(nz(r.getInitial())));
        }
        BigDecimal totalDebt = BigDecimal.ZERO;
        for (AssetSettings.LiabilityItem l : cfg.getLiabilities()) {
            totalDebt = totalDebt.add(liabilityDebt(l));
        }
        store.recordSnapshot(userId, today, values);
        store.recordEquitySnapshot(userId, new AssetSettings.EquitySnapshot(today,
                nz(equity.getInitValue()), nz(equity.getTotalValue()), nz(equity.getTotalProfit())));
        store.recordTotalSnapshot(userId, new AssetSettings.TotalSnapshot(today, sumInitial, totalMv, sumProfit, totalDebt));
    }

    /**
     * 收盘后给所有有资产配置的用户落一次当天快照（定时任务调用）。
     *
     * <p>只有持仓行情时间戳就是今天（真的开过市）才落：节假日新浪给的是上一个交易日的快照，
     * 照着落会凭空多出一条平的记录。
     *
     * @return 实际落盘的用户数
     */
    public int snapshotAll() {
        String today = TradeSessions.nowCn().format(YMD);
        List<Long> userIds = store.listUserIds();
        int saved = 0;
        for (Long userId : userIds) {
            try {
                AccountSummary equity = accounts.summary(userId);
                if (!tradedToday(equity, today)) {
                    continue;
                }
                record(userId, today, equity, store.snapshot(userId));
                saved++;
            } catch (Exception e) {
                // 一个用户算失败不影响其他人
                log.warn("[assets] 用户 {} 收盘快照失败：{}", userId, e.getMessage());
            }
        }
        log.info("[assets] 收盘快照落盘 {}：{} / {} 个用户", today, saved, userIds.size());
        return saved;
    }

    private static boolean tradedToday(AccountSummary s, String today) {
        for (AccountSummary.PositionView v : s.getPositions()) {
            String t = v.getQuoteTime();
            // 港股快照日期是 yyyy/MM/dd，先归一化再比
            if (t != null && t.replace('/', '-').startsWith(today)) {
                return true;
            }
        }
        return false;
    }

    /** 单个负债项的负债金额：信用卡取额度差（不低于 0），一般负债取登记金额 */
    private static BigDecimal liabilityDebt(AssetSettings.LiabilityItem l) {
        if ("credit".equals(l.getType())) {
            BigDecimal diff = nz(l.getInitialLimit()).subtract(nz(l.getCurrentLimit()));
            return diff.signum() < 0 ? BigDecimal.ZERO : diff;
        }
        return nz(l.getAmount());
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
