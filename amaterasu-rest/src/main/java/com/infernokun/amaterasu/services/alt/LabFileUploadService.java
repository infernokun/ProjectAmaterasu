package com.infernokun.amaterasu.services.alt;

import com.infernokun.amaterasu.exceptions.FileUploadException;
import com.infernokun.amaterasu.models.entities.lab.Lab;
import com.infernokun.amaterasu.services.BaseService;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.util.Objects;

/** Saves a compose lab's file in the database; LabService.checkCompose then checks it on a host. */
@Service
public class LabFileUploadService extends BaseService {
    private final LabComposeService labComposeService;

    public LabFileUploadService(LabComposeService labComposeService) {
        this.labComposeService = labComposeService;
    }

    public String uploadDockerComposeFile(Lab lab, String content) {
        if (!validateDockerComposeFile(content)) {
            throw new FileUploadException("Provided content is not valid YAML");
        }
        if (!Objects.equals(content, lab.getComposeContent())) {
            // A changed file has to pass its check again
            lab.setReady(false);
        }
        labComposeService.store(lab, content);
        LOGGER.info("Stored the compose file of {} ({} bytes)", lab.getName(), content.length());
        return "Saved";
    }

    public boolean validateDockerComposeFile(String content) {
        try {
            Object parsedYaml = new Yaml().load(content);
            return parsedYaml instanceof java.util.Map<?, ?>;
        } catch (Exception e) {
            return false;
        }
    }
}
