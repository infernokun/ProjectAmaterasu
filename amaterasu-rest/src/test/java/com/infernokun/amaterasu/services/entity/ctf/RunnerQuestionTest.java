package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.enums.CTFType;
import com.infernokun.amaterasu.services.alt.AgentDockerClient.AgentException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a CODE or CHECK question needs, and what players are told when the checker cannot judge. */
class RunnerQuestionTest {
    private static CTFEntity question(CTFType type, String checkId, String language, String starter) {
        CTFEntity question = new CTFEntity();
        question.setQuestion("Q");
        question.setCtfType(type);
        question.setCheckId(checkId);
        question.setLanguage(language);
        question.setStarterCode(starter);
        return question;
    }

    @Test
    void codeQuestionsDefaultToPythonAndKeepTheirStarter() {
        CTFEntity code = question(CTFType.CODE, " get-hero ", null, "import requests\n");
        CTFEntityService.normalizeRunner(code);
        assertThat(code.getCheckId()).isEqualTo("get-hero");
        assertThat(code.getLanguage()).isEqualTo("python");
        assertThat(code.getStarterCode()).isEqualTo("import requests\n");
        assertThat(code.runsInLab()).isTrue();
    }

    @Test
    void checksAndFlagQuestionsDropWhatTheyDoNotUse() {
        CTFEntity check = question(CTFType.CHECK, "fixed", "python", "x");
        CTFEntityService.normalizeRunner(check);
        assertThat(check.getLanguage()).isNull();
        assertThat(check.getStarterCode()).isNull();
        CTFEntity flag = question(null, "fixed", "python", "x");
        CTFEntityService.normalizeRunner(flag);
        assertThat(flag.getCheckId()).isNull();
        assertThat(flag.runsInLab()).isFalse();
    }

    @Test
    void refusesBadCheckIdsLanguagesAndHugeStarters() {
        for (String id : new String[]{null, "", "Bad", "-x", "a".repeat(65), "a b"}) {
            assertThatThrownBy(() -> CTFEntityService.normalizeRunner(question(CTFType.CHECK, id, null, null)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> CTFEntityService.normalizeRunner(question(CTFType.CODE, "a", "ruby", null)))
                .hasMessageContaining("python");
        assertThatThrownBy(() -> CTFEntityService.normalizeRunner(question(CTFType.CODE, "a", null, "x".repeat(64 * 1024 + 1))))
                .hasMessageContaining("64 KiB");
    }

    @Test
    void checkerFailuresReadAsNotCounted() {
        assertThat(RunnerAnswerService.why(new AgentException("not_found", "No lab copy t1 on this host", List.of())))
                .isEqualTo(RunnerAnswerService.START_FIRST);
        assertThat(RunnerAnswerService.why(new AgentException("checker_error", "x", List.of())))
                .isEqualTo(RunnerAnswerService.COULD_NOT_RUN);
        assertThat(RunnerAnswerService.why(new AgentException("unreachable", "x", List.of())))
                .isEqualTo(RunnerAnswerService.COULD_NOT_RUN);
        assertThat(RunnerAnswerService.why(new AgentException("busy", "x", List.of()))).contains("busy");
    }
}
