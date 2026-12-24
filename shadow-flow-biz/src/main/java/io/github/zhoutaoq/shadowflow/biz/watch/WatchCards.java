package io.github.zhoutaoq.shadowflow.biz.watch;

import io.github.zhoutaoq.shadowflow.notify.support.NotifyText;

import java.math.BigDecimal;
import java.util.List;

/**
 * 盯盘推送消息的<b>卡片排版</b>（v1.6.3 起，v1.6.4 改整卡染色 + 整卡跳转）：
 * 把一次告警渲染成钉钉卡片的正文。
 *
 * <p>排版口径（详见 docs/design/req5-告警消息样式改版.md）：
 * <ul>
 *   <li><b>整卡染色</b>：涨红跌绿不是靠一个小三角，而是整张卡片的文字都用方向色 ——
 *       钉钉 markdown 支持 {@code <font color>}，这里逐行包裹，
 *       数值缺失（—）的行退成中性灰（不标色）；</li>
 *   <li>标题行 = 方向标记 + 名称 + 动作短语，加粗；</li>
 *   <li>关键数字一行一条；<b>正文里不再放链接行</b> ——
 *       跳转由整卡承载（见 {@code NotifyMessage.link}）：点卡片任意位置都跳，
 *       不用在正文里挂一串候选让人挑；</li>
 *   <li>措辞分档沿用 {@link PriceWatchTask#phraseFor}，这里只管排版不改措辞。</li>
 * </ul>
 *
 * <p><b>为什么颜色写在这里而不是调用方</b>：颜色是排版的一部分，
 * 且「哪行该标色、哪行该退灰」与文案结构绑在一起，散到调用方必然走样。
 *
 * <p><b>本类是推送页（手动实时推送）与盯盘任务（自动告警）共用的唯一出口</b>，
 * 两边渲染出的卡片必须长得一模一样 —— 改排版只改这里。
 */
public final class WatchCards {

    private WatchCards() {
    }

    /** 涨（红）：国内行情约定，涨用红 */
    public static final String UP = "#E02020";
    /** 跌（绿）：国内行情约定，跌用绿 */
    public static final String DOWN = "#12A150";
    /** 中性灰：平盘、或数值缺失不知道方向时用（不标色） */
    public static final String FLAT = "#8A8F99";

    /** 方向标记（波动用三角、封板用圆点），配合整卡颜色一起表达方向 */
    public static final String UP_TRI = "🔺";
    public static final String DOWN_TRI = "🔻";
    public static final String UP_DOT = "🔴";
    public static final String DOWN_DOT = "🟢";
    /** 开板：既不是涨也不是跌的状态，用中性标记 */
    public static final String OPEN_DOT = "⭕";
    /** 平盘 */
    public static final String FLAT_DOT = "⚪";

    /**
     * 整行染色：产出的必须是 {@code <font color="#E02020">…</font>}，引号是普通双引号。
     *
     * <p><b>曾经踩过的坑</b>：这里一度写成转义引号（{@code <font color=\"…\">}），
     * 后果是钉钉把整个标签当成普通文字原样吐出来 —— 收件人看到的是一堆带斜杠的
     * 源码文本，既没有颜色也没有排版。钉钉 markdown 只认标准 HTML 属性写法，
     * 颜色值用十六进制（不认 {@code red} 这种英文名，手机上会掉色）。
     */
    public static String paint(String color, String text) {
        return "<font color=\"" + color + "\">" + text + "</font>";
    }

    /** 标题行：加粗 + 方向色（卡片正文的第一行，也是会话里最显眼的一行） */
    private static String head(String color, String text) {
        return "**" + paint(color, text) + "**";
    }

    /** 无值占位（—），按中性色渲染 —— 不知道方向就不标方向色 */
    private static String dash(String color, String text) {
        return text == null || text.trim().isEmpty() ? paint(FLAT, "—") : paint(color, text);
    }

    /**
     * 卡片正文里的换行符。
     *
     * <p><b>这里用 {@code <br>} 而不是 {@code \n}，是钉钉的硬约束</b>：钉钉 markdown
     * 只支持语法的子集，正文里的 {@code \n} 会被折叠、连续空格被并成一个，列表 {@code - }
     * 在窄屏手机上缩进错乱。只有 {@code <br>} 能保证「每条数据独占一行」。
     */
    private static final String BR = "<br>";

    /**
     * 行情快照卡片（推送页手动推送用）：不动告警口径，把当下的行情摆出来。
     *
     * @param color  整卡颜色（涨 {@link #UP} / 跌 {@link #DOWN} / 平 {@link #FLAT}）
     * @param pctText 涨跌幅文本（不含 % 号，null 显示 —）
     */
    public static String snapshot(String name, String color, String priceText, String pctText,
                                  String preCloseText, String highText, String lowText,
                                  String volText, String amtText, String timeText) {
        String dot = FLAT.equals(color) ? FLAT_DOT : (UP.equals(color) ? UP_TRI : DOWN_TRI);
        StringBuilder sb = new StringBuilder();
        sb.append(head(color, dot + " " + name + " 行情快照")).append("\n\n");
        sb.append(paint(color, "现价：" + yuan(priceText)
                + "（涨跌幅 " + pctWord(pctText) + "）")).append(BR);
        sb.append(paint(color, "昨收：" + yuan(preCloseText)
                + "　最高 " + (highText == null ? "—" : highText)
                + "　最低 " + (lowText == null ? "—" : lowText))).append(BR);
        if (volText != null || amtText != null) {
            sb.append(paint(color, "今日：" + (volText == null ? "—" : volText)
                    + " / " + (amtText == null ? "—" : amtText))).append(BR);
        }
        if (timeText != null && !timeText.trim().isEmpty()) {
            sb.append(paint(color, "行情时间：" + timeText)).append(BR);
        }
        return sb.toString();
    }

    /**
     * 波动告警卡片。
     *
     * @param up        方向（true = 涨）
     * @param action    动作短语（phraseFor 的结果，如「短线快速拉升」）
     * @param mainSec   命中规则的过去时长（秒）
     * @param spanPct   累计涨跌幅（带符号文本，不含 % 号；null 显示 —）
     * @param priceText 现价文本（两位小数，null 显示 —）
     * @param todayPct  当前涨跌幅文本（不含 % 号，null 显示 —）
     * @param volText   拉升成交量文本（无基线传 null，该行省略）
     * @param amtText   拉升成交额文本（无基线传 null，该行省略）
     */
    public static String fluctuation(String name, boolean up, String action,
                                     long mainSec, String spanPct, String priceText, String todayPct,
                                     String volText, String amtText) {
        String color = up ? UP : DOWN;
        String dot = up ? UP_TRI : DOWN_TRI;
        StringBuilder sb = new StringBuilder();
        sb.append(head(color, dot + " " + name + " " + action)).append("\n\n");
        // 累计涨跌幅与当前涨跌幅各自独立取缺失：缺哪个哪个退灰，不影响另一行
        sb.append(paint(spanPct == null ? FLAT : color,
                "过去 " + mainSec + "s：" + (up ? "涨幅 " : "跌幅 ")
                        + (spanPct == null ? "—" : pctWord(spanPct)))).append(BR);
        sb.append(paint(color, "现价：" + yuan(priceText)))
                .append(paint(todayPct == null ? FLAT : color,
                        "（当前涨跌幅 " + pctWord(todayPct) + "）")).append(BR);
        if (volText != null || amtText != null) {
            StringBuilder line = new StringBuilder("拉升");
            if (volText != null) {
                line.append("成交量：").append(volText);
                if (amtText != null) {
                    line.append(" / ");
                }
            }
            if (amtText != null) {
                line.append("成交额：").append(amtText);
            }
            sb.append(paint(color, line.toString())).append(BR);
        }
        return sb.toString();
    }

    /**
     * 封板 / 开板卡片。
     *
     * @param state  {@link PriceWatchTask#LIMIT_UP} / {@link PriceWatchTask#LIMIT_DOWN}
     * @param closed true = 刚封上板，false = 刚打开板（开板是中性事件，整卡退灰）
     */
    public static String limit(String name, int state, boolean closed, String priceText,
                               String todayPct, String windowVol, String windowAmt,
                               String totalAmt) {
        boolean up = state == PriceWatchTask.LIMIT_UP;
        String word = up
                ? (closed ? "涨停" : "打开涨停")
                : (closed ? "跌停" : "打开跌停");
        // 开板没有方向可言：红绿都不合适，整卡退中性
        String color = closed ? (up ? UP : DOWN) : FLAT;
        String dot = closed ? (up ? UP_DOT : DOWN_DOT) : OPEN_DOT;
        StringBuilder sb = new StringBuilder();
        sb.append(head(color, dot + " " + name + " " + word)).append("\n\n");
        sb.append(paint(color, "现价：" + yuan(priceText)))
                .append(paint(todayPct == null ? FLAT : color,
                        "（涨跌幅 " + pctWord(todayPct) + "）")).append(BR);
        sb.append(paint(color, "本窗口：" + (windowVol == null ? "—" : windowVol)
                + " / " + (windowAmt == null ? "—" : windowAmt))).append(BR);
        sb.append(paint(color, "总成交额：" + (totalAmt == null ? "—" : totalAmt))).append(BR);
        return sb.toString();
    }

    /**
     * 涨跌停放量卡片。
     *
     * @param timesText 放大倍数文本（如「20.0 倍」）；上区间取不到传 null
     */
    public static String surge(String name, int state, String priceText, String todayPct,
                               String curAmt, String prevAmt, String timesText, String volText) {
        boolean up = state == PriceWatchTask.LIMIT_UP;
        String color = up ? UP : DOWN;
        StringBuilder sb = new StringBuilder();
        sb.append(head(color, (up ? UP_DOT : DOWN_DOT) + " " + name + " "
                + (up ? "涨停" : "跌停") + "放量")).append("\n\n");
        StringBuilder line = new StringBuilder("本区间成交额：").append(curAmt == null ? "—" : curAmt);
        if (prevAmt != null) {
            line.append("（上区间 ").append(prevAmt);
            if (timesText != null) {
                line.append("，放大 ").append(timesText);
            }
            line.append('）');
        }
        sb.append(paint(color, line.toString())).append(BR);
        sb.append(paint(color, "本区间成交量：" + (volText == null ? "—" : volText))).append(BR);
        sb.append(paint(color, "现价：" + yuan(priceText)))
                .append(paint(todayPct == null ? FLAT : color,
                        "（涨跌幅 " + pctWord(todayPct) + "）")).append(BR);
        return sb.toString();
    }

    /* ============ 板块异动（BoardWatchTask 专用） ============ */

    /** 配置变更卡片：把当前生效的整份板块监控配置打包推送 */
    public static String boardConfig(BoardWatchSettings s) {
        StringBuilder sb = new StringBuilder();
        sb.append(head(FLAT, "⚙️ 板块监控配置已更新")).append("\n\n");
        sb.append(paint(FLAT, "状态：" + (s.isEnabled() ? "运行中" : "已停用"))).append(BR);
        String pct = BigDecimal.valueOf(s.getSpeedPercent()).stripTrailingZeros().toPlainString();
        sb.append(paint(FLAT, "1 分钟涨/跌速：≥ " + pct + "% 且至少 " + s.getSpeedMinCount() + " 只")).append(BR);
        sb.append(paint(FLAT, "同类通知冷却：" + s.getCooldownMinutes() + " 分钟")).append(BR);
        int total = 0;
        for (BoardWatchSettings.Board b : s.getBoards()) {
            total += b.getStocks().size();
        }
        sb.append(paint(FLAT, "板块（" + s.getBoards().size() + " 个，" + total + " 只）：")).append(BR);
        if (s.getBoards().isEmpty()) {
            sb.append(paint(FLAT, "尚未配置板块")).append(BR);
        } else {
            for (BoardWatchSettings.Board b : s.getBoards()) {
                StringBuilder names = new StringBuilder();
                for (BoardWatchSettings.StockRef r : b.getStocks()) {
                    if (names.length() > 0) {
                        names.append("、");
                    }
                    names.append(r.getName() == null || r.getName().trim().isEmpty()
                            ? r.getCode() : r.getName().trim()).append("(").append(r.getCode()).append(")");
                }
                sb.append(paint(FLAT, b.getName() + "：" + (names.length() == 0 ? "—" : names))).append(BR);
            }
        }
        return sb.toString();
    }

    /**
     * 板块异动卡片：板块里有票刚封上涨停 / 跌停板。
     *
     * <p>整卡方向取占多的那一侧（涨跌停并存时涨优先，口径在调用方）；
     * 正文除了封板清单，还附<b>全板块个股行情行</b> —— 需求要求"说明具体个股涨跌情况"，
     * 板块维度的通知只给触发行看不到全貌。
     *
     * @param summaryText 卡片标题里的量词短语（如「2 只涨停」「3 只封板」）
     * @param sealedText  封板清单行（「刚封涨停：名称(代码)、…」），由调用方拼好
     */
    public static String boardLimit(String board, boolean up, String summaryText,
                                    String sealedText, List<String> boardLines) {
        String color = up ? UP : DOWN;
        String dot = up ? UP_DOT : DOWN_DOT;
        StringBuilder sb = new StringBuilder();
        sb.append(head(color, dot + " " + board + " 板块异动：" + summaryText)).append("\n\n");
        sb.append(paint(color, sealedText)).append(BR);
        appendBoard(sb, color, boardLines);
        return sb.toString();
    }

    /** 板块异动卡片：板块内凑够只数的个股 1 分钟涨/跌速超过阈值，逐只一行涨速 */
    public static String boardSpeed(String board, boolean up, int hitCount,
                                    String percentText, List<String> hitLines) {
        String color = up ? UP : DOWN;
        StringBuilder sb = new StringBuilder();
        sb.append(head(color, (up ? UP_TRI : DOWN_TRI) + " " + board + " 板块异动："
                + hitCount + " 只 1 分钟" + (up ? "涨速" : "跌速") + "超 " + percentText + "%")).append("\n\n");
        for (String line : hitLines) {
            sb.append(line).append(BR);
        }
        return sb.toString();
    }

    /**
     * 板块异动卡片：板块里有票炸板且回落/拉升超线。
     *
     * <p>涨停炸是回落、跌停炸是回升，同一张卡里两种都可能出现 —— 没有单一方向可言，
     * 整卡退中性灰（与「打开板」同一口径），方向由各行自己带。
     */
    public static String boardBreak(String board, List<String> breakLines) {
        StringBuilder sb = new StringBuilder();
        sb.append(head(FLAT, OPEN_DOT + " " + board + " 板块异动：炸板")).append("\n\n");
        for (String line : breakLines) {
            sb.append(line).append(BR);
        }
        return sb.toString();
    }

    /** 板块全景小节：逐只一行行情；没票（全停牌）时整段省略 */
    private static void appendBoard(StringBuilder sb, String color, List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return;
        }
        sb.append(paint(color, "板块全景（" + lines.size() + " 只）：")).append(BR);
        for (String line : lines) {
            sb.append(line).append(BR);
        }
    }

    /** 一行个股行情：名称(代码) 现价 涨跌幅，按涨跌幅符号染色，缺值退灰 */
    public static String quoteLine(String name, String code, String priceText, String pctText) {
        String color = FLAT;
        if (pctText != null && !pctText.trim().isEmpty()) {
            try {
                color = new BigDecimal(pctText.trim()).signum() >= 0 ? UP : DOWN;
            } catch (NumberFormatException ignore) {
                // 涨跌幅不是数字就不知道方向，退灰不标色
            }
        }
        String dot = FLAT.equals(color) ? FLAT_DOT : (UP.equals(color) ? UP_TRI : DOWN_TRI);
        return paint(color, dot + " " + name + "(" + code + ") "
                + (priceText == null ? "—" : priceText + " 元")
                + "（涨跌幅 " + pctWord(pctText) + "）");
    }

    /** 一行命中明细：名称(代码) + 指标文本，按方向染色（涨速/跌速行用） */
    public static String hitLine(String name, String code, String detail, boolean up) {
        return paint(up ? UP : DOWN, (up ? UP_TRI : DOWN_TRI) + " " + name + "(" + code + ")：" + detail);
    }

    /** 一行中性明细：开板/炸板这类没有方向的事件行（同「打开板」的退灰口径） */
    public static String neutralLine(String name, String code, String detail) {
        return paint(FLAT, OPEN_DOT + " " + name + "(" + code + ")：" + detail);
    }

    /**
     * 卡片标题（会话列表与通知栏透出的那行短文案）：取正文首行并洗掉排版标记。
     *
     * <p>调用方拿它填 {@code NotifyMessage.cardTitle} —— 不填的话通道只能从
     * 「前缀 + 正文」里截，会话列表就会显示成「[关键词-主机] 时间 🔺 贵州茅台 行情快照」，
     * 时间戳抢了标题的位置。
     */
    public static String titleOf(String cardMarkdown) {
        if (cardMarkdown == null || cardMarkdown.trim().isEmpty()) {
            return "";
        }
        String first = cardMarkdown.split("\\R", 2)[0];
        return NotifyText.plainHead(first, 60);
    }

    /** 金额/价格文本：null 显示 —，否则带单位「元」 */
    private static String yuan(String text) {
        return text == null || text.trim().isEmpty() ? "—" : text + " 元";
    }

    /** 涨跌幅文本：null 显示 —，否则带 % 号（负数自带负号） */
    private static String pctWord(String text) {
        return text == null || text.trim().isEmpty() ? "—" : text + "%";
    }

    /** 保留给「多标的」场景：不标方向的清单行（配置变更通知那种） */
    public static String plainLine(String text) {
        return paint(FLAT, "- " + text);
    }
}
