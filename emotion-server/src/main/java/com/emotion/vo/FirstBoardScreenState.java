package com.emotion.vo;

import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
public class FirstBoardScreenState {
    private LocalDate tradeDate;
    private String status;
    private int missingCount;
    private int mismatchCount;
    private LocalDateTime updatedAt;
    private LocalDateTime publishedAt;
}
