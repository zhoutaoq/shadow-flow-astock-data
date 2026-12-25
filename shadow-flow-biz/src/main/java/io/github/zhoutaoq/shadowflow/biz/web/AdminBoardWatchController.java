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
 * 板块监控配置的读写接口：页面人人可看，保存仅 VIP 与超管。
 *
 * <p>板块监控归在「创新功能」组：所有登录用户都能打开页面看配置，
 * 写操作（保存）按创新功能的统一门槛卡 VIP；读接口不再单独卡超管，
 * 写接口上的校验就是防「路径从拦截器里摘掉后裸奔」的那道。
 *
 * <p>板块监控是系统级单份配置（见 {@link BoardWatchStore}），没有用户维度；
 * 保存动作由 store 完成：先改内存（立刻生效）再落盘，
 * 与盯盘共用同一调度节拍。
 */
@RestController
@RequestMapping("/api/admin/board-watch")
public class AdminBoardWatchController {

    /** 页面要展示的输入范围，与 BoardWatchStore 里的校验保持一致 */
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
        return ApiResponse.ok(buildData(store.snapshot()));
    }

    @PutMapping("/config")
    public ApiResponse<Map<String, Object>> save(@RequestBody(required = false) BoardWatchSettings body) {
        requireVipOrAdmin();
        if (body == null) {
            return ApiResponse.fail("配置内容为空");
        }
        return ApiResponse.ok(buildData(store.update(body)), "已保存并生效");
    }

    /** 创新功能的写操作门槛：页面人人可看，保存仅 VIP 与超管 */
    private void requireVipOrAdmin() {
        if (!AuthContext.isVipOrAdmin()) {
            throw new IllegalArgumentException("创新功能仅对 VIP 开放，如需使用请联系超管开通");
        }
    }

    private Map<String, Object> buildData(BoardWatchSettings s) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", s.isEnabled());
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
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("minBoardStocks", BoardWatchStore.MIN_BOARD_STOCKS);
        limits.put("maxBoardStocks", BoardWatchStore.MAX_BOARD_STOCKS);
        limits.put("maxBoards", MAX_BOARDS);
        limits.put("maxStocksPerBoard", MAX_STOCKS_PER_BOARD);
        limits.put("maxNameLen", MAX_NAME_LEN);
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
