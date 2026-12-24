package io.github.zhoutaoq.shadowflow.biz.watch;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import io.github.zhoutaoq.shadowflow.biz.store.DataDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 板块监控配置的唯一来源：<b>全系统一份</b>，内存里留一份，落盘一份 JSON。
 *
 * <p>与盯盘配置（{@link WatchConfigStore}，每人一份）是两条独立链路：
 * 板块监控不分用户、告警只进系统级机器人，所以这里没有 userId 维度，
 * 只有「一份配置 + 一份落盘文件」（{@code ./data/watch/board-watch.json}）。
 *
 * <p>页面保存时先改内存再落盘：内存这步保证「保存完立刻生效」，
 * 落盘这步保证重启后还在。落盘失败不影响本次生效，只记日志。
 *
 * <p><b>个股数量 2-6 的口径</b>：这是"要不要监控"的运行期条件，不是配置合法性 ——
 * 见 {@link #normalize}，数量不对的板块原样保留，补齐后下一轮自动开始（引擎读取侧过滤）。
 */
@Component
public class BoardWatchStore {

    private static final Logger log = LoggerFactory.getLogger(BoardWatchStore.class);

    /** 落盘位置：与盯盘配置同目录 */
    private static final String FILE = "watch/board-watch.json";

    /** 需求口径：每个板块的个股数量必须在这个范围内才被监控 */
    public static final int MIN_BOARD_STOCKS = 2;
    public static final int MAX_BOARD_STOCKS = 6;

    /**
     * 间隔与阈值的允许范围，防止页面上填出把进程拖垮的值。
     *
     * <p>间隔下限 3s 与盯盘同源：新浪行情接口本身是秒级刷新的，再快只会重复取到同一笔快照。
     */
    private static final long MIN_INTERVAL = 3, MAX_INTERVAL = 3600;
    private static final double MIN_SPEED_PERCENT = 0.1, MAX_SPEED_PERCENT = 20;
    /** 涨速异动最少只数：需求"超过 2 只"，上限放开到板块容量，页面按需调 */
    private static final int MIN_SPEED_COUNT = 2, MAX_SPEED_COUNT = 10;
    private static final int MIN_COOLDOWN = 1, MAX_COOLDOWN = 60;
    /** 板块与个股的容量上限：每轮并发查一遍，太多既慢又容易被行情接口限流 */
    private static final int MAX_BOARDS = 20;
    private static final int MAX_STOCKS_PER_BOARD = 20;
    /** 板块名长度上限：只进通知标题与冷却键，太长会把卡片标题挤爆 */
    private static final int MAX_NAME_LEN = 12;

    private final DataDir dataDir;
    private final ObjectProvider<StockNameIndex> indexProvider;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ObjectWriter writer = new ObjectMapper().writerWithDefaultPrettyPrinter();
    private final List<ChangeListener> listeners = new CopyOnWriteArrayList<>();

    /** 内存里的当前配置（唯一一份） */
    private BoardWatchSettings current;

    public BoardWatchStore(DataDir dataDir, ObjectProvider<StockNameIndex> indexProvider) {
        this.dataDir = dataDir;
        this.indexProvider = indexProvider;
    }

    /** 配置变更回调：调度器用它按新的开关/间隔重排定时任务 */
    @FunctionalInterface
    public interface ChangeListener {
        void onChanged(BoardWatchSettings settings);
    }

    @PostConstruct
    public void init() {
        loadOrDefaults();
    }

    /** 当前配置的一份拷贝，外部改它不会影响内存里的值 */
    public synchronized BoardWatchSettings snapshot() {
        return copy(current);
    }

    /**
     * 保存配置：先更新内存（立刻生效），再落盘。
     *
     * @return 校验并规范化后的最新配置
     */
    public synchronized BoardWatchSettings update(BoardWatchSettings incoming) {
        if (incoming == null) {
            return snapshot();
        }
        normalize(incoming);
        current = incoming;
        persist(incoming);
        for (ChangeListener l : listeners) {
            try {
                l.onChanged(copy(incoming));
            } catch (Exception e) {
                log.warn("[board] 配置变更回调失败: {}", e.getMessage());
            }
        }
        log.info("[board] 板块监控配置已更新：开关 {}，间隔 {}s，涨速 {}%/{} 只，冷却 {} 分钟，{} 个板块",
                incoming.isEnabled(), incoming.getIntervalSeconds(), incoming.getSpeedPercent(),
                incoming.getSpeedMinCount(), incoming.getCooldownMinutes(), incoming.getBoards().size());
        return copy(incoming);
    }

    /** 落盘路径（页面展示与排查用） */
    public Path getFile() {
        return dataDir.file(FILE);
    }

    public void addListener(ChangeListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /* ---------------- 内部实现 ---------------- */

    private void loadOrDefaults() {
        Path p = getFile();
        if (Files.isRegularFile(p)) {
            try {
                String json = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                BoardWatchSettings loaded = mapper.readValue(json, BoardWatchSettings.class);
                if (loaded != null) {
                    normalize(loaded);
                    current = loaded;
                    log.info("[board] 板块监控配置已载入 {}：开关 {}，{} 个板块", p,
                            loaded.isEnabled(), loaded.getBoards().size());
                    return;
                }
            } catch (Exception e) {
                log.warn("[board] 板块监控配置文件解析失败 {}：{}，改用默认值", p, e.getMessage());
            }
        }
        // 还没有落盘文件：落一份默认值，让页面第一次保存前就有明确的"关闭"状态
        BoardWatchSettings s = new BoardWatchSettings();
        normalize(s);
        current = s;
        persist(s);
        log.info("[board] 板块监控配置落盘位置 {}（开关 {}）", p, s.isEnabled());
    }

    /**
     * 校验并规范化：数值夹到允许范围、板块名去空去重、个股按名录过滤。
     *
     * <p>与 {@link WatchConfigStore#normalize} 同风格：截断/剔除而不是报错，
     * 页面上填出再离谱的值也存得进去、跑得起来。
     */
    private void normalize(BoardWatchSettings s) {
        s.setIntervalSeconds(clamp(s.getIntervalSeconds(), MIN_INTERVAL, MAX_INTERVAL));
        s.setSpeedPercent(clamp(s.getSpeedPercent(), MIN_SPEED_PERCENT, MAX_SPEED_PERCENT));
        s.setSpeedMinCount((int) clamp(s.getSpeedMinCount(), MIN_SPEED_COUNT, MAX_SPEED_COUNT));
        s.setCooldownMinutes((int) clamp(s.getCooldownMinutes(), MIN_COOLDOWN, MAX_COOLDOWN));

        List<BoardWatchSettings.Board> src = s.getBoards() == null ? new ArrayList<>() : s.getBoards();
        List<BoardWatchSettings.Board> out = new ArrayList<>();
        Set<String> seenNames = new LinkedHashSet<>();
        for (BoardWatchSettings.Board b : src) {
            if (b == null) {
                continue;
            }
            String name = b.getName() == null ? "" : b.getName().trim();
            if (name.isEmpty() || !seenNames.add(name)) {
                continue;
            }
            if (name.length() > MAX_NAME_LEN) {
                name = name.substring(0, MAX_NAME_LEN);
            }
            BoardWatchSettings.Board nb = new BoardWatchSettings.Board();
            nb.setName(name);
            nb.setStocks(normalizeStocks(b.getStocks()));
            out.add(nb);
            if (out.size() >= MAX_BOARDS) {
                log.warn("[board] 板块超过 {} 个，多余的已忽略", MAX_BOARDS);
                break;
            }
        }
        s.setBoards(out);
    }

    /** 板块内个股：只收沪深 A 股、板块内去重、名称缺失按名录补 */
    private List<BoardWatchSettings.StockRef> normalizeStocks(List<BoardWatchSettings.StockRef> src) {
        List<BoardWatchSettings.StockRef> in = src == null ? new ArrayList<>() : src;
        List<BoardWatchSettings.StockRef> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (BoardWatchSettings.StockRef r : in) {
            if (r == null || r.getCode() == null) {
                continue;
            }
            String code = r.getCode().trim();
            if (!StockNameIndex.isAShare(code) || !seen.add(code)) {
                continue;
            }
            if (out.size() >= MAX_STOCKS_PER_BOARD) {
                log.warn("[board] 单板块个股超过 {} 只，多余的已忽略", MAX_STOCKS_PER_BOARD);
                break;
            }
            String name = r.getName() == null ? "" : r.getName().trim();
            if (name.isEmpty()) {
                StockNameIndex index = indexProvider.getIfAvailable();
                String resolved = index == null ? null : index.nameOf(code);
                name = resolved == null ? "" : resolved;
            }
            out.add(new BoardWatchSettings.StockRef(code, name));
        }
        return out;
    }

    private static long clamp(long v, long min, long max) {
        return Math.max(min, Math.min(v, max));
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(v, max));
    }

    /** 深拷贝一份，外部改动不影响内存 */
    private BoardWatchSettings copy(BoardWatchSettings s) {
        BoardWatchSettings copy = new BoardWatchSettings();
        copy.setEnabled(s.isEnabled());
        copy.setIntervalSeconds(s.getIntervalSeconds());
        copy.setSpeedPercent(s.getSpeedPercent());
        copy.setSpeedMinCount(s.getSpeedMinCount());
        copy.setCooldownMinutes(s.getCooldownMinutes());
        List<BoardWatchSettings.Board> boards = new ArrayList<>(s.getBoards().size());
        for (BoardWatchSettings.Board b : s.getBoards()) {
            BoardWatchSettings.Board nb = new BoardWatchSettings.Board();
            nb.setName(b.getName());
            List<BoardWatchSettings.StockRef> refs = new ArrayList<>(b.getStocks().size());
            for (BoardWatchSettings.StockRef r : b.getStocks()) {
                refs.add(new BoardWatchSettings.StockRef(r.getCode(), r.getName()));
            }
            nb.setStocks(refs);
            boards.add(nb);
        }
        copy.setBoards(boards);
        return copy;
    }

    /**
     * 写盘；失败只记日志，不影响内存里已经生效的配置。
     *
     * <p>接「要写的内容」而不是现取 {@link #snapshot()}：首启生成默认配置时
     * {@link #current} 还没赋值，现取拿到的是 null。
     */
    private void persist(BoardWatchSettings s) {
        Path target = getFile();
        try {
            Files.write(target, writer.writeValueAsString(copy(s)).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("[board] 板块监控配置落盘失败 {}：{}（内存里的配置仍然生效）", target, e.getMessage());
        }
    }
}
