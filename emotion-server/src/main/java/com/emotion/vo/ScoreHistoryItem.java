package com.emotion.vo;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
public class ScoreHistoryItem {
    private Long id;
    private LocalDate tradeDate;
    private String modelVersion;
    private LocalDateTime scoredAt;
    private BigDecimal temperature;
}
