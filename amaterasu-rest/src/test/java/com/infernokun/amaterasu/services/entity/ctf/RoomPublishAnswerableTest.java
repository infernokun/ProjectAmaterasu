package com.infernokun.amaterasu.services.entity.ctf;

import com.infernokun.amaterasu.models.entities.ctf.CTFEntity;
import com.infernokun.amaterasu.models.entities.ctf.Flag;
import com.infernokun.amaterasu.models.enums.CTFType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A lab publishes once every question can be answered: a flag, or a check for code and check questions. */
class RoomPublishAnswerableTest {
    private static CTFEntity question(CTFType type, String checkId, String... flags) {
        CTFEntity question = new CTFEntity();
        question.setCtfType(type);
        question.setCheckId(checkId);
        List<Flag> list = new ArrayList<>();
        for (String value : flags) {
            Flag flag = new Flag();
            flag.setFlag(value);
            list.add(flag);
        }
        question.setFlags(list);
        return question;
    }

    @Test
    void flagQuestionsNeedAFlag() {
        assertThat(RoomService.answerable(question(CTFType.TEXT, null, "AMATERASU{x}"))).isTrue();
        assertThat(RoomService.answerable(question(CTFType.TEXT, null, " "))).isFalse();
        assertThat(RoomService.answerable(question(CTFType.TEXT, null))).isFalse();
    }

    @Test
    void codeAndCheckQuestionsNeedACheckInstead() {
        assertThat(RoomService.answerable(question(CTFType.CODE, "get-hero"))).isTrue();
        assertThat(RoomService.answerable(question(CTFType.CHECK, "ssh-hardened"))).isTrue();
        assertThat(RoomService.answerable(question(CTFType.CODE, " "))).isFalse();
        assertThat(RoomService.answerable(question(CTFType.CHECK, null))).isFalse();
    }
}
