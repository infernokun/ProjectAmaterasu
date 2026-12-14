package com.infernokun.amaterasu.models.helper;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.LabBlueprint;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter
public class LabBlueprintConverter implements AttributeConverter<LabBlueprint, String> {
    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Override
    public String convertToDatabaseColumn(LabBlueprint blueprint) {
        try {
            return blueprint == null ? null : JSON.writeValueAsString(blueprint);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not store the machines", e);
        }
    }

    @Override
    public LabBlueprint convertToEntityAttribute(String json) {
        try {
            return json == null || json.isBlank() ? null : JSON.readValue(json, LabBlueprint.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not read the machines", e);
        }
    }
}
