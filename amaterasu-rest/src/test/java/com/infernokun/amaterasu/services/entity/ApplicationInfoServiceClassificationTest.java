package com.infernokun.amaterasu.services.entity;

import com.infernokun.amaterasu.models.entities.ApplicationInfo;
import com.infernokun.amaterasu.repositories.ApplicationInfoRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The banner marking is AMATERASU_CLASSIFICATION, read once; the app only reports it. */
class ApplicationInfoServiceClassificationTest {
    @Test
    void readsTheMarkingLeniently() {
        assertThat(ApplicationInfoService.classificationOf("secret")).isEqualTo("SECRET");
        assertThat(ApplicationInfoService.classificationOf(" Top Secret ")).isEqualTo("TOP_SECRET");
        assertThat(ApplicationInfoService.classificationOf("top-secret-sci")).isEqualTo("TOP_SECRET_SCI");
        assertThat(ApplicationInfoService.classificationOf("none")).isEqualTo("NONE");
    }

    @Test
    void anUnknownOrBlankMarkingShowsUnclassified() {
        assertThat(ApplicationInfoService.classificationOf("EYES ONLY")).isEqualTo("UNCLASSIFIED");
        assertThat(ApplicationInfoService.classificationOf("")).isEqualTo("UNCLASSIFIED");
        assertThat(ApplicationInfoService.classificationOf(null)).isEqualTo("UNCLASSIFIED");
    }

    @Test
    void theApplicationInfoCarriesIt() {
        ApplicationInfoRepository repository = mock(ApplicationInfoRepository.class);
        when(repository.findAll()).thenReturn(List.of(new ApplicationInfo()));
        assertThat(new ApplicationInfoService(repository, "cui").getApplicationInfo().getClassification()).isEqualTo("CUI");
    }
}
