package com.emotion.service;

import com.emotion.mapper.TradingHolidayMapper;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TradingCalendarTest {
    @Test
    void nextTradingDaySkipsWeekendAndClosedWeekdays() {
        TradingHolidayMapper mapper = mock(TradingHolidayMapper.class);
        LocalDate friday = LocalDate.of(2026, 2, 13);
        when(mapper.listBetween(any(), any())).thenReturn(Arrays.asList(
                friday.plusDays(3), friday.plusDays(4), friday.plusDays(5),
                friday.plusDays(6), friday.plusDays(7), friday.plusDays(10)));
        TradingCalendar calendar = new TradingCalendar(mapper);
        assertEquals(LocalDate.of(2026, 2, 24), calendar.next(friday));
        assertEquals(friday, calendar.previous(LocalDate.of(2026, 2, 24)));
        assertFalse(calendar.isTradingDay(friday.plusDays(1)));
    }
}
