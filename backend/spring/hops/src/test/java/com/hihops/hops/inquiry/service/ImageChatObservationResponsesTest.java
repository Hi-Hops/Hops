package com.hihops.hops.inquiry.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.hihops.hops.inquiry.dto.ImageObservationResponseCommand.Decision;

class ImageChatObservationResponsesTest {
    @ParameterizedTest
    @ValueSource(strings = {"네", "네 맞아요", "네맞아요", "네, 맞아요!", "  맞습니다.  ", "예", "넵", "그렇습니다"})
    void 명확한_짧은_긍정을_인정한다(String text) {
        assertThat(ImageChatObservationResponses.decisionOf(text)).contains(Decision.CONFIRMED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"아니요", "아니에요", "아닙니다"})
    void 명시적_부정은_별도_상태로_구분한다(String text) {
        assertThat(ImageChatObservationResponses.decisionOf(text)).contains(Decision.INCORRECT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"잘 모르겠어요", "모르겠습니다", "확실하지 않아요"})
    void 불확실한_응답은_확인으로_승격하지_않는다(String text) {
        assertThat(ImageChatObservationResponses.decisionOf(text)).contains(Decision.UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "네?", "맞아요？", "네, 아니요", "네 그런데 다른 화면이에요", "아니요 저장할 때예요", "네이버", "네\n다른 문의가 있어요"})
    void 질문과_추가_문맥이_섞인_문장을_짧은_확인으로_추측하지_않는다(String text) {
        assertThat(ImageChatObservationResponses.decisionOf(text)).isEmpty();
    }

    @Test
    void 서버가_저장한_단일_확인_질문과_전체_답변을_대조한다() {
        String observation = "문서 열기에서 403 오류가 발생함";
        String prompt = "화면에 ‘" + observation + "’가 보이나요?";
        assertThat(ImageChatObservationResponses.singleQuestion(prompt, prompt, observation)).isTrue();
        String question = "화면에서 파악한 내용이 맞는지 아래 이미지 관찰을 확인해 주세요.\n\n" + prompt;
        assertThat(ImageChatObservationResponses.singleQuestion("확인이 필요합니다.\n" + question, question, observation)).isTrue();
        assertThat(ImageChatObservationResponses.singleQuestion("언제부터인가요?\n" + question, question, observation)).isFalse();
        assertThat(ImageChatObservationResponses.singleQuestion(question + "\n" + prompt, question, observation)).isFalse();
        assertThat(ImageChatObservationResponses.singleQuestion(question, "", observation)).isFalse();
        assertThat(ImageChatObservationResponses.singleQuestion(question, question, "다른 오류 화면")).isFalse();
    }
}
