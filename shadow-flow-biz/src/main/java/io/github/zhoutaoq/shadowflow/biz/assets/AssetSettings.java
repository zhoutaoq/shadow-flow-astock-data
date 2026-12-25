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
}
