package io.github.zhoutaoq.shadowflow.biz.watch;

import io.github.zhoutaoq.shadowflow.biz.config.NotifyWiring;
import io.github.zhoutaoq.shadowflow.biz.support.PushEnvelope;
import io.github.zhoutaoq.shadowflow.notify.api.NotifyMessage;
import io.github.zhoutaoq.shadowflow.notify.api.NotifyService;
import io.github.zhoutaoq.shadowflow.notify.support.NotifyText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 板块监控主流程：与盯盘共用同一节拍与行情 → 每股维护封板/涨速状态 → 按板块评估三类异动 → 推系统机器人。
 *
 * <p>由 {@link PriceWatchTask} 在每一拍拉到行情后调用 {@link #dispatch}，直接复用已取到的快照，
 * 只补拉盯盘名单里没覆盖到的板块标的；这里<b>只推板块维度</b>的三种异动，
 * 不做个股维度的快速拉升/下跌推送（某用户盯盘名单里恰好含同一只票时，他的个股告警照旧走盯盘）。
 * <ul>
 *   <li><b>封板</b>：板块里有票刚封上涨停/跌停板（判定复用 {@link LimitRules}）；</li>
 *   <li><b>涨速</b>：板块内凑够只数的个股 1 分钟涨/跌速超过阈值（窗口固定 60s，
 *       基准是 60s 前的采样价，与盯盘的偏离算法同一套积木）；</li>
 *   <li><b>炸板</b>：当日曾封板、现已开板、涨跌幅跌破「涨停幅度 − 2 个点」的判定线
 *       （主板 8% / 创业科创 18% / ST 3%），每次炸板事件只推一次。</li>
 * </ul>
 *
 * <p>板块的个股数量必须是 2-6 只才被监控（需求第 1 条）：过滤发生在每轮读取时 ——
 * 数量不达标的板块整块忽略，运行时补齐到范围内，下一轮自动开始。
 *
 * <p>同一只股票配进多个板块时只取价一次、状态只有一份（键 = 代码），
 * 板块评估各自独立读同一份结果，冷却也各自独立。
 */
@Component
@ConditionalOnProperty(name = "watch.enabled", havingValue = "true", matchIfMissing = true)
public class BoardWatchTask {

    private static final Logger log = LoggerFactory.getLogger(BoardWatchTask.class);

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** 1 分钟涨速窗口（毫秒）：需求固定 1 分钟，不随轮询间隔缩放 */
    private static final long SPEED_WINDOW_MS = 60_000L;
    /** 炸板判定线相对涨停幅度让出的点数：需求「回落/拉升超过 2 个点」 */
    private static final BigDecimal BREAK_POINTS = new BigDecimal("2");
    /** LimitRules 的封板阈值自带 0.5% 容差（9.5 代表 10% 板），加回去才是整板幅 */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.5");

    /** 冷却键里的类型段：同一板块的三类异动各自冷却 */
    private static final String TYPE_LIMIT = "limit";
    private static final String TYPE_SPEED = "speed";
    private static final String TYPE_BREAK = "break";

    private final BoardWatchStore store;
    private final SinaQuoteClient quoteClient;
    private final NotifyService notify;
    private final WatchProperties props;
    private final ExecutorService executor;

    /** 代码 → 运行时状态：同一只票配进多个板块也只有一份（取价与判定共用） */
    private final Map<String, StockState> states = new ConcurrentHashMap<>();
    /** 冷却键（板块名|类型）→ 上次推送时刻：推送失败也记，不逐轮重试刷屏 */
    private final Map<String, Long> lastPushAt = new ConcurrentHashMap<>();

    public BoardWatchTask(BoardWatchStore store,
                          SinaQuoteClient quoteClient,
                          NotifyService notify,
                          WatchProperties props,
                          @Qualifier("watchExecutor") ExecutorService watchExecutor) {
        this.store = store;
        this.quoteClient = quoteClient;
        this.notify = notify;
        this.props = props;
        this.executor = watchExecutor;
    }

    /** 配置每次保存生效后，把整份配置打包推到系统机器人 */
    @PostConstruct
    public void init() {
        store.addListener(this::onConfigChanged);
    }

    private void onConfigChanged(BoardWatchSettings settings) {
        send(WatchCards.boardConfig(settings));
    }

    /**
     * 一只票的运行时状态。
     *
     * <p>封板部分与 {@link PriceWatchTask.State} 同一套口径（连续同价计数 + 状态机 + 首轮只建基线），
     * 另加三个炸板判定要用的标志：当日曾封板（前置条件）、本次炸板事件已推过（防重复）。
     */
    private static class StockState {
        /** (时间, 价格) 历史采样，按时间升序，长度按 1 分钟涨速窗口裁剪 */
        final List<Sample> history = new ArrayList<>();
        /** 上一轮的现价与行情日期：用来数「连续几次同价」与跨日重置 */
        BigDecimal lastPrice;
        String lastQuoteDay;
        /** 连续同价轮数：不足 {@link LimitRules#FLAT_ROUNDS} 一律不判封板 */
        int flatCount;
        /** 上次的封板状态：1 涨停 / 0 未涨跌停 / -1 跌停 */
        int limitState = LimitRules.NONE;
        /** 是否已经跑过至少一轮：首轮看到的"封板"不是"刚封上"，不能当成事件推出去 */
        boolean primed;
        /** 当日曾封涨停 / 跌停：炸板判定的前置条件，跨日复位 */
        boolean everLimitUp;
        boolean everLimitDown;
        /** 本次炸板事件已推过：重新封板或跨日复位，保证每个炸板事件只推一次 */
        boolean breakNotified;
    }

    private static class Sample {
        final long timeMs;
        final BigDecimal price;

        Sample(long timeMs, BigDecimal price) {
            this.timeMs = timeMs;
            this.price = price;
        }
    }

    /** 一次炸板事件的判定材料：当前涨跌幅、带符号的判定线（涨停炸为正 / 跌停炸为负）、是否涨停炸板 */
    private static class BreakEvent {
        final BigDecimal pct;
        final BigDecimal line;
        final boolean upBreak;

        BreakEvent(BigDecimal pct, BigDecimal line, boolean upBreak) {
            this.pct = pct;
            this.line = line;
            this.upBreak = upBreak;
        }
    }

    /**
     * 本轮的判定结果，逐股阶段往里写、板块评估阶段往外读。
     *
     * <p>放在方法局部对象里，板块评估就不必回查每股状态机；只收本轮有有效行情的股票，
     * 停牌/失败的票天然缺席。
     */
    private static class Round {
        /** 本轮刚封上的代码 → 封板状态（首轮建基线的不算） */
        final Map<String, Integer> justSealed = new LinkedHashMap<>();
        /** 1 分钟涨速（带符号 %） */
        final Map<String, BigDecimal> speed = new LinkedHashMap<>();
        /** 本轮触发炸板线的代码 → 判定材料 */
        final Map<String, BreakEvent> pulled = new LinkedHashMap<>();
        /** 本轮有效行情，板块全景行与名称展示用 */
        final Map<String, Quote> quotes = new LinkedHashMap<>();
    }

    /**
     * 盯盘同一拍拉到行情后分发到这里：复用已有快照，只补拉板块名单里盯盘没覆盖到的标的。
     *
     * <p>名单每轮现读，页面保存完下一拍自动生效 —— 运行时增删个股、
     * 板块数量补齐到 2-6，都靠这一条，不需要任何"重载"动作。
     */
    public void dispatch(Map<String, Quote> sharedQuotes) {
        BoardWatchSettings cfg = store.snapshot();
        if (!cfg.isEnabled()) {
            return;
        }
        // 板块异动只在盘中成立：非交易时段不取价也不建基线，
        // 免得把开盘前的死价当成"1 分钟前"的涨速基准（口径同 PriceWatchTask 的抓取闸门）
        if (!TradeSessions.inNow(TradeSessions.FETCH_SESSIONS)) {
            return;
        }
        // 需求第 1 条：板块个股数量必须 2-6 只，不在范围的整块忽略；配置原样保留
        List<BoardWatchSettings.Board> live = new ArrayList<>();
        for (BoardWatchSettings.Board b : cfg.getBoards()) {
            int n = b.getStocks().size();
            if (n >= BoardWatchStore.MIN_BOARD_STOCKS && n <= BoardWatchStore.MAX_BOARD_STOCKS) {
                live.add(b);
            } else {
                log.info("[board] 板块 {} 数量 {} 不在 {}-{} 只，本轮忽略",
                        b.getName(), n, BoardWatchStore.MIN_BOARD_STOCKS, BoardWatchStore.MAX_BOARD_STOCKS);
            }
        }
        pruneStates(cfg, live);
        if (live.isEmpty()) {
            return;
        }

        // 同一只票配进多个板块只留一份，代码保序去重
        Map<String, WatchTarget> targets = new LinkedHashMap<>();
        for (BoardWatchSettings.Board b : live) {
            for (BoardWatchSettings.StockRef r : b.getStocks()) {
                String code = r.getCode() == null ? null : r.getCode().trim();
                if (code == null || targets.containsKey(code)) {
                    continue;
                }
                String name = r.getName() == null || r.getName().trim().isEmpty() ? code : r.getName().trim();
                targets.put(code, new WatchTarget(name, code));
            }
        }

        long begin = System.currentTimeMillis();
        Map<String, Quote> quotes = new LinkedHashMap<>(
                sharedQuotes == null ? Collections.emptyMap() : sharedQuotes);
        List<WatchTarget> missing = new ArrayList<>();
        for (WatchTarget t : targets.values()) {
            if (!quotes.containsKey(t.getCode())) {
                missing.add(t);
            }
        }
        long timeoutSec = Math.max(3, Math.min(10, props.getSina().getReadTimeoutMs() / 1000 + 2));
        List<Future<Quote>> futures = new ArrayList<>(missing.size());
        for (WatchTarget t : missing) {
            futures.add(executor.submit(() -> quoteClient.fetch(t)));
        }
        for (int i = 0; i < futures.size(); i++) {
            WatchTarget t = missing.get(i);
            try {
                Quote q = futures.get(i).get(timeoutSec, TimeUnit.SECONDS);
                if (q != null) {
                    quotes.put(t.getCode(), q);
                }
            } catch (Exception e) {
                log.warn("[board] 查询超时或失败 {} {}", t, e.getMessage());
            }
        }

        Round round = new Round();
        for (WatchTarget t : targets.values()) {
            // 停牌 / 请求失败：本轮不更新该股状态；板块数量仍按配置数算，与停牌无关
            Quote q = quotes.get(t.getCode());
            if (q == null) {
                continue;
            }
            StockState st = states.computeIfAbsent(t.getCode(), k -> new StockState());
            updateState(st, q, round);
        }

        int pushed = 0;
        long now = System.currentTimeMillis();
        for (BoardWatchSettings.Board b : live) {
            pushed += evaluate(b, cfg, round, now);
        }
        log.info("[board] 本轮 {} 个板块 {} 只标的（复用 {} 只、补拉 {} 只），触发 {} 条，耗时 {} ms",
                live.size(), targets.size(), targets.size() - missing.size(), missing.size(),
                pushed, System.currentTimeMillis() - begin);
    }

    /**
     * 清掉已经不在任何达标板块里的股票状态与已删板块的冷却键。
     *
     * <p>配置是唯一的真相：从名单里删掉的票，旧基线留着只会让"重新加回来"时
     * 拿很久以前的价格算涨速；板块删了，冷却键不清会无界增长。
     */
    private void pruneStates(BoardWatchSettings cfg, List<BoardWatchSettings.Board> live) {
        Set<String> keepCodes = new HashSet<>();
        Set<String> keepKeys = new HashSet<>();
        for (BoardWatchSettings.Board b : live) {
            for (BoardWatchSettings.StockRef r : b.getStocks()) {
                if (r.getCode() != null) {
                    keepCodes.add(r.getCode().trim());
                }
            }
            for (String type : new String[]{TYPE_LIMIT, TYPE_SPEED, TYPE_BREAK}) {
                keepKeys.add(cooldownKey(b.getName(), type));
            }
        }
        states.keySet().removeIf(code -> !keepCodes.contains(code));
        lastPushAt.keySet().removeIf(key -> !keepKeys.contains(key));
        // 配置里删掉的板块同理（哪怕板块数不达标没在跑），冷却键一起清
        Set<String> knownNames = new LinkedHashSet<>();
        for (BoardWatchSettings.Board b : cfg.getBoards()) {
            knownNames.add(b.getName());
        }
        lastPushAt.keySet().removeIf(key -> {
            int cut = key.indexOf('|');
            return cut > 0 && !knownNames.contains(key.substring(0, cut));
        });
    }

    /**
     * 更新一只票的状态并往本轮结果里记事件。
     *
     * <p>顺序刻意与 {@link PriceWatchTask#check} 一致：先跨日重置、再数连续同价、
     * 再判封板状态机、再判炸板、最后采样算涨速。
     */
    private void updateState(StockState st, Quote q, Round round) {
        // 跨日必须重置：昨天封在板上的票今天开盘不是炸板， ever 标志一并清零，不产生任何事件
        String quoteDay = quoteDayOf(q);
        boolean sameDay = !quoteDay.isEmpty() && quoteDay.equals(st.lastQuoteDay);
        if (!sameDay) {
            st.everLimitUp = false;
            st.everLimitDown = false;
            st.breakNotified = false;
            st.limitState = LimitRules.NONE;
            st.flatCount = 0;
        }
        st.flatCount = LimitRules.nextFlatCount(st.lastPrice, q.getPrice(), st.flatCount);
        st.lastPrice = q.getPrice();
        st.lastQuoteDay = quoteDay;

        BigDecimal pct = q.changePercent();
        int nowState = LimitRules.stateOf(q.getPrice(), pct, q.getHigh(), q.getLow(),
                LimitRules.threshold(q.getName(), q.getCode()), st.flatCount);
        if (nowState == LimitRules.UP) {
            st.everLimitUp = true;
        }
        if (nowState == LimitRules.DOWN) {
            st.everLimitDown = true;
        }

        // 封板状态机：首轮只建基线（重启 / 刚加进来的票本来就封在板上，不是"刚封上"）
        boolean firstRound = !st.primed;
        st.primed = true;
        if (nowState != st.limitState) {
            if (!firstRound && (nowState == LimitRules.UP || nowState == LimitRules.DOWN)) {
                round.justSealed.put(q.getCode(), nowState);
            }
            // 重新封板要把上一次的炸板事件复位：再炸再推
            if (nowState == LimitRules.UP || nowState == LimitRules.DOWN) {
                st.breakNotified = false;
            }
            st.limitState = nowState;
        }

        // 炸板判定线 = 涨停幅度 - 2 个点：ST 5% 板 → 3，主板 10% 板 → 8，创业/科创 20% 板 → 18
        BigDecimal line = pullbackLine(q.getName(), q.getCode());
        if (!firstRound && !st.breakNotified && pct != null) {
            if (st.everLimitUp && st.limitState != LimitRules.UP && pct.compareTo(line) < 0) {
                st.breakNotified = true;
                round.pulled.put(q.getCode(), new BreakEvent(pct, line, true));
            } else if (st.everLimitDown && st.limitState != LimitRules.DOWN && pct.compareTo(line.negate()) > 0) {
                st.breakNotified = true;
                round.pulled.put(q.getCode(), new BreakEvent(pct, line.negate(), false));
            }
        }

        // 采样 + 1 分钟涨速。行情时间倒退（乱序）时状态机照常走、本轮不算涨速 ——
        // 升序假设被破坏会把"60 秒前的基准"找错
        long now = q.getQuoteTime();
        Sample last = st.history.isEmpty() ? null : st.history.get(st.history.size() - 1);
        if (last == null || now > last.timeMs) {
            st.history.add(new Sample(now, q.getPrice()));
            long cutoff = now - SPEED_WINDOW_MS;
            // 基准必须在 trim 之前取，否则早于 cutoff 的采样被清光、基准恒为 null
            Sample base = findSampleBefore(st.history, cutoff);
            int drop = 0;
            while (drop < st.history.size() && st.history.get(drop).timeMs < cutoff) {
                drop++;
            }
            // 保留最后一个早于 cutoff 的采样，供下一轮继续找 60s 基准
            if (drop > 1) {
                st.history.subList(0, drop - 1).clear();
            }
            if (base != null) {
                BigDecimal speed = q.getPrice().subtract(base.price)
                        .multiply(HUNDRED)
                        .divide(base.price, 2, BigDecimal.ROUND_HALF_UP);
                round.speed.put(q.getCode(), speed);
            }
        }
        round.quotes.put(q.getCode(), q);
    }

    /** 按板块评估三类异动，返回本板块实际推送的条数 */
    private int evaluate(BoardWatchSettings.Board board, BoardWatchSettings cfg, Round round, long now) {
        int pushed = 0;
        pushed += evaluateLimit(board, cfg, round, now);
        pushed += evaluateSpeed(board, cfg, round, now);
        pushed += evaluateBreak(board, cfg, round, now);
        return pushed;
    }

    /**
     * 类型1：板块里有票刚封板 → 板块异动 + 全板块涨跌全景。
     *
     * <p>涨跌停并存（极端同轮）合一条卡，涨优先 —— 需求措辞是"涨停板或者跌停"，
     * 拆两条反而要在同一秒里打扰两次。
     */
    private int evaluateLimit(BoardWatchSettings.Board board, BoardWatchSettings cfg, Round round, long now) {
        int upCount = 0;
        int downCount = 0;
        for (BoardWatchSettings.StockRef r : board.getStocks()) {
            Integer state = round.justSealed.get(r.getCode());
            if (state == null) {
                continue;
            }
            if (state == LimitRules.UP) {
                upCount++;
            } else {
                downCount++;
            }
        }
        if (upCount + downCount == 0 || cooling(cfg, board.getName(), TYPE_LIMIT, now)) {
            return 0;
        }
        boolean up = upCount >= downCount;
        StringBuilder sealed = new StringBuilder();
        String word = up ? "涨停" : "跌停";
        appendSealed(sealed, board, round, up ? LimitRules.UP : LimitRules.DOWN, "刚封" + word + "：");
        if (upCount > 0 && downCount > 0) {
            sealed.append("　");
            appendSealed(sealed, board, round, up ? LimitRules.DOWN : LimitRules.UP,
                    "刚封" + (up ? "跌停" : "涨停") + "：");
        }
        markPushed(board.getName(), TYPE_LIMIT, now);
        send(WatchCards.boardLimit(board.getName(), up,
                (upCount + downCount) + " 只" + (upCount > 0 && downCount > 0 ? "封板" : word),
                sealed.toString(), boardQuoteLines(board, round)));
        return 1;
    }

    /** 把某一封板方向的票拼成「名称(代码)」清单，用完即弃的展示文本 */
    private static void appendSealed(StringBuilder sb, BoardWatchSettings.Board board, Round round,
                                     int state, String prefix) {
        sb.append(prefix);
        boolean first = true;
        for (BoardWatchSettings.StockRef r : board.getStocks()) {
            Integer hit = round.justSealed.get(r.getCode());
            if (hit == null || hit != state) {
                continue;
            }
            if (!first) {
                sb.append("、");
            }
            sb.append(r.getName()).append("(").append(r.getCode()).append(")");
            first = false;
        }
    }

    /**
     * 类型2：板块内凑够只数的个股 1 分钟涨/跌速超过阈值 → 板块异动。
     *
     * <p>涨跌速共用一个阈值，同轮混着算 —— 需求措辞是"涨速或者跌速超过 x%"。
     */
    private int evaluateSpeed(BoardWatchSettings.Board board, BoardWatchSettings cfg, Round round, long now) {
        BigDecimal threshold = BigDecimal.valueOf(cfg.getSpeedPercent());
        List<String> hits = new ArrayList<>();
        BigDecimal maxAbs = BigDecimal.ZERO;
        boolean up = true;
        for (BoardWatchSettings.StockRef r : board.getStocks()) {
            BigDecimal sp = round.speed.get(r.getCode());
            if (sp == null || sp.abs().compareTo(threshold) < 0) {
                continue;
            }
            boolean hitUp = sp.signum() >= 0;
            String signed = (sp.signum() > 0 ? "+" : "") + sp.toPlainString();
            hits.add(WatchCards.hitLine(r.getName(), r.getCode(),
                    "1 分钟" + (hitUp ? "涨速" : "跌速") + " " + signed + "%", hitUp));
            if (sp.abs().compareTo(maxAbs) > 0) {
                maxAbs = sp.abs();
                up = hitUp;
            }
        }
        if (hits.size() < cfg.getSpeedMinCount() || cooling(cfg, board.getName(), TYPE_SPEED, now)) {
            return 0;
        }
        markPushed(board.getName(), TYPE_SPEED, now);
        String pctText = BigDecimal.valueOf(cfg.getSpeedPercent()).stripTrailingZeros().toPlainString();
        send(WatchCards.boardSpeed(board.getName(), up, hits.size(), pctText, hits));
        return 1;
    }

    /**
     * 类型3：板块里有票炸板且回落/拉升超过判定线 → 板块异动。
     *
     * <p>「每次事件只推一次」由逐股阶段的 {@code breakNotified} 保证，这里只负责收集与发送；
     * 炸板本身没有方向可言（涨停炸是回落、跌停炸是回升），整卡退中性灰，方向在各行里说。
     */
    private int evaluateBreak(BoardWatchSettings.Board board, BoardWatchSettings cfg, Round round, long now) {
        List<String> lines = new ArrayList<>();
        for (BoardWatchSettings.StockRef r : board.getStocks()) {
            BreakEvent ev = round.pulled.get(r.getCode());
            if (ev == null) {
                continue;
            }
            lines.add(WatchCards.neutralLine(r.getName(), r.getCode(),
                    (ev.upBreak ? "涨停打开后涨跌幅 " : "跌停打开后涨跌幅 ") + ev.pct.toPlainString()
                            + "%（" + (ev.upBreak ? "回落线 " : "回升线 ") + ev.line.toPlainString() + "%）"));
        }
        if (lines.isEmpty() || cooling(cfg, board.getName(), TYPE_BREAK, now)) {
            return 0;
        }
        markPushed(board.getName(), TYPE_BREAK, now);
        send(WatchCards.boardBreak(board.getName(), lines));
        return 1;
    }

    /** 板块全景行：本轮有行情的票逐只一行，停牌/失败的缺席 */
    private static List<String> boardQuoteLines(BoardWatchSettings.Board board, Round round) {
        List<String> out = new ArrayList<>();
        for (BoardWatchSettings.StockRef r : board.getStocks()) {
            Quote q = round.quotes.get(r.getCode());
            if (q == null) {
                continue;
            }
            out.add(WatchCards.quoteLine(q.getName(), q.getCode(), q.priceText(), q.changePercentText()));
        }
        return out;
    }

    /** 冷却键：板块名 + 通知类型 */
    private static String cooldownKey(String board, String type) {
        return board + "|" + type;
    }

    /** 同一板块同一类型在冷却分钟数内只推一次 */
    private boolean cooling(BoardWatchSettings cfg, String board, String type, long now) {
        Long last = lastPushAt.get(cooldownKey(board, type));
        return last != null && now - last < cfg.getCooldownMinutes() * 60_000L;
    }

    private void markPushed(String board, String type, long now) {
        lastPushAt.put(cooldownKey(board, type), now);
    }

    /** 炸板判定线（%）：涨停幅度 - 2 个点。ST 5% 板 → 3，主板 10% 板 → 8，创业/科创 20% 板 → 18 */
    private static BigDecimal pullbackLine(String name, String code) {
        return LimitRules.threshold(name, code).add(TOLERANCE).subtract(BREAK_POINTS);
    }

    /** 找出时间戳 <= cutoff 的最近一次采样；没找到返回 null（口径同 PriceWatchTask） */
    private static Sample findSampleBefore(List<Sample> history, long cutoffMs) {
        Sample hit = null;
        for (Sample s : history) {
            if (s.timeMs > cutoffMs) {
                break;
            }
            hit = s;
        }
        return hit;
    }

    /** 行情快照的日期（yyyy-MM-dd）：用来判断跨日重置（口径同 PriceWatchTask） */
    private static String quoteDayOf(Quote q) {
        String t = q == null ? null : q.getTimeText();
        return t != null && t.length() >= 10 ? t.substring(0, 10) : "";
    }

    /**
     * 板块卡片统一出口：固定推系统级机器人（板块监控是系统级配置，没有"各自的群"），
     * 失败不重试不抛异常；冷却已记，不逐轮重试刷屏。
     */
    private void send(String content) {
        NotifyMessage message = NotifyMessage.to(NotifyWiring.TARGET_SYSTEM)
                .prefix(PushEnvelope.of(props.getDingtalk().getKeyword()))
                .content(content)
                .cardTitle(WatchCards.titleOf(content))
                .markdown()
                .build();
        if (notify.send(message)) {
            log.info("[board] 已推送：{}", NotifyText.oneLine(content));
        } else {
            log.warn("[board] 未推送（没有可用机器人或被闸门拦下）：{}", NotifyText.oneLine(content));
        }
    }
}
