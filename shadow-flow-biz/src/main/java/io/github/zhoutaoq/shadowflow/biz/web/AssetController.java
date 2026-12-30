package io.github.zhoutaoq.shadowflow.biz.web;

import io.github.zhoutaoq.shadowflow.biz.account.Account;
import io.github.zhoutaoq.shadowflow.biz.account.AccountService;
import io.github.zhoutaoq.shadowflow.biz.account.AccountSummary;
import io.github.zhoutaoq.shadowflow.biz.account.AccountTrendPoint;
import io.github.zhoutaoq.shadowflow.biz.account.AccountTrendService;
import io.github.zhoutaoq.shadowflow.biz.assets.AssetSettings;
import io.github.zhoutaoq.shadowflow.biz.assets.AssetStore;
import io.github.zhoutaoq.shadowflow.biz.auth.AuthContext;
import io.github.zhoutaoq.shadowflow.biz.model.ApiResponse;
import io.github.zhoutaoq.shadowflow.biz.watch.TradeSessions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 我的资产：用户名下所有资产的合集视图（创新功能）。
 *
 * <p>固定第一行「中国权益资产」= 所有账户的合集，数据全部来自
 * {@link AccountService#summary(long)} 的既有口径（当前总市值 = 持仓市值 + 可用金额，
 * 期初 = 各账户期初市值合计，盈亏 / 比例 / 当日收益照搬），不在本接口里另算一套。
 *
 * <p>其余行是手工资产项（默认 存款 / 债券 / 黄金）：期初与当前市值用户自己填，
 * 盈亏 = 当前市值 − 期初、收益率 = 盈亏 / 期初、占比 = 市值 / 全部资产市值；
 * 「每日盈亏」靠每日市值快照（看页面时顺手落一份）与最近一个非当日快照相减，
 * 还没有历史快照时如实显示 —。
 *
 * <p>页面所有登录用户都能看自己的资产；保存（增删改手工项）按创新功能的
 * 统一门槛卡 VIP 与超管 —— 资产数据按用户隔离，看到的永远是自己的。
 */
@RestController
@RequestMapping("/api/assets")
public class AssetController {

    /** 权益资产行的固定名称（需求口径：所有账户合集） */
    private static final String EQUITY_NAME = "中国权益资产";
    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final AssetStore store;
    private final AccountService accounts;
    private final AccountTrendService trends;

    public AssetController(AssetStore store, AccountService accounts, AccountTrendService trends) {
        this.store = store;
        this.accounts = accounts;
        this.trends = trends;
    }

    /** 资产总览：权益行（实时）+ 手工行（配置）+ 合计；顺手落一份当日手工项快照 */
    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary() {
        long userId = requireUserId();
        AccountSummary equity = accounts.summary(userId);
        AssetSettings cfg = store.snapshot(userId);
        String today = TradeSessions.nowCn().format(YMD);
        Map<String, BigDecimal> prev = store.previousValues(userId, today);

        // 占比的分母：全部资产（权益 + 手工）的当前市值
        BigDecimal totalMv = equity.getTotalValue() == null ? BigDecimal.ZERO : equity.getTotalValue();
        for (AssetSettings.AssetItem r : cfg.getItems()) {
            totalMv = totalMv.add(nz(r.getMarketValue()));
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> equityRow = row(EQUITY_NAME, "equity",
                nz(equity.getInitValue()), nz(equity.getTotalValue()),
                nz(equity.getTotalProfit()), equity.getTotalProfitPercent(),
                equity.isDayStarted() ? nz(equity.getDayProfit()) : BigDecimal.ZERO,
                weight(nz(equity.getTotalValue()), totalMv));
        equityRow.put("includeInPie", cfg.getEquityInPie() == null ? Boolean.TRUE : cfg.getEquityInPie());
        rows.add(equityRow);
        Map<String, BigDecimal> todayValues = new LinkedHashMap<>();
        for (AssetSettings.AssetItem r : cfg.getItems()) {
            BigDecimal mv = nz(r.getMarketValue());
            todayValues.put(r.getName(), mv);
            BigDecimal prevV = prev == null ? null : prev.get(r.getName());
            BigDecimal daily = prevV == null ? null : mv.subtract(prevV);
            Map<String, Object> manualRow = row(r.getName(), "manual", nz(r.getInitial()), mv,
                    mv.subtract(nz(r.getInitial())), percentOf(mv.subtract(nz(r.getInitial())), r.getInitial()),
                    daily, weight(mv, totalMv));
            manualRow.put("includeInPie", r.getIncludeInPie() == null ? Boolean.TRUE : r.getIncludeInPie());
            rows.add(manualRow);
        }
        // 每日盈亏的昨日基准取完再落当日快照：同一天的多次刷新只覆盖同一条。
        // 权益行同样按天落（需求：盈亏每日记录落文件，明细页按天看的就是这份记录）
        store.recordSnapshot(userId, todayValues);
        store.recordEquitySnapshot(userId, new AssetSettings.EquitySnapshot(today,
                nz(equity.getInitValue()), nz(equity.getTotalValue()), nz(equity.getTotalProfit())));

        BigDecimal sumInitial = nz(equity.getInitValue());
        BigDecimal sumProfit = nz(equity.getTotalProfit());
        // 权益行的每日盈亏恒有值（未开盘按 0），合计恒可给数
        BigDecimal sumDaily = equity.isDayStarted() ? nz(equity.getDayProfit()) : BigDecimal.ZERO;
        for (Map<String, Object> row : rows.subList(1, rows.size())) {
            sumInitial = sumInitial.add((BigDecimal) row.get("initial"));
            sumProfit = sumProfit.add((BigDecimal) row.get("profit"));
            BigDecimal d = (BigDecimal) row.get("dailyProfit");
            if (d != null) {
                sumDaily = sumDaily.add(d);
            }
        }
        Map<String, Object> total = row("合计", "total", sumInitial, totalMv, sumProfit,
                percentOf(sumProfit, sumInitial), sumDaily, BigDecimal.valueOf(100));
        // 负债：信用卡 = 初始额度 − 当前额度，一般负债 = 直接填的金额；负差额按 0 计
        BigDecimal totalDebt = BigDecimal.ZERO;
        for (AssetSettings.LiabilityItem l : cfg.getLiabilities()) {
            totalDebt = totalDebt.add(liabilityDebt(l));
        }
        // 合计行同样按天落盘（需求：合计保存每天的结果），明细与走势同权益行一个口径；
        // 带上当日总负债，净资产按天明细与走势直接由此派生
        store.recordTotalSnapshot(userId, new AssetSettings.TotalSnapshot(today, sumInitial, totalMv, sumProfit, totalDebt));
        List<Map<String, Object>> liabilityRows = new ArrayList<>();
        for (AssetSettings.LiabilityItem l : cfg.getLiabilities()) {
            BigDecimal debt = liabilityDebt(l);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", l.getName());
            m.put("type", "credit".equals(l.getType()) ? "credit" : "general");
            m.put("initialLimit", nz(l.getInitialLimit()));
            m.put("currentLimit", nz(l.getCurrentLimit()));
            m.put("amount", nz(l.getAmount()));
            m.put("debt", debt);
            m.put("weight", weight(debt, totalDebt));
            m.put("includeInPie", l.getIncludeInPie() == null ? Boolean.TRUE : l.getIncludeInPie());
            liabilityRows.add(m);
        }
        Map<String, Object> liabilityTotal = new LinkedHashMap<>();
        liabilityTotal.put("name", "负债合计");
        liabilityTotal.put("debt", totalDebt);
        liabilityTotal.put("weight", totalDebt.signum() > 0 ? BigDecimal.valueOf(100) : null);

        BigDecimal netAssets = totalMv.subtract(totalDebt);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalAssets", totalMv);
        summary.put("totalInitial", sumInitial);
        summary.put("totalLiabilities", totalDebt);
        summary.put("netAssets", netAssets);
        summary.put("netProfit", sumProfit);
        summary.put("totalReturnRate", percentOf(sumProfit, sumInitial));
        summary.put("netAssetsReturnRate", percentOf(sumProfit, netAssets));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", rows);
        data.put("total", total);
        data.put("liabilities", liabilityRows);
        data.put("liabilityTotal", liabilityTotal);
        data.put("summary", summary);
        data.put("equityInPie", cfg.getEquityInPie() == null ? Boolean.TRUE : cfg.getEquityInPie());
        data.put("dayStarted", equity.isDayStarted());
        return ApiResponse.ok(data);
    }

    /** 保存手工资产项（整份覆盖）：权益行不在提交里，丢了也会按内置补回来 */
    @PutMapping("/items")
    public ApiResponse<Map<String, Object>> save(@RequestBody(required = false) Map<String, Object> body) {
        requireVipOrAdmin();
        long userId = requireUserId();
        List<AssetSettings.AssetItem> items = new ArrayList<>();
        if (body != null && body.get("items") instanceof List) {
            for (Object o : (List<?>) body.get("items")) {
                if (!(o instanceof Map)) {
                    continue;
                }
                Map<?, ?> m = (Map<?, ?>) o;
                items.add(new AssetSettings.AssetItem(
                        m.get("name") == null ? null : String.valueOf(m.get("name")),
                        decimal(m.get("initial")), decimal(m.get("marketValue")),
                        bool(m.get("includeInPie"))));
            }
        }
        Boolean equityInPie = body == null ? null : bool(body.get("equityInPie"));
        store.updateItems(userId, items, equityInPie);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", store.snapshot(userId).getItems());
        return ApiResponse.ok(data, "已保存并生效");
    }

    /** 保存负债项（整份覆盖）：信用卡传 initialLimit/currentLimit，一般负债传 amount */
    @PutMapping("/liabilities")
    public ApiResponse<Map<String, Object>> saveLiabilities(@RequestBody(required = false) Map<String, Object> body) {
        requireVipOrAdmin();
        long userId = requireUserId();
        List<AssetSettings.LiabilityItem> items = new ArrayList<>();
        if (body != null && body.get("liabilities") instanceof List) {
            for (Object o : (List<?>) body.get("liabilities")) {
                if (!(o instanceof Map)) {
                    continue;
                }
                Map<?, ?> m = (Map<?, ?>) o;
                items.add(new AssetSettings.LiabilityItem(
                        m.get("name") == null ? null : String.valueOf(m.get("name")),
                        m.get("type") == null ? null : String.valueOf(m.get("type")),
                        decimal(m.get("initialLimit")), decimal(m.get("currentLimit")), decimal(m.get("amount")),
                        bool(m.get("includeInPie"))));
            }
        }
        store.updateLiabilities(userId, items);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("liabilities", store.snapshot(userId).getLiabilities());
        return ApiResponse.ok(data, "已保存并生效");
    }

    /**
     * 按天明细：{@code type=equity} 给权益行每日快照（落盘值原样返回，不实时重算）；
     * {@code type=manual} + {@code name} 给该手工项的变更明细（一天多次改只留当天最后一次）。
     */
    @GetMapping("/history")
    public ApiResponse<List<Map<String, Object>>> history(@RequestParam("type") String type,
                                                          @RequestParam(value = "name", required = false) String name) {
        long userId = requireUserId();
        List<Map<String, Object>> rows = new ArrayList<>();
        if ("equity".equals(type)) {
            for (AssetSettings.EquitySnapshot s : store.equityHistory(userId)) {
                rows.add(historyRow(s.getDate(), "equity", nz(s.getInitial()), nz(s.getTotalValue()),
                        nz(s.getProfit())));
            }
        } else if ("total".equals(type)) {
            for (AssetSettings.TotalSnapshot s : store.totalHistory(userId)) {
                rows.add(historyRow(s.getDate(), "total", nz(s.getInitial()), nz(s.getTotalValue()),
                        nz(s.getProfit())));
            }
        } else if ("net".equals(type)) {
            for (AssetSettings.TotalSnapshot s : store.totalHistory(userId)) {
                rows.add(historyRow(s.getDate(), "net", nz(s.getInitial()),
                        nz(s.getTotalValue()).subtract(nz(s.getLiabilities())), nz(s.getProfit())));
            }
        } else if ("manual".equals(type)) {
            for (AssetSettings.ChangeRecord r : store.changeHistory(userId, name)) {
                rows.add(historyRow(r.getDate(), "manual", nz(r.getInitial()), nz(r.getMarketValue()),
                        nz(r.getMarketValue()).subtract(nz(r.getInitial()))));
            }
        }
        return ApiResponse.ok(rows);
    }

    /**
     * 补某一天的资产快照：权益行取该日各账户走势最后一个点合计（收盘值），
     * 手工项与负债取当前配置，合计行由两者相加派生。只补今天之前的日期，
     * 页面没被访问的那天靠这个把快照补回来。
     */
    @PostMapping("/backfill")
    public ApiResponse<Map<String, Object>> backfill(@RequestParam("date") String date) {
        requireVipOrAdmin();
        long userId = requireUserId();
        String day = parseBackfillDate(date);
        BigDecimal equityInit = BigDecimal.ZERO;
        BigDecimal equityValue = BigDecimal.ZERO;
        for (Account a : accounts.listAccounts(userId)) {
            equityInit = equityInit.add(nz(a.getInitValue()));
            List<AccountTrendPoint> points = trends.series(userId, a.getId(), day);
            equityValue = equityValue.add(points.isEmpty()
                    ? nz(a.getCash()) : nz(points.get(points.size() - 1).getTotalValue()));
        }
        if (equityValue.signum() <= 0) {
            throw new IllegalArgumentException("该日没有账户走势数据，补不了");
        }
        AssetSettings cfg = store.snapshot(userId);
        Map<String, BigDecimal> values = new LinkedHashMap<>();
        BigDecimal manualInit = BigDecimal.ZERO;
        BigDecimal manualValue = BigDecimal.ZERO;
        for (AssetSettings.AssetItem r : cfg.getItems()) {
            BigDecimal mv = nz(r.getMarketValue());
            values.put(r.getName(), mv);
            manualInit = manualInit.add(nz(r.getInitial()));
            manualValue = manualValue.add(mv);
        }
        BigDecimal debt = BigDecimal.ZERO;
        for (AssetSettings.LiabilityItem l : cfg.getLiabilities()) {
            debt = debt.add(liabilityDebt(l));
        }
        store.recordSnapshot(userId, day, values);
        store.recordEquitySnapshot(userId, new AssetSettings.EquitySnapshot(day, equityInit, equityValue,
                equityValue.subtract(equityInit)));
        BigDecimal totalInit = equityInit.add(manualInit);
        BigDecimal totalValue = equityValue.add(manualValue);
        store.recordTotalSnapshot(userId, new AssetSettings.TotalSnapshot(day, totalInit, totalValue,
                totalValue.subtract(totalInit), debt));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("date", day);
        data.put("equityValue", equityValue);
        data.put("totalValue", totalValue);
        return ApiResponse.ok(data, "已补齐 " + day + " 的快照");
    }

    /* ---------------- 组装与工具 ---------------- */

    /** 按天明细的一行：字段名 date 对应页面按日期聚合，不沿用总览行的 name */
    private static Map<String, Object> historyRow(String date, String type, BigDecimal initial,
                                                  BigDecimal marketValue, BigDecimal profit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("date", date);
        m.put("type", type);
        m.put("initial", initial);
        m.put("marketValue", marketValue);
        m.put("profit", profit);
        return m;
    }

    /** 一行资产的展示字段：盈亏 = 当前 − 期初，收益率 = 盈亏 / 期初，占比由调用方算好传入 */
    private static Map<String, Object> row(String name, String type, BigDecimal initial,
                                           BigDecimal marketValue, BigDecimal profit,
                                           BigDecimal profitRate, BigDecimal dailyProfit, BigDecimal weight) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("type", type);
        m.put("initial", initial);
        m.put("marketValue", marketValue);
        m.put("profit", profit);
        m.put("profitRate", profitRate);
        m.put("dailyProfit", dailyProfit);
        m.put("weight", weight);
        return m;
    }

    /** 单个负债项的负债金额：信用卡取额度差（不低于 0），一般负债取登记金额 */
    private static BigDecimal liabilityDebt(AssetSettings.LiabilityItem l) {
        if ("credit".equals(l.getType())) {
            BigDecimal diff = nz(l.getInitialLimit()).subtract(nz(l.getCurrentLimit()));
            return diff.signum() < 0 ? BigDecimal.ZERO : diff;
        }
        return nz(l.getAmount());
    }

    /** 占比（%）：分母非正时给 null，页面显示 — */
    private static BigDecimal weight(BigDecimal mv, BigDecimal totalMv) {
        if (totalMv.signum() <= 0) {
            return null;
        }
        return mv.multiply(BigDecimal.valueOf(100)).divide(totalMv, 2, BigDecimal.ROUND_HALF_UP);
    }

    /** 收益率（%）：期初为 0（没填）时给 null，不硬凑出一个无穷大 */
    private static BigDecimal percentOf(BigDecimal profit, BigDecimal initial) {
        if (initial == null || initial.signum() <= 0) {
            return null;
        }
        return profit.multiply(BigDecimal.valueOf(100)).divide(initial, 2, BigDecimal.ROUND_HALF_UP);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static Boolean bool(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        String s = String.valueOf(v).trim();
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) {
            return Boolean.FALSE;
        }
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) {
            return Boolean.TRUE;
        }
        return null;
    }

    private static BigDecimal decimal(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 补数日期：只认今天之前的 yyyy-MM-dd */
    private static String parseBackfillDate(String raw) {
        String day = raw == null ? "" : raw.trim();
        LocalDate d;
        try {
            d = LocalDate.parse(day, YMD);
        } catch (Exception e) {
            throw new IllegalArgumentException("补数日期请按 2026-12-29 这样的日期填写");
        }
        if (!d.isBefore(TradeSessions.nowCn().toLocalDate())) {
            throw new IllegalArgumentException("只能补今天之前的日期");
        }
        return day;
    }

    private static long requireUserId() {
        long userId = AuthContext.currentUserId();
        if (userId <= 0) {
            throw new IllegalArgumentException("请先登录");
        }
        return userId;
    }

    /** 创新功能的写操作门槛：页面人人可看，保存仅 VIP 与超管 */
    private static void requireVipOrAdmin() {
        if (!AuthContext.isVipOrAdmin()) {
            throw new IllegalArgumentException("创新功能仅对 VIP 开放，如需使用请联系超管开通");
        }
    }
}
