package io.github.zhoutaoq.shadowflow.biz.assets;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「我的资产」的一份配置（每用户一份，页面提交与落盘共用）。
 *
 * <p>资产项分两类：
 * <ul>
 *   <li><b>中国权益资产</b>（代码内置，不在本配置里）—— 所有账户的合集，
 *       期初 / 总市值 / 盈亏全部从 {@code AccountService.summary(userId)} 实时算，页面只读；</li>
 *   <li><b>手工资产项</b>（{@link AssetItem}，默认给 存款 / 债券 / 黄金）——
 *       用户只填期初与当前市值，盈亏 / 收益率 / 占比按算式出。</li>
 * </ul>
 *
 * <p>{@link DaySnapshot} 是手工项的每日市值快照：手工项没有行情，「每日盈亏」
 * 只能拿当前市值与最近一个非当日快照相减，快照在每次看页面时顺手落一份。
 */
public class AssetSettings {

    /** 手工资产项 */
    private List<AssetItem> items = new ArrayList<>();

    /** 手工项每日市值快照，按日期升序，超期裁剪 */
    private List<DaySnapshot> snapshots = new ArrayList<>();

    /** 权益行每日快照：页面每次查看落当日一条（同日覆盖），盈亏明细按天看的就是它 */
    private List<EquitySnapshot> equitySnapshots = new ArrayList<>();

    /** 合计行每日快照：全部资产（权益 + 手工）当天的期初 / 总市值 / 总盈亏，供合计明细与走势 */
    private List<TotalSnapshot> totalSnapshots = new ArrayList<>();

    /** 手工项人为变更记录：按「日期 + 名称」合并，一天改多次只留当天最后一次 */
    private List<ChangeRecord> changeLog = new ArrayList<>();

    public List<AssetItem> getItems() {
        return items;
    }

    public void setItems(List<AssetItem> items) {
        this.items = items == null ? new ArrayList<>() : items;
    }

    public List<DaySnapshot> getSnapshots() {
        return snapshots;
    }

    public void setSnapshots(List<DaySnapshot> snapshots) {
        this.snapshots = snapshots == null ? new ArrayList<>() : snapshots;
    }

    public List<EquitySnapshot> getEquitySnapshots() {
        return equitySnapshots;
    }

    public void setEquitySnapshots(List<EquitySnapshot> equitySnapshots) {
        this.equitySnapshots = equitySnapshots == null ? new ArrayList<>() : equitySnapshots;
    }

    public List<TotalSnapshot> getTotalSnapshots() {
        return totalSnapshots;
    }

    public void setTotalSnapshots(List<TotalSnapshot> totalSnapshots) {
        this.totalSnapshots = totalSnapshots == null ? new ArrayList<>() : totalSnapshots;
    }

    public List<ChangeRecord> getChangeLog() {
        return changeLog;
    }

    public void setChangeLog(List<ChangeRecord> changeLog) {
        this.changeLog = changeLog == null ? new ArrayList<>() : changeLog;
    }

    /** 一个手工资产项：名称即唯一键（重名后到让先到），金额只填两个 */
    public static class AssetItem {

        private String name;
        /** 期初（元） */
        private BigDecimal initial = BigDecimal.ZERO;
        /** 当前市值（元） */
        private BigDecimal marketValue = BigDecimal.ZERO;

        public AssetItem() {
        }

        public AssetItem(String name, BigDecimal initial, BigDecimal marketValue) {
            this.name = name;
            this.initial = initial;
            this.marketValue = marketValue;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public BigDecimal getInitial() {
            return initial;
        }

        public void setInitial(BigDecimal initial) {
            this.initial = initial;
        }

        public BigDecimal getMarketValue() {
            return marketValue;
        }

        public void setMarketValue(BigDecimal marketValue) {
            this.marketValue = marketValue;
        }
    }

    /** 一天的手工项市值快照：date = yyyy-MM-dd（北京时间），同日覆盖 */
    public static class DaySnapshot {

        private String date;
        /** 名称 → 当日市值 */
        private Map<String, BigDecimal> values = new LinkedHashMap<>();

        public DaySnapshot() {
        }

        public DaySnapshot(String date, Map<String, BigDecimal> values) {
            this.date = date;
            this.values = values;
        }

        public String getDate() {
            return date;
        }

        public void setDate(String date) {
            this.date = date;
        }

        public Map<String, BigDecimal> getValues() {
            return values;
        }

        public void setValues(Map<String, BigDecimal> values) {
            this.values = values == null ? new LinkedHashMap<>() : values;
        }
    }

    /** 权益行某一天的快照：三个值都来自当时的账户合集汇总，落盘后不再重算 */
    public static class EquitySnapshot {

        private String date;
        /** 当日的期初（各账户期初市值合计） */
        private BigDecimal initial = BigDecimal.ZERO;
        /** 当日的总市值（持仓市值 + 可用金额） */
        private BigDecimal totalValue = BigDecimal.ZERO;
        /** 当日的总盈亏（总市值 − 期初） */
        private BigDecimal profit = BigDecimal.ZERO;

        public EquitySnapshot() {
        }

        public EquitySnapshot(String date, BigDecimal initial, BigDecimal totalValue, BigDecimal profit) {
            this.date = date;
            this.initial = initial;
            this.totalValue = totalValue;
            this.profit = profit;
        }

        public String getDate() {
            return date;
        }

        public void setDate(String date) {
            this.date = date;
        }

        public BigDecimal getInitial() {
            return initial;
        }

        public void setInitial(BigDecimal initial) {
            this.initial = initial;
        }

        public BigDecimal getTotalValue() {
            return totalValue;
        }

        public void setTotalValue(BigDecimal totalValue) {
            this.totalValue = totalValue;
        }

        public BigDecimal getProfit() {
            return profit;
        }

        public void setProfit(BigDecimal profit) {
            this.profit = profit;
        }
    }

    /** 合计行某一天的快照：权益 + 手工全部资产当天的合计口径，落盘后不再重算 */
    public static class TotalSnapshot {

        private String date;
        /** 当日合计期初（权益期初 + 手工期初） */
        private BigDecimal initial = BigDecimal.ZERO;
        /** 当日合计总市值 */
        private BigDecimal totalValue = BigDecimal.ZERO;
        /** 当日合计总盈亏 */
        private BigDecimal profit = BigDecimal.ZERO;

        public TotalSnapshot() {
        }

        public TotalSnapshot(String date, BigDecimal initial, BigDecimal totalValue, BigDecimal profit) {
            this.date = date;
            this.initial = initial;
            this.totalValue = totalValue;
            this.profit = profit;
        }

        public String getDate() {
            return date;
        }

        public void setDate(String date) {
            this.date = date;
        }

        public BigDecimal getInitial() {
            return initial;
        }

        public void setInitial(BigDecimal initial) {
            this.initial = initial;
        }

        public BigDecimal getTotalValue() {
            return totalValue;
        }

        public void setTotalValue(BigDecimal totalValue) {
            this.totalValue = totalValue;
        }

        public BigDecimal getProfit() {
            return profit;
        }

        public void setProfit(BigDecimal profit) {
            this.profit = profit;
        }
    }

    /** 手工项的一次人为变更（按天合并后的形态）：记录当天最后一次提交的期初与市值 */
    public static class ChangeRecord {

        private String date;
        /** 资产项名称（唯一键） */
        private String name;
        private BigDecimal initial = BigDecimal.ZERO;
        private BigDecimal marketValue = BigDecimal.ZERO;

        public ChangeRecord() {
        }

        public ChangeRecord(String date, String name, BigDecimal initial, BigDecimal marketValue) {
            this.date = date;
            this.name = name;
            this.initial = initial;
            this.marketValue = marketValue;
        }

        public String getDate() {
            return date;
        }

        public void setDate(String date) {
            this.date = date;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public BigDecimal getInitial() {
            return initial;
        }

        public void setInitial(BigDecimal initial) {
            this.initial = initial;
        }

        public BigDecimal getMarketValue() {
            return marketValue;
        }

        public void setMarketValue(BigDecimal marketValue) {
            this.marketValue = marketValue;
        }
    }
}
