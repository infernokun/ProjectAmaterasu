package com.infernokun.amaterasu.models.entities.ctf.dto;

import com.infernokun.amaterasu.models.enums.FlagType;
import lombok.Data;

@Data
public class FlagRequest {
    private String flag;
    private Boolean surroundWithTag;
    private Boolean caseSensitive;
    private Double weight;
    private FlagType type;
}