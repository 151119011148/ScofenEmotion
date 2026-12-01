package com.emotion.controller;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.emotion.dto.MainlinePromoteRequest;
import com.emotion.market.MarketDataException;
import com.emotion.service.BreakDetailService;
import com.emotion.service.FirstBoardScreenService;
import com.emotion.service.MainlineService;
import com.emotion.service.PrdMetricsService;
import com.emotion.service.ShoubanService;
import com.emotion.service.TiantiService;
import com.emotion.util.RuleMask;
import com.emotion.vo.ApiResponse;
import com.emotion.vo.BreakDetailVO;
import com.emotion.vo.MainlineVO;
import com.emotion.vo.ShoubanVO;
import com.emotion.vo.TiantiVO;

/**
 * PRD 2.0 三条页面接口：连板天梯 / 首板池 / 主线详情。
 *
 * <p>除 {@code POST /shouban/screen}（首板筛选回补，只写 {@code t_first_board_screen} 这一张留档表）
 * 以外全是只读。
 *
 * <p>主线判定与龙头标签读全平台共享的题材登记（催化剂硬度取自 t_theme），主线详情还读当日人工列。
 * 服务间共用 {@link PrdMetricsService} 快照——三个页面看到的
 * 主线与打分引擎进分的是同一份，不存在页面一套、算分一套。
 */
@RestController
@RequestMapping("/api")
public class PrdController {

    private final TiantiService tiantiService;
    private final ShoubanService shoubanService;
    private final MainlineService mainlineService;
    private final BreakDetailService breakDetailService;
    private final FirstBoardScreenService firstBoardScreenService;

    public PrdController(TiantiService tiantiService,
                         ShoubanService shoubanService,
                         MainlineService mainlineService,
                         BreakDetailService breakDetailService,
                         FirstBoardScreenService firstBoardScreenService) {
        this.tiantiService = tiantiService;
        this.shoubanService = shoubanService;
        this.mainlineService = mainlineService;
        this.breakDetailService = breakDetailService;
        this.firstBoardScreenService = firstBoardScreenService;
    }

    /** 连板天梯：四层分组 + 龙头分工标签（PRD P2）。 */
    @GetMapping("/tianti")
    public ApiResponse<TiantiVO> tianti(@RequestParam(required = false) String date) {
        return ApiResponse.ok(tiantiService.vo(parse(date)));
    }

    /**
     * 连板高度曲线：日期区间内每天一个点，y=当日最高板，附并列最高板个股。
     * 前端画"连板高度走势"用，一条 SQL 出 N 天数据，hover 看个股、破前高标点。
     *
     * <p>{@code ladder=true} 才把当天 2 板以上的完整名单带回来：节点页靠它在前端算龙头票／节点票
     * 的逐日轨迹。默认不带——天梯页一次拉 500 天，用不上还得多传几千个对象。
     */
    @GetMapping("/tianti/height-range")
    public ApiResponse<List<TiantiVO.HeightPoint>> heightRange(@RequestParam String start,
                                                              @RequestParam String end,
                                                              @RequestParam(name = "ladder", defaultValue = "false")
                                                              boolean ladder) {
        return ApiResponse.ok(tiantiService.heightRange(parse(start), parse(end), ladder));
    }

    /**
     * 破壁详情：曲线上 ☆（试探）/★（破壁成功）那天的助攻、盘口、情绪闸门与次日结算。
     *
     * <p>抹不闸：读数、线的来路、助攻家数与「续板成功/未续板」这个结论都是结果，谁都能看；
     * 收进超管的是三处判据原文——{@code gateWarnings}（形如 {@code 炸板率 62% > 50%}）、
     * {@code scoreImpact}（立成节点会改写多少分）、{@code outcome.reason}（为什么算成功）。
     */
    @GetMapping("/tianti/break-detail")
    public ApiResponse<BreakDetailVO> breakDetail(@RequestParam(required = false) String date) {
        BreakDetailVO vo = breakDetailService.vo(parse(date));
        RuleMask.unlessSuperAdmin(vo, v -> {
            v.setGateWarnings(new ArrayList<>());
            v.setScoreImpact(null);
            BreakDetailVO.Outcome o = v.getOutcome();
            if (o != null) {
                o.setReason(null);
            }
        });
        return ApiResponse.ok(vo);
    }

    /** 首板池：封住/炸板两表 + 1 进 2 晋级统计（PRD P3）。 */
    @GetMapping("/shouban")
    public ApiResponse<ShoubanVO> shouban(@RequestParam(required = false) String date) {
        return ApiResponse.ok(shoubanService.vo(parse(date)));
    }

    /**
     * 首板「高低切年线种子」筛选回补：把 {@code [from,to]} 里<b>有涨停明细</b>的日子逐日判一遍，
     * 整日替换写进 {@code t_first_board_screen}（D6 那张卡片的留档）。
     *
     * <p><strong>只写这一张表。</strong>不动候选池、不动行情：历史日要折进 D9 选股名单，
     * 得另外再跑那天的选股，这里不替它决定。
     *
     * <p>没有明细的日子不出现在返回的名单里，也不会被写入——判不出来的日子留空，
     * 比留一页「全部未通过」诚实。逐日判定在异步线程跑（见
     * {@link FirstBoardScreenService#startBackfill}），这个口只报接管了哪几天；
     * 进度在后端日志，结果在 D6 换日期读。
     */
    @PostMapping("/shouban/screen")
    public ApiResponse<Map<String, Object>> screenBackfill(@RequestParam String from,
                                                           @RequestParam String to) {
        LocalDate start = requireDate(from), end = requireDate(to);
        if (start.isAfter(end)) {
            throw new MarketDataException("回补区间反了：" + from + " 晚于 " + to);
        }
        if (start.plusYears(3).isBefore(end)) throw new MarketDataException("一次回补最多三年");
        List<LocalDate> dates = firstBoardScreenService.startBackfill(start, end);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", start);
        out.put("to", end);
        out.put("dateCount", dates.size());
        out.put("firstDate", dates.isEmpty() ? null : dates.get(0));
        out.put("lastDate", dates.isEmpty() ? null : dates.get(dates.size() - 1));
        out.put("message", dates.isEmpty()
                ? "区间内没有可判的交易日：这些天涨停池没有当日行情明细，判不出也不写"
                : "已提交，可查询逐日筛选状态");
        return ApiResponse.ok(out);
    }

    @GetMapping("/shouban/screen/status")
    public ApiResponse<List<com.emotion.vo.FirstBoardScreenState>> screenStatus(@RequestParam String from,
                                                                               @RequestParam String to) {
        LocalDate start = requireDate(from), end = requireDate(to);
        if (start.isAfter(end) || start.plusYears(3).isBefore(end)) {
            throw new MarketDataException("回补状态区间须为正向且不超过三年");
        }
        return ApiResponse.ok(firstBoardScreenService.states(start, end));
    }

    private static LocalDate requireDate(String raw) {
        LocalDate d = parse(raw);
        if (d == null) {
            throw new MarketDataException("回补需要 from 与 to 两个日期，格式 yyyy-MM-dd");
        }
        return d;
    }

    /** 主线详情：五要素 + 生命周期 + 龙头分工 + 轮动信号（PRD P6）。 */
    @GetMapping("/mainline")
    public ApiResponse<MainlineVO> mainline(@RequestParam(required = false) String date) {
        return ApiResponse.ok(mainlineService.vo(parse(date)));
    }

    /** 双轨 v0.2：雷达区「升级到主线区」→ 落人工主线标记，返回更新后的双轨数据。 */
    @PostMapping("/mainline/promote")
    public ApiResponse<MainlineVO> promote(@RequestBody MainlinePromoteRequest req) {
        return ApiResponse.ok(mainlineService.promote(req.getTradeDate(), req.getIndustry()));
    }

    /** 双轨 v0.2：取消人工主线标记，返回更新后的双轨数据。 */
    @DeleteMapping("/mainline/promote")
    public ApiResponse<MainlineVO> cancel(@RequestBody MainlinePromoteRequest req) {
        return ApiResponse.ok(mainlineService.cancel(req.getTradeDate(), req.getIndustry()));
    }

    private static LocalDate parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            // 这里必须是中文：GlobalExceptionHandler 会把 message 原样弹到界面上
            throw new MarketDataException("日期格式应为 yyyy-MM-dd，收到：" + raw);
        }
    }
}
