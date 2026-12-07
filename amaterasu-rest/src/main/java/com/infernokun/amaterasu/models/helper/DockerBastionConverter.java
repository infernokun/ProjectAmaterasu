package com.infernokun.amaterasu.models.helper;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.DockerBastion;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter
public class DockerBastionConverter implements AttributeConverter<DockerBastion, String> {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String convertToDatabaseColumn(DockerBastion bastion) {
        try {
            return bastion == null ? null : JSON.writeValueAsString(bastion);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not store the bastion", e);
        }
    }

    @Override
    public DockerBastion convertToEntityAttribute(String json) {
        try {
            return json == null || json.isBlank() ? null : JSON.readValue(json, DockerBastion.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not read the bastion", e);
        }
    }
}
