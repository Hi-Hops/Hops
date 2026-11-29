package com.hihops.hops.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.hihops.hops.agent.domain.AgentRun;
import com.hihops.hops.agent.dto.AiRunRequest.ExecutionLimits;
import com.hihops.hops.agent.dto.AiRunRequest.ImageRef;
import com.hihops.hops.agent.service.AnalysisRunProperties.InternalJudgement;
import com.hihops.hops.inquiry.domain.Inquiry;
import com.hihops.hops.inquiry.domain.InquiryProblem;
import com.hihops.hops.inquiry.domain.Message;
import com.hihops.hops.inquiry.domain.ProblemStatus;
import com.hihops.hops.inquiry.domain.SenderType;
import com.hihops.hops.inquiry.repository.InquiryProblemRepository;
import com.hihops.hops.itsystem.dto.SupportedSystemResponse;
import com.hihops.hops.itsystem.dto.SystemCode;
import com.hihops.hops.user.domain.Member;

import tools.jackson.databind.json.JsonMapper;

/** 최신 대화 투영과 이미지 입력을 함께 적용해도 첨부를 누락·중복하지 않는다. */
class AnalysisInputFactoryImageTest {
    @ParameterizedTest
    @ValueSource(strings = {"전자결재 오류 화면입니다", ""})
    void 범위_밖_문제가_있어도_현재_메시지의_이미지_참조는_한번만_보존한다(String content) {
        var mapper = JsonMapper.builder().build();
        var problems = mock(InquiryProblemRepository.class);
        var images = mock(ImageRunReferences.class);
        var provenance = mock(ImageInputProvenanceGuard.class);
        when(provenance.safeHistory(any())).thenAnswer(call -> call.getArgument(0));
        var properties = new AnalysisRunProperties(Duration.ofSeconds(60),
                new ExecutionLimits(8, 60000, 12000, 10, 2), "pending", "pending", "hops-system-1",
                new InternalJudgement(false, ""));
        var factory = new AnalysisInputFactory(properties, mapper, problems, images, provenance, mock(ImageObservationInputs.class));
        var inquiry = mock(Inquiry.class);
        var member = mock(Member.class);
        when(inquiry.getId()).thenReturn(UUID.randomUUID());
        when(inquiry.getRequester()).thenReturn(member);
        when(member.getId()).thenReturn(UUID.randomUUID());
        var message = mock(Message.class);
        when(message.getId()).thenReturn(UUID.randomUUID());
        when(message.getRevision()).thenReturn(1);
        when(message.getSequenceNo()).thenReturn(1);
        when(message.getSenderType()).thenReturn(SenderType.USER);
        when(message.getContent()).thenReturn(content);
        when(message.getPayload()).thenReturn("{}");
        when(message.getCreatedAt()).thenReturn(Instant.parse("2026-11-15T00:00:00Z"));
        var run = mock(AgentRun.class);
        when(run.getId()).thenReturn(UUID.randomUUID());
        when(run.getInputVersion()).thenReturn(1);
        when(run.getTriggerMessage()).thenReturn(message);
        var excluded = mock(InquiryProblem.class);
        when(excluded.getId()).thenReturn(UUID.randomUUID());
        when(excluded.getAgentRun()).thenReturn(run);
        when(problems.findByInquiry_IdAndProblemStatusAndDeletedAtIsNull(inquiry.getId(), ProblemStatus.OUT_OF_SCOPE))
                .thenReturn(List.of(excluded));
        var attachmentId = UUID.randomUUID();
        var selected = UUID.randomUUID();
        when(message.getPayload()).thenReturn("{\"reportedSystemId\":\"" + selected + "\"}");
        var systems = List.of(new SupportedSystemResponse(selected,
                SystemCode.ELECTRONIC_APPROVAL, "전자결재", List.of()));
        var references = Map.of(message.getId(), List.of(new ImageRef(attachmentId, "a".repeat(64))));
        when(images.forMessages(any(), any(), any(), any(), any())).thenReturn(references);

        var input = mapper.readTree(factory.snapshotForImage(run, inquiry, List.of(message),
                InputProblemReader.ProblemInputs.NONE, List.of(), systems, Instant.now(), attachmentId));

        assertThat(input.path("messages").size()).isEqualTo(1);
        assertThat(input.path("messages").get(0).path("reportedSystemId").asString()).isEqualTo(selected.toString());
        assertThat(input.path("messages").get(0).path("content").asString()).isEqualTo(content);
        var refs = input.path("messages").get(0).path("imageAttachments");
        assertThat(refs.size()).isEqualTo(1);
        assertThat(refs.get(0).path("attachmentId").asString()).isEqualTo(attachmentId.toString());
        verify(provenance).safeHistory(List.of(message));
        verify(provenance, never()).requireTextSafe(any());
    }
}
