package com.emotion.vo;

import com.emotion.entity.Position;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.List;

@Getter
@AllArgsConstructor
public class PositionEditorVO {
    private final List<Position> rows;
    private final String revision;
}
