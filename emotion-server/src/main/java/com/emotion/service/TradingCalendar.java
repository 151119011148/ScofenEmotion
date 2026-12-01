package com.emotion.service;

import com.emotion.mapper.TradingHolidayMapper;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;

@Service
public class TradingCalendar {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final TradingHolidayMapper holidays;

    public TradingCalendar(TradingHolidayMapper holidays) {
        this.holidays = holidays;
    }

    public boolean isTradingDay(LocalDate date) {
        return isTradingDay(holidays, date);
    }

    public static boolean isTradingDay(TradingHolidayMapper mapper, LocalDate date) {
        if (!weekday(date)) return false;
        java.util.List<LocalDate> closed = mapper.listBetween(date, date);
        return closed == null || closed.isEmpty();
    }

    public LocalDate next(LocalDate date) {
        return adjacent(date, 1);
    }

    public LocalDate previous(LocalDate date) {
        return adjacent(date, -1);
    }

    private LocalDate adjacent(LocalDate date, int direction) {
        LocalDate end = date.plusDays(direction * 45L);
        Set<LocalDate> closed = new HashSet<>(holidays.listBetween(
                direction > 0 ? date : end, direction > 0 ? end : date));
        for (LocalDate day = date.plusDays(direction); !day.equals(end); day = day.plusDays(direction)) {
            if (weekday(day) && !closed.contains(day)) return day;
        }
        throw new IllegalStateException("交易日历无法解析 " + date + " 的相邻交易日");
    }

    private static boolean weekday(LocalDate date) {
        return date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY;
    }
}
