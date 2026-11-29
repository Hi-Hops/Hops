package com.hihops.hops.agent.internal;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.hihops.hops.agent.dto.AiRunRequest;
import com.hihops.hops.agent.dto.AiRunRequest.*;
import com.hihops.hops.agent.service.ImageEvidenceValidator;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.inquiry.domain.RequestIntent;
import com.hihops.hops.inquiry.domain.SenderType;
import com.hihops.hops.inquiry.domain.WorkType;
import com.hihops.hops.ticket.dto.StandardRequestResponse.*;

import tools.jackson.databind.json.JsonMapper;

class ImagePublicationBoundaryTest {
    final UUID problem = UUID.randomUUID(), message = UUID.randomUUID(), image = UUID.randomUUID(), observation = UUID.randomUUID();
    final ImageEvidenceValidator observations = mock(ImageEvidenceValidator.class);
    final ImagePublicationBoundary boundary = new ImagePublicationBoundary(observations, JsonMapper.builder().build());
    final RequestDetailsResponse empty = new RequestDetailsResponse(null, null, null, null, null, null, null, null, List.of());

    AiRunRequest input() {
        return new AiRunRequest("hops-system-1", UUID.randomUUID(), "INQUIRY_ANALYSIS", UUID.randomUUID(), 1,
                UUID.randomUUID(), List.of(problem), List.of(new InputMessage(message, 1, 1, SenderType.USER,
                    "사용자가 입력한 증상", List.of(problem), "2026-11-18T00:00:00Z", List.of(new ImageRef(image, "a".repeat(64))),
                    List.of(new ProblemSpans(problem, List.of(new SourceSpan(0, "사용자가 입력한 증상".length())))))),
                List.of(), List.of(), null, List.of(), null, null, null);
    }
    TicketCreationCommand command(String summary, String title, List<EvidenceStatementResponse> facts) {
        var p = new TicketCreationCommand.Problem(problem.toString(), summary, RequestIntent.OBSERVED_SYMPTOM,
                WorkType.INVESTIGATION, UUID.randomUUID(), facts, List.of(), List.of(ImagePublicationBoundary.UNKNOWN), empty);
        return new TicketCreationCommand(1, p, new TicketCreationCommand.Proposal(problem.toString(), title,
                WorkType.INVESTIGATION, p.reportedSystemCandidateId(), List.of(), new StandardRequestBody(summary,
                    facts, List.of(), p.unknowns(), p.reportedSystemCandidateId(), List.of(), empty, List.of())), List.of(), null);
    }
    @Test
    void 비공개_요약과_제목을_그대로_저장할_수_없다() {
        when(observations.published(any(), any())).thenReturn(Map.of());
        for (var cmd : List.of(command("비공개 화면 제목", "비공개 화면 제목", List.of()),
                command(ImagePublicationBoundary.EMPTY_SUMMARY, "비공개 화면 제목", List.of()))) {
            assertThatThrownBy(() -> boundary.validate(cmd, input(), Set.of(message))).isInstanceOf(BusinessException.class);
        }
        boundary.validate(command(ImagePublicationBoundary.EMPTY_SUMMARY, ImagePublicationBoundary.EMPTY_SUMMARY, List.of()),
                input(), Set.of(message));
    }
    @Test
    void 사실의_사용자_원문도_실제_구절이_일치해야_한다() {
        when(observations.published(any(), any())).thenReturn(Map.of());
        for (String label : List.of("하려던 업무·화면", "현재 진행 방식", "기대한 동작", "실제 동작", "필요한 기능·권한")) {
            String text = label + ": 사용자가 입력한 증상";
            var fact = new EvidenceStatementResponse(text, List.of(message), List.of());
            boundary.validate(command(text, text, List.of(fact)), input(), Set.of(message));
            assertThatThrownBy(() -> boundary.validate(command(text, text, List.of(fact)), input(), Set.of()))
                    .isInstanceOf(BusinessException.class);
        }
        var forged = new EvidenceStatementResponse("다른 문제 화면 문구", List.of(message), List.of());
        assertThatThrownBy(() -> boundary.validate(command(forged.text(), forged.text(), List.of(forged)), input(), Set.of(message)))
                .isInstanceOf(BusinessException.class);
    }
    @ParameterizedTest
    @ValueSource(strings = {"UNCONFIRMED", "INCORRECT", "UNKNOWN", "CONFIRMED"})
    void 이미지_사실은_현재_확인_상태와_동일_문제_문구를_확인한다(String state) {
        var stored = new InputImageObservation(observation, 2, image, message, 1, problem, "화면 403 표시", state);
        when(observations.published(any(), any())).thenReturn(Map.of(observation, stored));
        when(observations.current(any(), any())).thenReturn(Map.of(observation, stored));
        var fact = new EvidenceStatementResponse(stored.text(), List.of(), List.of(), List.of(observation));
        var cmd = command(fact.text(), fact.text(), List.of(fact));
        if (state.equals("CONFIRMED")) boundary.validate(cmd, input(), Set.of(message));
        else assertThatThrownBy(() -> boundary.validate(cmd, input(), Set.of(message))).isInstanceOf(BusinessException.class);
        var changed = new EvidenceStatementResponse("403으로 장애 확정", List.of(), List.of(), List.of(observation));
        assertThatThrownBy(() -> boundary.validate(command(changed.text(), changed.text(), List.of(changed)), input(), Set.of(message)))
                .isInstanceOf(BusinessException.class);
    }
    @Test
    void 제목과_요약의_길이는_유니코드_코드포인트로_자른다() {
        assertThat(ImagePublicationBoundary.prefix("😀".repeat(210), 200)).isEqualTo("😀".repeat(200));
    }

    @Test
    void 같은_원문의_다른_문제_구간과_전체_공개_링크_확대를_거부한다() {
        String quote = "동일 문구", text = "🔒 다른 문제 동일 문구 / 현재 문제 동일 문구";
        int offset = text.codePointCount(0, text.lastIndexOf(quote)), length = text.codePointCount(0, text.length());
        var scoped = new InputMessage(message, 1, 1, SenderType.USER, text, List.of(problem), "2026-11-18T00:00:00Z",
                List.of(new ImageRef(image, "a".repeat(64))), List.of(new ProblemSpans(problem, List.of(new SourceSpan(offset, offset + quote.length())))));
        var input = new AiRunRequest("hops-system-1", UUID.randomUUID(), "INQUIRY_ANALYSIS", UUID.randomUUID(), 1,
                UUID.randomUUID(), List.of(problem), List.of(scoped), List.of(), List.of(), null, List.of(), null, null, null);
        when(observations.published(any(), any())).thenReturn(Map.of());
        var base = command(quote, quote, List.of(new EvidenceStatementResponse(quote, List.of(message), List.of())));
        var valid = new TicketCreationCommand(1, base.problem(), base.proposal(), List.of(new TicketCreationCommand.MessageLink(message, 1,
                List.of(new TicketCreationCommand.Span(offset, offset + quote.length())))), null);
        boundary.validate(valid, input, Set.of(message));
        var expanded = new TicketCreationCommand(1, base.problem(), base.proposal(), List.of(new TicketCreationCommand.MessageLink(message, 1,
                List.of(new TicketCreationCommand.Span(0, length)))), null);
        assertThatThrownBy(() -> boundary.validate(expanded, input, Set.of(message))).isInstanceOf(BusinessException.class);
        assertThat(ImagePublicationBoundary.sourceRanges(scoped, "new:renamed")).isEmpty();
        var other = new EvidenceStatementResponse("다른 문제", List.of(message), List.of());
        assertThatThrownBy(() -> boundary.validate(command(other.text(), other.text(), List.of(other)), input, Set.of(message)))
                .isInstanceOf(BusinessException.class);
    }
}
