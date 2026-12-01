package com.emotion.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

@Data
public class PositionMoveRequest {
    private LocalDate sourceDate;
    private LocalDate sellDate;
    private String sourceRevision;
    private List<PositionRequest> sourceRows;
    private List<PositionRequest> exits;
}
