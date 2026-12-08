package com.infernokun.amaterasu.models.enums;

import com.fasterxml.jackson.annotation.JsonValue;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.ToString;

@Getter
@ToString
@AllArgsConstructor
public enum CTFType {
    TEXT("TEXT"),
    /** Code the player writes, judged by the lab's runner in their copy. */
    CODE("CODE"),
    BIG_TEXT("BIG_TEXT"),
    RADIO("RADIO"),
    CHECKBOX("CHECKBOX"),
    DATE("DATE"),
    TIME("TIME"),
    RANGE("RANGE"),
    /** "Check my work": the lab's runner inspects the player's copy. */
    CHECK("CHECK");

    private final String value;

    /** Answered by the lab's runner, not by flags. */
    public boolean runsInLab() {
        return this == CODE || this == CHECK;
    }

    @JsonValue
    final String value() {
        return this.value;
    }
}