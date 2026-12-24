package io.github.zhoutaoq.shadowflow.biz.watch;

import java.util.ArrayList;
import java.util.List;

/**
 * 板块监控的一份配置（页面提交与落盘都用它）。
 *
 * <p>板块监控是<b>系统级单份</b>配置（超管在「系统管理 → 板块监控」页维护），
 * 不像盯盘那样每人一份；落盘在 {@code ./data/watch/board-watch.json}，由 {@link BoardWatchStore} 读写。
 *
 * <p><b>刻意不在这里校验板块的个股数量</b>：需求是「数量不在 2-6 的板块忽略不监控，
 * 运行时补齐到范围内再实时开始」，数量过滤发生在引擎每轮读取时（见 {@link BoardWatchTask}）——
 * 配置里把不达标的板块原样保留，补齐才有"自动开始"可言，存的时候就拦掉反而做不到。
 */
public class BoardWatchSettings {

    /** 板块监控总开关：关掉后调度直接停，不再查行情 */
    private boolean enabled = false;

    /** 轮询间隔（秒）：每轮跑完再计下一轮 */
    private long intervalSeconds = 10;

    /**
     * 「1 分钟涨速」异动的判定阈值（%，绝对值）：1 分钟涨/跌速达到它的个股凑够只数才推板块异动。
     * 窗口固定 1 分钟（引擎里的常量），不随轮询间隔缩放。
     */
    private double speedPercent = 1.5;

    /**
     * 涨速异动的最少只数：需求原文「板块中超过 2 只个股……」，即至少 3 只同时超标才推。
     */
    private int speedMinCount = 3;

    /** 同一板块同一类异动的通知冷却（分钟）：冷却期内不重复推，防止持续超标时逐轮刷屏 */
    private int cooldownMinutes = 5;

    /** 板块列表 */
    private List<Board> boards = new ArrayList<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getIntervalSeconds() {
        return intervalSeconds;
    }

    public void setIntervalSeconds(long intervalSeconds) {
        this.intervalSeconds = intervalSeconds;
    }

    public double getSpeedPercent() {
        return speedPercent;
    }

    public void setSpeedPercent(double speedPercent) {
        this.speedPercent = speedPercent;
    }

    public int getSpeedMinCount() {
        return speedMinCount;
    }

    public void setSpeedMinCount(int speedMinCount) {
        this.speedMinCount = speedMinCount;
    }

    public int getCooldownMinutes() {
        return cooldownMinutes;
    }

    public void setCooldownMinutes(int cooldownMinutes) {
        this.cooldownMinutes = cooldownMinutes;
    }

    public List<Board> getBoards() {
        return boards;
    }

    public void setBoards(List<Board> boards) {
        this.boards = boards == null ? new ArrayList<>() : boards;
    }

    /** 一个板块：名字只是展示与冷却键用，个股才是监控对象 */
    public static class Board {

        private String name;
        private List<StockRef> stocks = new ArrayList<>();

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public List<StockRef> getStocks() {
            return stocks;
        }

        public void setStocks(List<StockRef> stocks) {
            this.stocks = stocks == null ? new ArrayList<>() : stocks;
        }
    }

    /** 板块名单里的一只股票：代码必填，名称只是展示用（缺了按名录补） */
    public static class StockRef {

        private String code;
        private String name;

        public StockRef() {
        }

        public StockRef(String code, String name) {
            this.code = code;
            this.name = name;
        }

        public String getCode() {
            return code;
        }

        public void setCode(String code) {
            this.code = code;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }
}
