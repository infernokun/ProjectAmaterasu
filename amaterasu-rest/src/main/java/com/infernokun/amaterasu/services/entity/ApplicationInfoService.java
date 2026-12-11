package com.infernokun.amaterasu.services.entity;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.infernokun.amaterasu.models.entities.ApplicationInfo;
import com.infernokun.amaterasu.repositories.ApplicationInfoRepository;
import com.infernokun.amaterasu.services.BaseService;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ApplicationInfoService extends BaseService {
    /** Banner markings AMATERASU_CLASSIFICATION may name; NONE hides the banner. The web app holds their colors. */
    public static final List<String> CLASSIFICATIONS = List.of("NONE", "UNCLASSIFIED", "CUI", "CONFIDENTIAL",
            "SECRET", "TOP_SECRET", "TOP_SECRET_SCI");
    public static final String DEFAULT_CLASSIFICATION = "UNCLASSIFIED";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ApplicationInfoRepository applicationInfoRepository;
    private final String classification;
    @Value("${amaterasu.registration-open:true}")
    private boolean registrationOpen = true;

    public ApplicationInfoService(ApplicationInfoRepository applicationInfoRepository,
                                  @Value("${AMATERASU_CLASSIFICATION:" + DEFAULT_CLASSIFICATION + "}") String classification) {
        this.applicationInfoRepository = applicationInfoRepository;
        this.classification = classificationOf(classification);
    }

    /** "top secret", "Top_Secret" and "TOP-SECRET" all name TOP_SECRET; anything unknown is UNCLASSIFIED. */
    static String classificationOf(String value) {
        String key = value == null ? "" : value.trim().toUpperCase().replaceAll("[\\s-]+", "_");
        if (key.isEmpty()) {
            return DEFAULT_CLASSIFICATION;
        }
        if (!CLASSIFICATIONS.contains(key)) {
            LoggerFactory.getLogger(ApplicationInfoService.class).warn("AMATERASU_CLASSIFICATION={} is not one of {}; showing {}", value, CLASSIFICATIONS, DEFAULT_CLASSIFICATION);
            return DEFAULT_CLASSIFICATION;
        }
        return key;
    }

    public String classification() {
        return classification;
    }

    public ApplicationInfo getApplicationInfo() {
        List<ApplicationInfo> appInfo = applicationInfoRepository.findAll();
        ApplicationInfo info = appInfo.size() == 1 ? appInfo.getFirst() : null;
        if (info != null) {
            info.setClassification(classification);
            info.setRegistrationOpen(registrationOpen);
        }
        return info;
    }

    public ApplicationInfo createApplicationInfo(ApplicationInfo applicationInfo) {
        if (getApplicationInfo() != null) throw new RuntimeException("Application info can only be defined once.");

        return applicationInfoRepository.save(applicationInfo);
    }

    public ApplicationInfo updateApplicationInfo(ApplicationInfo applicationInfo) {
        applicationInfo.setUpdatedAt(LocalDateTime.now());
        return applicationInfoRepository.save(applicationInfo);
    }

    /** The settings JSON as a map; older installs may hold it as a JSON string of JSON. */
    Map<String, Object> settingsOf(ApplicationInfo info) {
        String raw = info.getSettings();
        try {
            Object parsed = raw == null || raw.isBlank() ? null : JSON.readValue(raw, Object.class);
            if (parsed instanceof String nested) {
                parsed = nested.isBlank() ? null : JSON.readValue(nested, Object.class);
            }
            if (parsed instanceof Map<?, ?>) {
                return JSON.convertValue(parsed, new TypeReference<LinkedHashMap<String, Object>>() { });
            }
        } catch (JsonProcessingException | IllegalArgumentException e) {
            LOGGER.warn("Settings were not valid JSON; starting from empty settings");
        }
        return new LinkedHashMap<>();
    }
}
