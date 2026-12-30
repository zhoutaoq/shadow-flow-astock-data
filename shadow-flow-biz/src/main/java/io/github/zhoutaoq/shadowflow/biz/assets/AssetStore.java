package io.github.zhoutaoq.shadowflow.biz.assets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import io.github.zhoutaoq.shadowflow.biz.store.DataDir;
import io.github.zhoutaoq.shadowflow.biz.watch.TradeSessions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「我的资产」配置的唯一来源：<b>每个用户一份</b>，内存里留一份，落盘一份 JSON。
 *
 * <p>结构上与盯盘配置（{@code WatchConfigStore}）同款：内存先改（保存即生效）再落盘（重启还在），
 * 落盘失败只记日志。资产是用户私人数据，按 {@code userId} 隔离 ——
 * 中国权益资产那行不在文件里（代码内置、实时算），这里只管手工项与每日快照。
 */
@Component
public class AssetStore {

    private static final Logger log = LoggerFactory.getLogger(AssetStore.class);

    /** 每个用户一个落盘文件：assets/assets-{userId}.json */
    private static final String FILE_PREFIX = "assets/assets-";
    private static final String FILE_SUFFIX = ".json";

    /** 手工资产项上限：一页表格扫一眼就该看完的量 */
    private static final int MAX_ITEMS = 50;
    /** 资产名长度上限：表格一列的宽度 */
    private static final int MAX_NAME_LEN = 20;
    /** 单笔金额上限（元）：一万亿，防手滑多打几个零把整页数字挤爆 */
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000000");
    /** 快照保留天数：每日盈亏只需要最近一天，留 90 天给以后看走势留余地 */
    private static final int SNAPSHOT_DAYS = 90;
    /** 变更明细保留天数：按天合并后量很小，留一年供对账 */
    private static final int CHANGE_LOG_DAYS = 365;
    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final DataDir dataDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ObjectWriter writer = new ObjectMapper().writerWithDefaultPrettyPrinter();
    private final Map<Long, AssetSettings> byUser = new ConcurrentHashMap<>();

    public AssetStore(DataDir dataDir) {
        this.dataDir = dataDir;
    }

    /** 当前配置的一份拷贝，外部改它不影响内存 */
    public synchronized AssetSettings snapshot(long userId) {
        return copy(get(userId));
    }

    /**
     * 保存手工资产项（整份覆盖）：先改内存（立刻生效）再落盘。
     *
     * <p>保存即一次人为变更：变更明细按「日期 + 名称」合并落一条（一天改多次只留当天
     * 最后一次），改名视同删旧建新，明细跟着名字走；删掉的项历史保留。
     *
     * @return 校验并规范化后的最新配置
     */
    public synchronized AssetSettings updateItems(long userId, List<AssetSettings.AssetItem> incoming,
                                                  Boolean equityInPie) {
        AssetSettings s = get(userId);
        List<AssetSettings.AssetItem> normalized = normalizeItems(incoming);
        s.setItems(normalized);
        if (equityInPie != null) {
            s.setEquityInPie(equityInPie);
        }
        recordChanges(s, normalized);
        persist(userId, s);
        log.info("[assets] 用户 {} 的资产项已更新：{} 项", userId, s.getItems().size());
        return copy(s);
    }

    /** 保存负债项（整份覆盖）：信用卡记初始/当前额度，一般负债记金额，均按用户隔离落盘 */
    public synchronized AssetSettings updateLiabilities(long userId, List<AssetSettings.LiabilityItem> incoming) {
        AssetSettings s = get(userId);
        s.setLiabilities(normalizeLiabilities(incoming));
        persist(userId, s);
        log.info("[assets] 用户 {} 的负债项已更新：{} 项", userId, s.getLiabilities().size());
        return copy(s);
    }

    /** 落一份当日的权益行快照（同日覆盖）：盈亏明细按天看的就是这份记录 */
    public synchronized void recordEquitySnapshot(long userId, AssetSettings.EquitySnapshot snap) {
        if (snap == null || snap.getDate() == null) {
            return;
        }
        AssetSettings s = get(userId);
        List<AssetSettings.EquitySnapshot> snaps = new ArrayList<>();
        for (AssetSettings.EquitySnapshot old : s.getEquitySnapshots()) {
            if (old.getDate() != null && !old.getDate().equals(snap.getDate())) {
                snaps.add(old);
            }
        }
        snaps.add(snap);
        snaps.sort(Comparator.comparing(AssetSettings.EquitySnapshot::getDate));
        while (snaps.size() > SNAPSHOT_DAYS) {
            snaps.remove(0);
        }
        s.setEquitySnapshots(snaps);
        persist(userId, s);
    }

    /** 落一份当日的合计行快照（同日覆盖）：合计明细与走势看的就是这份记录 */
    public synchronized void recordTotalSnapshot(long userId, AssetSettings.TotalSnapshot snap) {
        if (snap == null || snap.getDate() == null) {
            return;
        }
        AssetSettings s = get(userId);
        List<AssetSettings.TotalSnapshot> snaps = new ArrayList<>();
        for (AssetSettings.TotalSnapshot old : s.getTotalSnapshots()) {
            if (old.getDate() != null && !old.getDate().equals(snap.getDate())) {
                snaps.add(old);
            }
        }
        snaps.add(snap);
        snaps.sort(Comparator.comparing(AssetSettings.TotalSnapshot::getDate));
        while (snaps.size() > SNAPSHOT_DAYS) {
            snaps.remove(0);
        }
        s.setTotalSnapshots(snaps);
        persist(userId, s);
    }

    /** 权益行按天明细（日期升序）：落盘值原样返回，不做实时重算 */
    public synchronized List<AssetSettings.EquitySnapshot> equityHistory(long userId) {
        return copyEquity(get(userId).getEquitySnapshots());
    }

    /** 合计行按天明细（日期升序）：落盘值原样返回 */
    public synchronized List<AssetSettings.TotalSnapshot> totalHistory(long userId) {
        List<AssetSettings.TotalSnapshot> out = new ArrayList<>();
        for (AssetSettings.TotalSnapshot s : get(userId).getTotalSnapshots()) {
            out.add(new AssetSettings.TotalSnapshot(s.getDate(), s.getInitial(), s.getTotalValue(), s.getProfit(), s.getLiabilities()));
        }
        return out;
    }

    /** 某个手工项的变更明细（日期升序）：名称没匹配过返回空表 */
    public synchronized List<AssetSettings.ChangeRecord> changeHistory(long userId, String name) {
        List<AssetSettings.ChangeRecord> out = new ArrayList<>();
        if (name == null || name.trim().isEmpty()) {
            return out;
        }
        for (AssetSettings.ChangeRecord r : get(userId).getChangeLog()) {
            if (name.trim().equals(r.getName())) {
                out.add(new AssetSettings.ChangeRecord(r.getDate(), r.getName(), r.getInitial(), r.getMarketValue()));
            }
        }
        return out;
    }

    /** 变更明细合并：以「日期 + 名称」为键当天覆盖，按日期排序后裁剪到保留天数 */
    private static void recordChanges(AssetSettings s, List<AssetSettings.AssetItem> items) {
        String today = TradeSessions.nowCn().format(YMD);
        Map<String, AssetSettings.ChangeRecord> merged = new LinkedHashMap<>();
        for (AssetSettings.ChangeRecord old : s.getChangeLog()) {
            if (old.getDate() != null && old.getName() != null) {
                merged.put(old.getDate() + "|" + old.getName(), old);
            }
        }
        for (AssetSettings.AssetItem r : items) {
            merged.put(today + "|" + r.getName(),
                    new AssetSettings.ChangeRecord(today, r.getName(), r.getInitial(), r.getMarketValue()));
        }
        List<AssetSettings.ChangeRecord> out = new ArrayList<>(merged.values());
        out.sort(Comparator.comparing(AssetSettings.ChangeRecord::getDate));
        // 按日期裁剪（yyyy-MM-dd 字典序即时间序）：保留近一年的变更
        String cutoff = TradeSessions.nowCn().minusDays(CHANGE_LOG_DAYS).format(YMD);
        while (!out.isEmpty() && out.get(0).getDate() != null && out.get(0).getDate().compareTo(cutoff) < 0) {
            out.remove(0);
        }
        s.setChangeLog(out);
    }

    /**
     * 落一份当日的手工项市值快照（同日覆盖）。
     *
     * <p>在看页面时顺手记 —— 快照只服务于「每日盈亏」，没人看就没有当日的值，
     * 那一天的每日盈亏显示 —，是如实而不是缺陷。
     */
    public synchronized void recordSnapshot(long userId, Map<String, BigDecimal> values) {
        recordSnapshot(userId, TradeSessions.nowCn().format(YMD), values);
    }

    /** 落一份指定日期的手工项市值快照（同日覆盖）：给补数用，正常访问只落今天 */
    public synchronized void recordSnapshot(long userId, String date, Map<String, BigDecimal> values) {
        if (values == null || values.isEmpty() || date == null) {
            return;
        }
        AssetSettings s = get(userId);
        List<AssetSettings.DaySnapshot> snaps = new ArrayList<>();
        for (AssetSettings.DaySnapshot old : s.getSnapshots()) {
            if (old.getDate() != null && !date.equals(old.getDate())) {
                snaps.add(old);
            }
        }
        snaps.add(new AssetSettings.DaySnapshot(date, new LinkedHashMap<>(values)));
        snaps.sort(Comparator.comparing(AssetSettings.DaySnapshot::getDate));
        while (snaps.size() > SNAPSHOT_DAYS) {
            snaps.remove(0);
        }
        s.setSnapshots(snaps);
        persist(userId, s);
    }

    /** 最近一个非今日的快照值：名称 → 市值；没有历史快照返回 null（每日盈亏显示 —） */
    public synchronized Map<String, BigDecimal> previousValues(long userId, String today) {
        AssetSettings s = get(userId);
        AssetSettings.DaySnapshot hit = null;
        for (AssetSettings.DaySnapshot snap : s.getSnapshots()) {
            if (snap.getDate() == null || snap.getDate().equals(today)) {
                continue;
            }
            hit = snap;
        }
        return hit == null ? null : new LinkedHashMap<>(hit.getValues());
    }

    /** 该用户配置的落盘路径（排查用） */
    public Path getFile(long userId) {
        return dataDir.file(FILE_PREFIX + userId + FILE_SUFFIX);
    }

    /** 已经有资产配置的用户：扫数据目录里的 assets-{userId}.json，没打开过资产页的不算 */
    public List<Long> listUserIds() {
        List<Long> out = new ArrayList<>();
        Path dir = dataDir.root().resolve("assets");
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "assets-*.json")) {
            for (Path p : files) {
                String name = p.getFileName().toString();
                String id = name.substring("assets-".length(), name.length() - FILE_SUFFIX.length());
                try {
                    out.add(Long.parseLong(id));
                } catch (NumberFormatException ignore) {
                    // 不是 assets-{数字}.json 的文件跳过
                }
            }
        } catch (IOException e) {
            log.warn("[assets] 扫描资产配置目录失败 {}：{}", dir, e.getMessage());
        }
        out.sort(Long::compareTo);
        return out;
    }

    /* ---------------- 内部实现 ---------------- */

    private synchronized AssetSettings get(long userId) {
        AssetSettings s = byUser.get(userId);
        if (s != null) {
            return s;
        }
        s = loadOrDefaults(userId);
        byUser.put(userId, s);
        return s;
    }

    private AssetSettings loadOrDefaults(long userId) {
        Path p = getFile(userId);
        if (Files.isRegularFile(p)) {
            try {
                String json = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                AssetSettings loaded = mapper.readValue(json, AssetSettings.class);
                if (loaded != null) {
                    loaded.setItems(normalizeItems(loaded.getItems()));
                    loaded.setLiabilities(normalizeLiabilities(loaded.getLiabilities()));
                    log.info("[assets] 用户 {} 的资产配置已载入 {}：{} 项", userId, p, loaded.getItems().size());
                    return loaded;
                }
            } catch (Exception e) {
                log.warn("[assets] 资产配置文件解析失败 {}：{}，改用默认项", p, e.getMessage());
            }
        }
        // 还没有落盘文件：给默认的 存款 / 债券 / 黄金 三项（中国权益资产是代码内置，不落盘）
        AssetSettings s = new AssetSettings();
        List<AssetSettings.AssetItem> defaults = new ArrayList<>();
        defaults.add(new AssetSettings.AssetItem("存款", BigDecimal.ZERO, BigDecimal.ZERO));
        defaults.add(new AssetSettings.AssetItem("债券", BigDecimal.ZERO, BigDecimal.ZERO));
        defaults.add(new AssetSettings.AssetItem("黄金", BigDecimal.ZERO, BigDecimal.ZERO));
        s.setItems(normalizeItems(defaults));
        persist(userId, s);
        return s;
    }

    /** 手工项规范化：名称去空去重、金额夹到 0 ~ 上限、数量截断 */
    private List<AssetSettings.AssetItem> normalizeItems(List<AssetSettings.AssetItem> src) {
        List<AssetSettings.AssetItem> in = src == null ? new ArrayList<>() : src;
        List<AssetSettings.AssetItem> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (AssetSettings.AssetItem r : in) {
            if (r == null) {
                continue;
            }
            String name = r.getName() == null ? "" : r.getName().trim();
            if (name.isEmpty() || !seen.add(name)) {
                continue;
            }
            if (name.length() > MAX_NAME_LEN) {
                name = name.substring(0, MAX_NAME_LEN);
            }
            out.add(new AssetSettings.AssetItem(name, clampAmount(r.getInitial()), clampAmount(r.getMarketValue()),
                    r.getIncludeInPie()));
            if (out.size() >= MAX_ITEMS) {
                log.warn("[assets] 资产项超过 {} 个，多余的已忽略", MAX_ITEMS);
                break;
            }
        }
        return out;
    }

    private List<AssetSettings.LiabilityItem> normalizeLiabilities(List<AssetSettings.LiabilityItem> src) {
        List<AssetSettings.LiabilityItem> in = src == null ? new ArrayList<>() : src;
        List<AssetSettings.LiabilityItem> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (AssetSettings.LiabilityItem r : in) {
            if (r == null) {
                continue;
            }
            String name = r.getName() == null ? "" : r.getName().trim();
            if (name.isEmpty() || !seen.add(name)) {
                continue;
            }
            if (name.length() > MAX_NAME_LEN) {
                name = name.substring(0, MAX_NAME_LEN);
            }
            String type = "credit".equals(r.getType()) ? "credit" : "general";
            if ("credit".equals(type)) {
                out.add(new AssetSettings.LiabilityItem(name, type,
                        clampAmount(r.getInitialLimit()), clampAmount(r.getCurrentLimit()), BigDecimal.ZERO,
                        r.getIncludeInPie()));
            } else {
                out.add(new AssetSettings.LiabilityItem(name, type,
                        BigDecimal.ZERO, BigDecimal.ZERO, clampAmount(r.getAmount()), r.getIncludeInPie()));
            }
            if (out.size() >= MAX_ITEMS) {
                log.warn("[assets] 负债项超过 {} 个，多余的已忽略", MAX_ITEMS);
                break;
            }
        }
        return out;
    }

    private static BigDecimal clampAmount(BigDecimal v) {
        if (v == null || v.signum() < 0) {
            return BigDecimal.ZERO;
        }
        return v.compareTo(MAX_AMOUNT) > 0 ? MAX_AMOUNT : v;
    }

    private AssetSettings copy(AssetSettings s) {
        AssetSettings copy = new AssetSettings();
        List<AssetSettings.AssetItem> items = new ArrayList<>(s.getItems().size());
        for (AssetSettings.AssetItem r : s.getItems()) {
            items.add(new AssetSettings.AssetItem(r.getName(), r.getInitial(), r.getMarketValue(), r.getIncludeInPie()));
        }
        copy.setItems(items);
        copy.setEquityInPie(s.getEquityInPie());
        List<AssetSettings.DaySnapshot> snaps = new ArrayList<>(s.getSnapshots().size());
        for (AssetSettings.DaySnapshot snap : s.getSnapshots()) {
            snaps.add(new AssetSettings.DaySnapshot(snap.getDate(), new LinkedHashMap<>(snap.getValues())));
        }
        copy.setSnapshots(snaps);
        copy.setEquitySnapshots(copyEquity(s.getEquitySnapshots()));
        List<AssetSettings.TotalSnapshot> totals = new ArrayList<>(s.getTotalSnapshots().size());
        for (AssetSettings.TotalSnapshot t : s.getTotalSnapshots()) {
            totals.add(new AssetSettings.TotalSnapshot(t.getDate(), t.getInitial(), t.getTotalValue(), t.getProfit(), t.getLiabilities()));
        }
        copy.setTotalSnapshots(totals);
        List<AssetSettings.ChangeRecord> logs = new ArrayList<>(s.getChangeLog().size());
        for (AssetSettings.ChangeRecord r : s.getChangeLog()) {
            logs.add(new AssetSettings.ChangeRecord(r.getDate(), r.getName(), r.getInitial(), r.getMarketValue()));
        }
        copy.setChangeLog(logs);
        List<AssetSettings.LiabilityItem> liabilities = new ArrayList<>(s.getLiabilities().size());
        for (AssetSettings.LiabilityItem r : s.getLiabilities()) {
            liabilities.add(new AssetSettings.LiabilityItem(r.getName(), r.getType(),
                    r.getInitialLimit(), r.getCurrentLimit(), r.getAmount(), r.getIncludeInPie()));
        }
        copy.setLiabilities(liabilities);
        return copy;
    }

    private static List<AssetSettings.EquitySnapshot> copyEquity(List<AssetSettings.EquitySnapshot> src) {
        List<AssetSettings.EquitySnapshot> out = new ArrayList<>(src.size());
        for (AssetSettings.EquitySnapshot snap : src) {
            out.add(new AssetSettings.EquitySnapshot(snap.getDate(), snap.getInitial(),
                    snap.getTotalValue(), snap.getProfit()));
        }
        return out;
    }

    /** 写盘；失败只记日志，不影响内存里已经生效的配置 */
    private void persist(long userId, AssetSettings s) {
        Path target = getFile(userId);
        try {
            Files.write(target, writer.writeValueAsString(copy(s)).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("[assets] 资产配置落盘失败 {}：{}（内存里的配置仍然生效）", target, e.getMessage());
        }
    }
}
