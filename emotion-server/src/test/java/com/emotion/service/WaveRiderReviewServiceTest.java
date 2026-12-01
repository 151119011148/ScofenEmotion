package com.emotion.service;

import com.emotion.entity.CandidateStock;
import com.emotion.entity.CandidateT1;
import com.emotion.entity.StrategyRun;
import com.emotion.mapper.CandidateStockMapper;
import com.emotion.mapper.CandidateT1Mapper;
import com.emotion.mapper.StrategyRunMapper;
import com.emotion.waverider.WaveRiderConfig;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WaveRiderReviewServiceTest {
    private final LocalDate tradeDate = LocalDate.of(2026, 2, 13);
    private final LocalDate nextTradeDate = LocalDate.of(2026, 2, 24);

    @Test
    void countsOnlyCurrentBatchAndExactVerificationDateUsingPublishedVersion() {
        CandidateStockMapper stocks = mock(CandidateStockMapper.class);
        CandidateT1Mapper t1 = mock(CandidateT1Mapper.class);
        WaveRiderConfigService configs = mock(WaveRiderConfigService.class);
        StrategyRunMapper runs = mock(StrategyRunMapper.class);
        TradingCalendar calendar = mock(TradingCalendar.class);
        when(calendar.next(tradeDate)).thenReturn(nextTradeDate);

        CandidateStock published = new CandidateStock();
        published.setRunId(7L);
        published.setCode("990001");
        when(stocks.publishedBetween(1L, tradeDate, tradeDate)).thenReturn(Collections.singletonList(published));
        when(t1.selectList(any())).thenReturn(Arrays.asList(
                verification(6L, "990001", nextTradeDate),
                verification(7L, "990002", nextTradeDate),
                verification(7L, "990001", nextTradeDate.plusDays(1)),
                verification(7L, "990001", nextTradeDate)));

        StrategyRun run = new StrategyRun();
        run.setId(7L);
        run.setVersionId(2L);
        when(runs.selectBatchIds(any())).thenReturn(Collections.singletonList(run));
        WaveRiderConfig config = new WaveRiderConfig();
        config.setEntryGapMax(0.01);
        when(configs.configOfVersion(2L)).thenReturn(config);

        WaveRiderReviewService service = new WaveRiderReviewService(stocks, t1, configs, runs, calendar);
        Map<String, Object> review = service.review(1L, tradeDate, tradeDate);
        assertEquals(1, review.get("candidateCount"));
        assertEquals(1, review.get("verifiedCount"));
        assertEquals(0, ((Map<?, ?>) review.get("buyable")).get("n"));
        assertEquals(1, ((Map<?, ?>) review.get("tooHighOpen")).get("n"));
    }

    private CandidateT1 verification(long run, String code, LocalDate date) {
        CandidateT1 row = new CandidateT1();
        row.setRunId(run);
        row.setCode(code);
        row.setTradeDate(tradeDate);
        row.setT1Date(date);
        row.setT1ChangePct(new BigDecimal("5"));
        row.setGapPct(new BigDecimal("2"));
        return row;
    }
}
