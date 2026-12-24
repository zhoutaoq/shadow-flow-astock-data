package io.github.zhoutaoq.shadowflow.biz.watch;

import io.github.zhoutaoq.shadowflow.biz.service.StockLinkService;
import io.github.zhoutaoq.shadowflow.biz.support.PushEnvelope;
import io.github.zhoutaoq.shadowflow.notify.api.NotifyMessage;
import io.github.zhoutaoq.shadowflow.notify.api.NotifyService;
import io.github.zhoutaoq.shadowflow.notify.support.NotifyText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 盯盘主流程：定时调度 → 线程池并发取现价 → 与历史价格比对 → 多规则任一触发推钉钉。
 *
 * <p>v1.2 改造：
 * <ul>
 *   <li>每个标的的 State 改为按时间保存价格采样（覆盖所有规则的"过去 N 秒"），不再只记上一次</li>
 *   <li>告警条件变成多规则（过去时长 + 偏离%），任一条命中即触发</li>
 *   <li>同一轮里多条规则同时触发合并为一条推送，列出所有触发条件</li>
 *   <li>推送内容含拉升成交量、成交额，并按涨幅分档措辞（上涨 / 快速上涨 / 急速拉升）</li>
 *   <li>涨停 / 打开涨停 / 跌停 / 打开跌停的封板通知，补上成交量与成交额</li>
 *   <li>新增"涨停 / 跌停放量"监控：单个轮询间隔的成交额超过配置阈值（默认 2000 万），
 *       或大于上一个间隔成交额的配置倍数（默认 10 倍），即算放量并告警
 *       （只在"不放量 → 放量"时推一次，不逐轮刷屏；阈值在盯盘页面配置）</li>
 * </ul>
 *
 * <p><b>v1.5.2</b>：一轮里跑的不再只有超管那一份配置 —— {@link #runOnce()} 会遍历
 * {@link WatchConfigStore#activeUserIds()}，每个开了盯盘的用户按<b>自己的间隔</b>被轮到一次，
 * 用<b>自己的规则</b>判断、推到<b>自己的机器人</b>。调度器只提供一个"基础节拍"
 * （所有用户里最短的间隔），谁到点谁跑，所以改自己的间隔不会把别人的节奏带偏。
 * 各标的的历史采样按「用户 + 代码」分开存：两个人盯同一只股票，基线互不干扰。
 *
 * <p><b>v1.6.8</b>：封板判定加一条「现价连续三次没变化」（见 {@link LimitRules}）——
 * 单根快照恰好成交在最高价上不再算涨停，避免冲高回落时推一堆假封板。
 * 连续同价计数存在 {@link State} 里，跨交易日自动重置。
 */
@Component
@ConditionalOnProperty(name = "watch.enabled", havingValue = "true", matchIfMissing = true)
public class PriceWatchTask {

    private static final Logger log = LoggerFactory.getLogger(PriceWatchTask.class);

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** 封板状态：涨停 / 未涨跌停 / 跌停（包内可见：WatchCards 渲染器与推送页共用） */
    static final int LIMIT_UP = LimitRules.UP;
    static final int LIMIT_NONE = LimitRules.NONE;
    static final int LIMIT_DOWN = LimitRules.DOWN;

    /** 成交量显示用的进位基数：一万手 / 一亿手（手 = 股 / 100） */
    private static final BigDecimal WAN_HAND = BigDecimal.valueOf(10000L);
    private static final BigDecimal YI_HAND = BigDecimal.valueOf(100000000L);

    /** 1 万元 = 10000 元：把配置里的"万元"阈值换算成行情接口给的"元" */
    private static final BigDecimal YUAN_PER_WAN = BigDecimal.valueOf(10000L);

    private final WatchProperties props;
    private final WatchConfigStore store;
    private final SinaQuoteClient quoteClient;
    private final NotifyService notify;
    /** 行情跳转链接来源：系统配置页维护的站外目标（百度股市通 / 雪球） */
    private final StockLinkService stockLinks;
    /** 板块监控处理器：与个股规则共用本拍拉到的行情 */
    private final BoardWatchTask boardWatchTask;
    private final ExecutorService executor;

    /** "用户id|代码" → 历史价格采样（按时间升序）：同一个人盯同一只才有共同基线 */
    private final Map<String, State> states = new ConcurrentHashMap<>();

    /** userId → 上一轮开跑时刻（毫秒）：调度器给基础节拍，这里判断某个用户是否到点 */
    private final Map<Long, Long> lastRunMs = new ConcurrentHashMap<>();

    public PriceWatchTask(WatchProperties props,
                          WatchConfigStore store,
                          SinaQuoteClient quoteClient,
                          NotifyService notify,
                          StockLinkService stockLinks,
                          BoardWatchTask boardWatchTask,
                          @Qualifier("watchExecutor") ExecutorService watchExecutor) {
        this.props = props;
        this.store = store;
        this.quoteClient = quoteClient;
        this.notify = notify;
        this.stockLinks = stockLinks;
        this.boardWatchTask = boardWatchTask;
        this.executor = watchExecutor;
    }

    /**
     * 消息前缀：<code>[关键词-主机] 发送时刻</code>，由业务侧拼好后交给通知 SDK。
     *
     * <p>每次发送都现拼（而不是启动时算一次）：主机标识与时刻都是「这一刻」的值。
     */
    private String pushPrefix() {
        return PushEnvelope.of(props.getDingtalk().getKeyword());
    }

    /** 某个用户这一轮的配置快照：一轮之内不再反复回读 store，免得中途改配置跑出半新半旧的判断 */
    private static class Ctx {
        final long userId;
        final List<WatchSettings.Rule> rules;
        final long intervalSec;
        final WatchSettings.SurgeCfg surge;
        final String webhook;

        Ctx(long userId, List<WatchSettings.Rule> rules, long intervalSec,
            WatchSettings.SurgeCfg surge, String webhook) {
            this.userId = userId;
            this.rules = rules;
            this.intervalSec = Math.max(1, intervalSec);
            this.surge = surge;
            this.webhook = webhook;
        }
    }

    /**
     * 页面改了名单后清掉已移除标的的状态，避免重新加回来时还留着很旧的基线。
     *
     * @param userId 只清这个用户的，别人盯同一只股票的历史不受影响
     */
    public synchronized void pruneStates(long userId, List<WatchTarget> targets) {
        String prefix = userId + "|";
        Set<String> keep = new HashSet<>();
        for (WatchTarget t : targets) {
            keep.add(prefix + t.getCode());
        }
        states.keySet().removeIf(k -> k.startsWith(prefix) && !keep.contains(k));
    }

    /**
     * 一个标的的运行时状态。
     *
     * <p>采样按时间升序存放，每条 {毫秒时间戳, 价格}。轮询拿到新价就 append，
     * 超过最长规则时长的旧采样 trim 掉。成交额、成交量的上一次值也保留，
     * 用来在告警消息里算"拉升成交量/成交额"；另外留一个"上一个间隔的成交额增量"
     * 当对比基数，供涨停 / 跌停的放量判断看倍数。
     */
    private static class State {
        /** (时间, 价格) 历史采样 */
        final List<Sample> history = new ArrayList<>();
        /** 上一次记录里的累计成交量/成交额，用来算差值 */
        BigDecimal lastVolume;
        BigDecimal lastAmount;
        /** 上一个轮询间隔的成交额增量：与本轮增量比倍数，判断是否"突然放量" */
        BigDecimal prevAmountDelta;
        /** 上一轮是否已按"放量"告警过：只在"不放量 → 放量"时推一次，避免逐轮刷屏 */
        boolean volumeSurge;
        /** 上次的封板状态：1 涨停 / 0 未涨跌停 / -1 跌停 */
        int limitState = LIMIT_NONE;
        /** 是否已经跑过至少一轮：首轮看到的"封板"不是"刚封上"，不能当成状态变更推出去 */
        boolean limitPrimed;
        /** 上一轮的现价与行情日期：用来数「连续几次同价」（v1.6.8 第 ② 条） */
        BigDecimal lastPrice;
        String lastQuoteDay;
        /** 连续同价轮数：不足 {@link LimitRules#FLAT_ROUNDS} 一律不判封板 */
        int flatCount;
    }

    private static class Sample {
        final long timeMs;
        final BigDecimal price;

        Sample(long timeMs, BigDecimal price) {
            this.timeMs = timeMs;
            this.price = price;
        }
    }

    /**
     * 一次基础节拍：把所有「到点了」的用户各跑一轮，再把本拍拉到的行情分发给板块监控处理器。
     *
     * <p>名单 / 规则 / 间隔 / 机器人都在 {@link Ctx} 里按用户取好，调度由 {@link WatchScheduler} 负责。
     * 某个用户抛异常只记日志，不影响这一拍里的其它用户与板块监控。
     */
    public void runOnce() {
        List<Long> uids = store.activeUserIds();
        long now = System.currentTimeMillis();
        // 同一拍内拉到的行情按代码共享给板块监控，避免重复请求新浪
        Map<String, Quote> quotes = new HashMap<>();
        for (long userId : uids) {
            long intervalMs = Math.max(1, store.intervalOf(userId)) * 1000L;
            Long last = lastRunMs.get(userId);
            if (last != null && now - last < intervalMs) {
                continue; // 这个用户的间隔还没到，等下一拍
            }
            lastRunMs.put(userId, now);
            try {
                runUser(userId, quotes);
            } catch (Exception e) {
                log.warn("[watch] 用户 {} 的盯盘轮次异常: {}", userId, e.getMessage());
            }
        }
        try {
            boardWatchTask.dispatch(quotes);
        } catch (Exception e) {
            log.warn("[board] 板块监控轮次异常: {}", e.getMessage());
        }
    }

    /** 跑一个用户的一轮：查他的名单、比他的规则、推他的群 */
    private void runUser(long userId, Map<String, Quote> quotes) {
        if (!store.enabledOf(userId)) {
            return;
        }
        List<WatchTarget> targets = store.targetsOf(userId);
        pruneStates(userId, targets);
        if (targets.isEmpty()) {
            return;
        }
        Ctx ctx = new Ctx(userId, store.rulesOf(userId), store.intervalOf(userId),
                store.surgeOf(userId), store.webhookOf(userId));

        long begin = System.currentTimeMillis();
        boolean open = isTradingTime();

        // 未开盘就不调接口；但首次（该标的还没有基线）必须调一次，否则永远建不出基线。
        List<Future<Quote>> futures = new ArrayList<>(targets.size());
        List<WatchTarget> queried = new ArrayList<>(targets.size());
        for (WatchTarget t : targets) {
            State st = states.get(key(userId, t.getCode()));
            if (!open && st != null && !st.history.isEmpty()) {
                continue;
            }
            queried.add(t);
            futures.add(submit(t));
        }
        if (queried.isEmpty()) {
            log.debug("[watch] 用户 {} 非交易时段，本轮跳过（{} 只均已有基线）", userId, targets.size());
            return;
        }

        int hit = 0;
        for (int i = 0; i < futures.size(); i++) {
            WatchTarget t = queried.get(i);
            Quote q;
            try {
                q = futures.get(i).get(ctx.intervalSec, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("[watch] 查询超时或失败 {} {}", t, e.getMessage());
                continue;
            }
            if (q == null) {
                continue;
            }
            quotes.putIfAbsent(t.getCode(), q);
            if (check(ctx, t, q)) {
                hit++;
            }
        }
        log.info("[watch] 用户 {} 本轮 {} 只，实际查询 {} 只，触发 {} 条，耗时 {} ms",
                userId, targets.size(), queried.size(), hit, System.currentTimeMillis() - begin);
    }

    /**
     * 此刻是否该向行情接口发请求：周一至周五 9:30-11:30 / 13:00-15:00（北京时间）。
     *
     * <p>口径统一在 {@link TradeSessions}，不再各写一份 hhmm 比大小。
     * 注意这里的下界是 9:30（真的在撮合），比 {@link TradeSessions#DEFAULT_SESSIONS}
     * 的推送窗口 9:15 晚 —— 集合竞价那 15 分钟只做例行播报，不改基线。
     */
    private boolean isTradingTime() {
        return TradeSessions.inNow(TradeSessions.FETCH_SESSIONS);
    }

    private Future<Quote> submit(WatchTarget t) {
        return executor.submit(() -> quoteClient.fetch(t));
    }

    /**
     * 与历史价格比对并决定是否推送。
     *
     * @return 是否触发了推送
     */
    private boolean check(Ctx ctx, WatchTarget t, Quote q) {
        State st = states.computeIfAbsent(key(ctx.userId, q.getCode()), k -> new State());
        // 先数「连续几次同价」再判封板（v1.6.8 第 ② 条）：
        // 跨日必须重置 —— 否则昨天封在板上的票，今天开盘第一根快照就会被当成"已经封了三轮"
        String quoteDay = quoteDayOf(q);
        // 取不到日期时按「新的一天」处理：宁可这一轮不判封板，也不要拿跨日的同价凑够三轮去推假涨停
        boolean sameDay = !quoteDay.isEmpty() && quoteDay.equals(st.lastQuoteDay);
        st.flatCount = sameDay
                ? LimitRules.nextFlatCount(st.lastPrice, q.getPrice(), st.flatCount)
                : LimitRules.nextFlatCount(null, q.getPrice(), 0);
        st.lastPrice = q.getPrice();
        st.lastQuoteDay = quoteDay;
        int limitState = limitStateOf(q, st.flatCount);
        // 本轮增量必须在写新一轮基数之前算：它就是"这一个轮询间隔"的量额
        BigDecimal amountDelta = intervalAmountDelta(st, q);
        BigDecimal volumeDelta = intervalVolumeDelta(st, q);

        // 写新采样 + trim 旧采样（保留所有规则都够用的窗口）
        long maxWindowSec = maxRuleSeconds(ctx);
        long cutoff = q.getQuoteTime() - maxWindowSec * 1000L;
        st.history.add(new Sample(q.getQuoteTime(), q.getPrice()));
        // 采样按时间升序；trim 头部比 trim 全表扫描更便宜。
        // 保留最后一个早于 cutoff 的采样，否则下面 findSampleBefore 会找不到基准
        int drop = 0;
        while (drop < st.history.size() && st.history.get(drop).timeMs < cutoff) {
            drop++;
        }
        if (drop > 1) {
            st.history.subList(0, drop - 1).clear();
        }

        boolean pushed = false;

        // 封板 / 开板通知：状态变了才推，连续封着或一直没封都不重复刷屏。
        // 但「第一轮」不算状态变更 —— 重启 / 刚加进名单 / 开盘前第一次看到某只已经封在板上，
        // 那不是"刚封上"，推出去就是一串误导性的涨停通知（跟下面价格首轮不推送同一个道理）。
        boolean firstRound = !st.limitPrimed;
        st.limitPrimed = true;
        if (limitState != st.limitState) {
            int prev = st.limitState;
            if (firstRound) {
                log.info("[watch] 用户 {} {} 建立封板基线：{}（首轮不推送）",
                        ctx.userId, q.getName(), limitWord(limitState));
            } else {
                if (prev == LIMIT_UP) {
                    sendLimitAlert(ctx, q, LIMIT_UP, false, volumeDelta, amountDelta);
                    pushed = true;
                } else if (prev == LIMIT_DOWN) {
                    sendLimitAlert(ctx, q, LIMIT_DOWN, false, volumeDelta, amountDelta);
                    pushed = true;
                }
                if (limitState == LIMIT_UP || limitState == LIMIT_DOWN) {
                    sendLimitAlert(ctx, q, limitState, true, volumeDelta, amountDelta);
                    pushed = true;
                }
            }
            st.limitState = limitState;
        }

        // 首轮不推送：让采样历史先有 1 个点，下一轮才能算偏离
        if (st.history.size() < 2) {
            st.lastVolume = q.getVolume();
            st.lastAmount = q.getAmount();
            st.prevAmountDelta = null;
            st.volumeSurge = false;
            log.info("[watch] 用户 {} {} 建立基线：现价 {}（首轮不推送）", ctx.userId, q.getName(), q.priceText());
            return false;
        }

        // 放量监控：只盯当前封在涨停 / 跌停板上的标的；"不放量 → 放量"才推，避免逐轮刷屏。
        // 开板（limitState 回到 NONE）就把窗口重置，下次重新封板再从头判断。
        if (limitState == LIMIT_NONE) {
            st.volumeSurge = false;
        } else if (!st.volumeSurge && isSurge(amountDelta, st.prevAmountDelta, ctx.surge)) {
            if (sendSurgeAlert(ctx, q, limitState, amountDelta, st.prevAmountDelta)) {
                pushed = true;
            }
            st.volumeSurge = true;
        }

        // 多规则扫描：每条规则的"过去时长"= 该规则 intervals 倍 × 轮询间隔秒数
        List<Hit> hits = new ArrayList<>();
        for (WatchSettings.Rule r : ctx.rules) {
            long spanMs = (long) r.getIntervals() * ctx.intervalSec * 1000L;
            Sample base = findSampleBefore(st.history, q.getQuoteTime() - spanMs);
            if (base == null) {
                // 历史还不够长（刚加进来的标的还在攒采样），跳过这条规则
                continue;
            }
            BigDecimal delta = q.getPrice().subtract(base.price)
                    .multiply(HUNDRED)
                    .divide(base.price, 2, BigDecimal.ROUND_HALF_UP);
            if (delta.abs().compareTo(BigDecimal.valueOf(r.getPercent())) >= 0) {
                hits.add(new Hit(r, base, delta));
            }
        }

        if (!hits.isEmpty()) {
            String msg = buildAlert(ctx, q, hits);
            if (sendCard(ctx, msg, linkOf(q))) {
                pushed = true;
            }
        }

        st.lastVolume = q.getVolume();
        st.lastAmount = q.getAmount();
        st.prevAmountDelta = amountDelta;
        return pushed;
    }

    /** 采样键：同一只股票被不同用户盯盘时，各自维护一份基线 */
    private static String key(long userId, String code) {
        return userId + "|" + code;
    }

    /** 找出时间戳 <= cutoff 的最近一次采样；没找到返回 null */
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

    /** 当前所有规则里最长的过去时长，按秒计（= maxIntervals × 该用户的轮询间隔秒） */
    private static long maxRuleSeconds(Ctx ctx) {
        int max = 0;
        for (WatchSettings.Rule r : ctx.rules) {
            if (r.getIntervals() > max) {
                max = r.getIntervals();
            }
        }
        if (max <= 0) {
            max = 1;
        }
        return max * ctx.intervalSec;
    }

    /** 一条规则命中：保留规则 + 命中的基准采样 + 计算出的偏离 */
    private static class Hit {
        final WatchSettings.Rule rule;
        final Sample base;
        final BigDecimal delta;

        Hit(WatchSettings.Rule rule, Sample base, BigDecimal delta) {
            this.rule = rule;
            this.base = base;
            this.delta = delta;
        }
    }

    /**
     * 拼钉钉消息（v1.6.3 起为 markdown 卡片）：把同一轮里所有命中的规则合并成一条，
     * 按涨幅取最大的一档作为主措辞；末行附系统配置的行情跳转链接（百度股市通 / 雪球）。
     *
     * <p>措辞分档（绝对值，涨 / 跌对称）：
     * <ul>
     *   <li>&lt; 1.5%  上涨 / 下跌</li>
     *   <li>1.5% ~ 3% 短线快速拉升 / 短线快速下挫</li>
     *   <li>≥ 3%   急速拉升 / 急速下挫</li>
     * </ul>
     * 消息含"过去 Ns 内累计涨幅"与"当前涨跌幅"，并列出拉升成交量 / 拉升成交额。
     * 排版细节统一在 {@link WatchCards}，与推送页（手动实时推送）共用同一份渲染。
     */
    String buildAlert(Ctx ctx, Quote q, List<Hit> hits) {
        BigDecimal maxDelta = BigDecimal.ZERO;
        for (Hit h : hits) {
            if (h.delta.abs().compareTo(maxDelta.abs()) > 0) {
                maxDelta = h.delta;
            }
        }
        boolean up = maxDelta.signum() >= 0;
        BigDecimal absPct = maxDelta.abs();
        String action = phraseFor(absPct, up);

        BigDecimal volDelta = volumeDelta(ctx, q);
        BigDecimal amtDelta = amountDelta(ctx, q);

        // 命中的第一条规则 intervals × 轮询间隔秒 = 这次推送的主要时间范围
        long mainSec = (long) hits.get(0).rule.getIntervals() * ctx.intervalSec;
        return WatchCards.fluctuation(q.getName(), up, action, mainSec,
                absPct.toPlainString(),
                q.priceText(),
                q.changePercentText(),
                volDelta == null ? null : formatVolume(volDelta),
                amtDelta == null ? null : formatAmount(amtDelta));
    }

    /**
     * 该标的的整卡跳转地址：<b>与页面点标的跳的是同一个源</b> ——
     * 系统配置页选的默认目标。拿不到（总开关关闭 / 目标全停 / 拼装异常）返回 null，
     * 卡片照发，只是不挂跳转 —— 跳转是增强，不能反过来卡住告警。
     */
    private String linkOf(Quote q) {
        try {
            return stockLinks.primaryLink(q.getCode(), q.getName());
        } catch (RuntimeException e) {
            log.warn("[watch] 行情跳转地址拼装失败，本条消息不跳转：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 措辞分档：阈值跟用户口头说的口径对齐（<1.5 / 2-3 / >3）。
     * 1.5~2% 区间并入"快速"档；其余按原口径。
     */
    static String phraseFor(BigDecimal absPct, boolean up) {
        // absPct 一定 ≥ 0；按口径分档
        if (up) {
            if (absPct.compareTo(new BigDecimal("1.5")) < 0) return "上涨了";
            if (absPct.compareTo(new BigDecimal("3")) < 0) return "短线快速拉升";
            return "急速拉升";
        } else {
            if (absPct.compareTo(new BigDecimal("1.5")) < 0) return "下跌了";
            if (absPct.compareTo(new BigDecimal("3")) < 0) return "短线快速下挫";
            return "急速下挫";
        }
    }

    /** 拉升成交量 = 上一轮累计成交量到本轮累计成交量的差值（可能为负：缩量就显示 0） */
    private BigDecimal volumeDelta(Ctx ctx, Quote q) {
        if (q.getVolume() == null) {
            return null;
        }
        State st = states.get(key(ctx.userId, q.getCode()));
        if (st == null || st.lastVolume == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal diff = q.getVolume().subtract(st.lastVolume);
        return diff.signum() < 0 ? BigDecimal.ZERO : diff;
    }

    /** 拉升成交额：同上 */
    private BigDecimal amountDelta(Ctx ctx, Quote q) {
        if (q.getAmount() == null) {
            return null;
        }
        State st = states.get(key(ctx.userId, q.getCode()));
        if (st == null || st.lastAmount == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal diff = q.getAmount().subtract(st.lastAmount);
        return diff.signum() < 0 ? BigDecimal.ZERO : diff;
    }

    /**
     * 本轮相对上一轮的累计成交额增量，即"这一个轮询间隔"的成交额（放量判断的输入）。
     *
     * <p>首轮还没有基数、或累计值出现回退（数据异常）时返回 null，表示本轮无法判断放量。
     */
    private static BigDecimal intervalAmountDelta(State st, Quote q) {
        if (q.getAmount() == null || st.lastAmount == null) {
            return null;
        }
        BigDecimal diff = q.getAmount().subtract(st.lastAmount);
        return diff.signum() < 0 ? null : diff;
    }

    /**
     * 本轮相对上一轮的累计成交量增量，即"这一个轮询间隔"的成交量（股）。
     *
     * <p>与 {@link #intervalAmountDelta} 同口径：首轮没有基数、或累计值回退时返回 null。
     */
    private static BigDecimal intervalVolumeDelta(State st, Quote q) {
        if (q.getVolume() == null || st.lastVolume == null) {
            return null;
        }
        BigDecimal diff = q.getVolume().subtract(st.lastVolume);
        return diff.signum() < 0 ? null : diff;
    }

    /**
     * 是否放量：单个轮询间隔成交额超过配置的成交额阈值（万元），
     * 或大于配置倍数 × 上一个间隔成交额。两个阈值都在盯盘页面配置（默认 2000 万 / 10 倍）。
     *
     * @param cur  本轮间隔成交额（元），null 表示无法判断
     * @param prev 上一轮间隔成交额（元），null 表示没有可比基数
     * @param cfg  放量阈值；null 时按默认阈值兜底，避免脏配置把判断打崩
     */
    static boolean isSurge(BigDecimal cur, BigDecimal prev, WatchSettings.SurgeCfg cfg) {
        if (cur == null || cur.signum() <= 0) {
            return false;
        }
        double amountWan = cfg == null ? 2000 : cfg.getAmountWan();
        double times = cfg == null ? 10 : cfg.getTimes();
        BigDecimal threshold = BigDecimal.valueOf(amountWan).multiply(YUAN_PER_WAN);
        if (threshold.signum() > 0 && cur.compareTo(threshold) > 0) {
            return true;
        }
        return prev != null && prev.signum() > 0 && times > 0
                && cur.compareTo(prev.multiply(BigDecimal.valueOf(times))) > 0;
    }

    /** 成交量按"手"显示（v 单位是"股"，1手=100股）：1234 → 1234 手；万手 / 亿手自动进位 */
    public static String formatVolume(BigDecimal v) {
        if (v == null) return "—";
        BigDecimal hand = v.divide(BigDecimal.valueOf(100), 2, BigDecimal.ROUND_HALF_UP);
        if (hand.compareTo(YI_HAND) >= 0) {
            return hand.divide(YI_HAND, 2, BigDecimal.ROUND_HALF_UP).toPlainString() + " 亿手";
        }
        if (hand.compareTo(WAN_HAND) >= 0) {
            return hand.divide(WAN_HAND, 2, BigDecimal.ROUND_HALF_UP).toPlainString() + " 万手";
        }
        return hand.toPlainString() + " 手";
    }

    /** 成交额按"万元"显示 */
    public static String formatAmount(BigDecimal v) {
        if (v == null) return "—";
        // v 单位是"元"
        BigDecimal wan = v.divide(BigDecimal.valueOf(10000L), 2, BigDecimal.ROUND_HALF_UP);
        if (wan.compareTo(BigDecimal.valueOf(10000)) >= 0) {
            return wan.divide(BigDecimal.valueOf(10000), 2, BigDecimal.ROUND_HALF_UP).toPlainString() + " 亿元";
        }
        return wan.toPlainString() + " 万元";
    }

    // ============ 涨跌停 ============

    /** 封板阈值（百分比）：名称含 ST 是 5%，创业板 30x 与科创板 688 是 20%，其余主板 10% */
    private BigDecimal limitThreshold(Quote q) {
        return LimitRules.threshold(q.getName(), q.getCode());
    }

    /**
     * 判断当前是否封板：<b>原规则</b>（现价贴当日最高/最低价且涨跌幅达标）
     * <b>加上</b> v1.6.8 的「连续三次同价」，两条同时成立才算封板。
     *
     * @param flatCount 连续同价轮数，由 {@link LimitRules#nextFlatCount} 逐轮累计
     * @return 1 涨停 / 0 未涨跌停 / -1 跌停
     */
    private int limitStateOf(Quote q, int flatCount) {
        return LimitRules.stateOf(q.getPrice(), q.changePercent(), q.getHigh(), q.getLow(),
                limitThreshold(q), flatCount);
    }

    /** 行情快照的日期（yyyy-MM-dd）：用来判断跨日、重置连续同价计数 */
    private static String quoteDayOf(Quote q) {
        String t = q == null ? null : q.getTimeText();
        return t != null && t.length() >= 10 ? t.substring(0, 10) : "";
    }

    /** 封板状态的中文说法，只给日志用 */
    private static String limitWord(int state) {
        if (state == LIMIT_UP) {
            return "涨停";
        }
        return state == LIMIT_DOWN ? "跌停" : "未涨跌停";
    }

    /**
     * 推送封板 / 开板通知。
     *
     * <p>消息必须包含三要素：本窗口成交量、本窗口成交额、总成交额。
     * 前两项是"这一个轮询间隔"相对上一轮的增量（首轮或数据回退时取不到，回落显示 —）；
     * 总成交额是当日累计值，直接看封板力度。
     *
     * @param state       涨停还是跌停
     * @param closed      true = 刚封上板，false = 刚打开板
     * @param windowVol   本窗口成交量（股），null 表示无法判断
     * @param windowAmt   本窗口成交额（元），null 表示无法判断
     */
    private void sendLimitAlert(Ctx ctx, Quote q, int state, boolean closed,
                                BigDecimal windowVol, BigDecimal windowAmt) {
        String msg = WatchCards.limit(q.getName(), state, closed,
                q.priceText(),
                q.changePercentText(),
                windowVol == null ? null : formatVolume(windowVol),
                windowAmt == null ? null : formatAmount(windowAmt),
                q.getAmount() == null ? null : formatAmount(q.getAmount()));
        sendCard(ctx, msg, linkOf(q));
    }

    /**
     * 告警卡片统一出口：前缀（关键词 + 主机 + 时刻）拼在正文最前，失败不重试不抛异常。
     *
     * <p>{@code linkUrl} 非空时投「整卡可点」的形态：点消息任意位置都跳到系统配置的
     * 跳转源；为空（没配 / 全停 / 拼不出来）就退回普通 markdown 卡片，消息照发。
     */
    private boolean sendCard(Ctx ctx, String content, String linkUrl) {
        NotifyMessage.Builder b = NotifyMessage.to(ctx.webhook)
                .prefix(pushPrefix())
                .content(content)
                .cardTitle(WatchCards.titleOf(content))
                .markdown();
        if (linkUrl != null && !linkUrl.trim().isEmpty()) {
            b.link(linkUrl.trim());
        }
        NotifyMessage message = b.build();
        if (notify.send(message)) {
            log.info("[watch] 已推送（用户 {}）：{}", ctx.userId, NotifyText.oneLine(content));
            return true;
        }
        log.warn("[watch] 未推送（没有可用机器人或被闸门拦下），用户 {}，内容：{}",
                ctx.userId, NotifyText.oneLine(content));
        return false;
    }

    /**
     * 推送"涨停 / 跌停放量"通知。
     *
     * <p>成交额说的是"本区间 vs 上区间"：本区间 = 本轮轮询间隔的成交额增量，
     * 上区间 = 上一个轮询间隔的增量，两者可比时才给出放大倍数。成交量同样取本区间增量。
     *
     * @return 是否真的推成功（失败也照样记状态，跟封板通知一个口径，不逐轮重试刷屏）
     */
    private boolean sendSurgeAlert(Ctx ctx, Quote q, int state, BigDecimal curAmount, BigDecimal prevAmount) {
        String timesText = null;
        if (prevAmount != null && prevAmount.signum() > 0
                && curAmount != null && curAmount.signum() > 0) {
            timesText = curAmount.divide(prevAmount, 1, BigDecimal.ROUND_HALF_UP).toPlainString() + " 倍";
        }
        String msg = WatchCards.surge(q.getName(), state,
                q.priceText(),
                q.changePercentText(),
                curAmount == null ? null : formatAmount(curAmount),
                prevAmount == null ? null : formatAmount(prevAmount),
                timesText,
                formatVolume(volumeDelta(ctx, q)));
        sendCard(ctx, msg, linkOf(q));
        // 与封板通知一个口径：发送失败也照样记状态，不逐轮重试刷屏；
        // 返回值只用于「本轮触发条数」统计，与是否记状态无关
        return true;
    }
}
