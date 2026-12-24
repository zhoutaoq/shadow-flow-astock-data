package io.github.zhoutaoq.shadowflow.biz.web;

import io.github.zhoutaoq.shadowflow.biz.auth.AuthContext;
import io.github.zhoutaoq.shadowflow.biz.model.ApiResponse;
import io.github.zhoutaoq.shadowflow.biz.watch.BoardWatchSettings;
import io.github.zhoutaoq.shadowflow.biz.watch.BoardWatchStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 板块监控配置的读写接口：只有超管能进出。
 *
 * <p>与「菜单配置」「数据迁移」同一口径：路径挂在 {@code /api/admin/**} 下，
 * 拦截器已保证「已登录」，超管身份这里再判一次 —— 防的是以后有人把路径
 * 从拦截器里摘掉后接口裸奔。
 *
 * <p>板块监控是系统级单份配置（见 {@link BoardWatchStore}），没有用户维度；
 * 保存动作由 store 完成：先改内存（立刻生效）再落盘，
 * 调度器监听到开关/间隔变更会重排定时任务。
 */
@RestController
@RequestMapping("/api/admin/board-watch")
public class AdminBoardWatchController {

    /** 页面要展示的输入范围，与 BoardWatchStore 里的校验保持一致 */
    private static final long MIN_INTERVAL = 3, MAX_INTERVAL = 3600;
    private static final double MIN_SPEED_PERCENT = 0.1, MAX_SPEED_PERCENT = 20;
    private static final int MIN_SPEED_COUNT = 2, MAX_SPEED_COUNT = 10;
    private static final int MIN_COOLDOWN = 1, MAX_COOLDOWN = 60;
    private static final int MAX_BOARDS = 20;
    private static final int MAX_STOCKS_PER_BOARD = 20;
    private static final int MAX_NAME_LEN = 12;

    private final BoardWatchStore store;

    public AdminBoardWatchController(BoardWatchStore store) {
        this.store = store;
    }

    @GetMapping("/config")
    public ApiResponse<Map<String, Object>> get() {
        requireAdmin();
        return ApiResponse.ok(buildData(store.snapshot()));
    }

    @PutMapping("/config")
    public ApiResponse<Map<String, Object>> save(@RequestBody(required = false) BoardWatchSettings body) {
        requireAdmin();
        if (body == null) {
            return ApiResponse.fail("配置内容为空");
        }
        return ApiResponse.ok(buildData(store.update(body)), "已保存并生效");
    }

    private void requireAdmin() {
        if (!AuthContext.isAdmin()) {
            throw new IllegalArgumentException("只有超管可以修改板块监控配置");
        }
    }

    private Map<String, Object> buildData(BoardWatchSettings s) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", s.isEnabled());
        data.put("intervalSeconds", s.getIntervalSeconds());
        data.put("speedPercent", s.getSpeedPercent());
        data.put("speedMinCount", s.getSpeedMinCount());
        data.put("cooldownMinutes", s.getCooldownMinutes());
        List<Map<String, Object>> boards = new ArrayList<>(s.getBoards().size());
        for (BoardWatchSettings.Board b : s.getBoards()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", b.getName());
            one.put("stocks", b.getStocks());
            boards.add(one);
        }
        data.put("boards", boards);
        data.put("configFile", store.getFile() == null ? "" : store.getFile().toString());
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("minBoardStocks", BoardWatchStore.MIN_BOARD_STOCKS);
        limits.put("maxBoardStocks", BoardWatchStore.MAX_BOARD_STOCKS);
        limits.put("maxBoards", MAX_BOARDS);
        limits.put("maxStocksPerBoard", MAX_STOCKS_PER_BOARD);
        limits.put("maxNameLen", MAX_NAME_LEN);
        limits.put("minInterval", MIN_INTERVAL);
        limits.put("maxInterval", MAX_INTERVAL);
        limits.put("minSpeedPercent", MIN_SPEED_PERCENT);
        limits.put("maxSpeedPercent", MAX_SPEED_PERCENT);
        limits.put("minSpeedCount", MIN_SPEED_COUNT);
        limits.put("maxSpeedCount", MAX_SPEED_COUNT);
        limits.put("minCooldown", MIN_COOLDOWN);
        limits.put("maxCooldown", MAX_COOLDOWN);
        data.put("limits", limits);
        return data;
    }
}
