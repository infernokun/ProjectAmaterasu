package com.infernokun.amaterasu.models.helper;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.LabSegment;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import java.util.ArrayList;
import java.util.List;

@Converter
public class LabSegmentListConverter implements AttributeConverter<List<LabSegment>, String> {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String convertToDatabaseColumn(List<LabSegment> segments) {
        try {
            return segments == null || segments.isEmpty() ? null : JSON.writeValueAsString(segments);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not store the segments", e);
        }
    }

    @Override
    public List<LabSegment> convertToEntityAttribute(String json) {
        try {
            return json == null || json.isBlank() ? new ArrayList<>() : JSON.readValue(json, new TypeReference<>() { });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not read the segments", e);
        }
    }
}
