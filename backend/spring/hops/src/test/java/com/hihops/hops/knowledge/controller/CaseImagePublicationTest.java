package com.hihops.hops.knowledge.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import com.hihops.hops.agent.internal.ImagePublicationBoundary;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.inquiry.support.InquiryImageFixtures;
import com.hihops.hops.knowledge.repository.KnowledgeDocumentVersionRepository;
import com.hihops.hops.knowledge.service.CaseIndexSourceService;

import tools.jackson.databind.node.ObjectNode;

/** 관찰·확인 이력은 합성 fixture다. 실제 사례 승인·조회와 현재 DB 재검증 경로를 실행한다. */
class CaseImagePublicationTest extends CaseDraftFixture {
    @Autowired KnowledgeDocumentVersionRepository versions;
    @Autowired CaseIndexSourceService indexSources;
    final UUID image = UUID.randomUUID(), observation = UUID.randomUUID(), answer = UUID.randomUUID();
    final UUID upload = UUID.randomUUID(), response = UUID.randomUUID();

    @AfterEach
    void 이미지_합성_출처_정리() {
        awaitDeliveries();
        jdbc.update("DELETE FROM image_observation_response WHERE observation_id=?", observation);
        jdbc.update("DELETE FROM image_observation WHERE id=?", observation);
        jdbc.update("DELETE FROM image_asset WHERE id=?", image);
    }

    void addImageSources(UUID caseId) {
        for (UUID operation : List.of(upload, response)) {
            jdbc.update("INSERT INTO idempotency_key(actor_member_id,contract_version,http_method,request_path,idempotency_key,request_hash,"
                    + "operation_id,operation_state,expires_at) VALUES (?,'test','POST','/test',?,?,?,'SUCCEEDED',now()+interval '1 day')",
                    requester, operation.toString(), "a".repeat(64), operation);
        }
        InquiryImageFixtures.bound(jdbc, image, requester, upload, "a".repeat(64), "b".repeat(64), 1, message);
        jdbc.update("UPDATE image_asset SET processing_version='tesseract-local-v1' WHERE id=?", image);
        jdbc.update("INSERT INTO message(id,inquiry_id,sequence_no,sender_type,content,message_status,payload) VALUES (?,?,2,'AI','화면 403 표시','COMPLETED',?::jsonb)",
                answer, inquiry, mapper.writeValueAsString(Map.of("answerRunId", analysis.toString())));
        jdbc.update("INSERT INTO image_observation(id,inquiry_id,run_id,observation_ref,attachment_id,source_message_id,source_revision,problem_id,"
                + "answer_message_id,observation_text,question_bundle_ref,observation_state,observation_revision) VALUES (?,?,?,'obs-image',?,?,1,?,?,'화면 403 표시','bundle-1','CONFIRMED',2)",
                observation, inquiry, analysis, image, message, problem, answer);
        jdbc.update("INSERT INTO image_observation_response(id,observation_id,observation_revision,operation_id,actor_member_id,decision) VALUES (?,?,2,?,?,'CONFIRMED')",
                UUID.randomUUID(), observation, response, requester);
        var metadata = caseId == null ? mapper.createObjectNode() : (ObjectNode) mapper.readTree(jdbc.queryForObject("SELECT confirmed_facts::text FROM resolved_case WHERE id=?", String.class, caseId));
        metadata.set("sourceImageObservationIds", mapper.valueToTree(List.of(observation)));
        metadata.set("imageObservationContext", mapper.valueToTree(List.of(Map.of(
                "observationId", observation, "observationRevision", 2, "attachmentId", image, "messageId", message,
                "messageRevision", 1, "problemId", problem, "text", "화면 403 표시", "state", "CONFIRMED"))));
        if (caseId != null) jdbc.update("UPDATE resolved_case SET confirmed_facts=?::jsonb WHERE id=?", metadata.toString(), caseId);
        var body = mapper.createObjectNode().put("summary", "화면 403 표시").put("responsibleSystemCandidateId", system.toString());
        body.putArray("confirmedFacts").addObject().put("text", "화면 403 표시")
                .set("sourceMessageIds", mapper.createArrayNode());
        var fact = (ObjectNode) body.path("confirmedFacts").get(0);
        fact.putArray("knowledgeEvidenceIds"); fact.set("sourceImageObservationIds", metadata.path("sourceImageObservationIds"));
        body.putArray("assumptions"); body.putArray("unknowns").add(ImagePublicationBoundary.UNKNOWN);
        body.putArray("responsibilityEvidenceIds"); body.putArray("knowledge");
        var details = body.putObject("details");
        for (String field : List.of("taskOrScreen", "requestedAccess", "businessPurpose", "expectedBehavior", "actualBehavior", "occurredAt", "currentWorkflow", "desiredChange")) details.putNull(field);
        details.putArray("acceptanceCriteria");
        jdbc.update("UPDATE standard_request SET publication_snapshot=?::jsonb WHERE id=?", body.toString(), standard);
        var input = mapper.createObjectNode().put("inquiryId", inquiry.toString()).put("publicationPolicy", "CONFIRMED_IMAGE_V1");
        input.putArray("messages"); input.set("imageObservationContext", metadata.path("imageObservationContext"));
        jdbc.update("UPDATE agent_run SET input_snapshot=?::jsonb WHERE id=?", input.toString(), analysis);
    }

    @ParameterizedTest
    @ValueSource(strings = {"observation-state", "message-revision", "response-history", "stored-guard"})
    void 확인된_텍스트_출처가_무효화되면_사례_검토_승인본_검색_색인원본에서_숨긴다(String change) throws Exception {
        UUID caseId = readyDraft();
        addImageSources(caseId);
        assertThat(jdbc.queryForObject("SELECT hops_case_image_sources_current(?)", Boolean.class, caseId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, image)).isZero();
        result(as(staff, get("/api/v2/cases/" + caseId)));
        result(command(staff, "/cases/" + caseId + "/approvals", mapper.createObjectNode()
                .put("requestId", UUID.randomUUID().toString()).put("expectedCaseVersion", 1)));
        awaitDeliveries();
        var storedVersion = versions.findCaseVersion(caseId.toString(), 1).orElseThrow();
        jdbc.update("UPDATE resolved_case SET vector_status='SUCCEEDED',graph_status='SUCCEEDED' WHERE id=?", caseId);
        assertThat(versions.matchesVisibility(storedVersion.getId(), staff, true, false)).isTrue();
        jdbc.update("UPDATE resolved_case SET vector_status='PENDING' WHERE id=?", caseId);
        assertThat(indexSources.find(caseId, 1).caseId()).isEqualTo(caseId.toString());
        switch (change) {
            case "observation-state" -> jdbc.update("UPDATE image_observation SET observation_state='UNKNOWN',observation_revision=3 WHERE id=?", observation);
            case "message-revision" -> jdbc.update("UPDATE message SET revision=2 WHERE id=?", message);
            case "response-history" -> jdbc.update("UPDATE idempotency_key SET operation_state='REJECTED' WHERE operation_id=?", response);
            case "stored-guard" -> jdbc.update("UPDATE image_asset SET processing_version=NULL WHERE id=?", image);
        }
        assertThat(jdbc.queryForObject("SELECT hops_case_image_sources_current(?)", Boolean.class, caseId)).isFalse();
        mvc.perform(as(staff, get("/api/v2/cases/" + caseId))).andExpect(status().isNotFound());
        assertThat(result(as(staff, get("/api/v2/cases"))).path("items")).isEmpty();
        assertThat(versions.matchesVisibility(storedVersion.getId(), staff, false, false)).isFalse();
        assertThatThrownBy(() -> indexSources.find(caseId, 1)).isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resolved_case WHERE id=? AND case_status='APPROVED'", Integer.class, caseId)).isEqualTo(1);
        var visibleTicket = result(as(staff, get("/api/v2/tickets/" + ticket)));
        assertThat(visibleTicket.path("title").asString()).isEqualTo(ImagePublicationBoundary.EMPTY_SUMMARY);
        assertThat(visibleTicket.path("standardRequest").path("confirmedFacts")).isEmpty();
        assertThat(result(as(staff, get("/api/v2/tickets"))).path("items")).hasSize(1);
    }

    @Test
    void 동일_관찰_재확인과_철회가_기존_티켓_처리기록과_사례입력_저장을_막지_않는다() throws Exception {
        addImageSources(null);
        assertThat(detail().path("title").asString()).isEqualTo("화면 403 표시");
        UUID reconfirm = UUID.randomUUID();
        jdbc.update("INSERT INTO idempotency_key(actor_member_id,contract_version,http_method,request_path,idempotency_key,request_hash,operation_id,operation_state,expires_at) "
                + "VALUES (?,'test','POST','/test',?,?,?,'SUCCEEDED',now()+interval '1 day')", requester, reconfirm.toString(), "a".repeat(64), reconfirm);
        jdbc.update("UPDATE image_observation SET observation_revision=3 WHERE id=?", observation);
        jdbc.update("INSERT INTO image_observation_response(id,observation_id,observation_revision,operation_id,actor_member_id,decision) VALUES (?,?,3,?,?,'CONFIRMED')",
                UUID.randomUUID(), observation, reconfirm, requester);
        assertThat(detail().path("title").asString()).isEqualTo("화면 403 표시");
        jdbc.update("UPDATE image_observation SET observation_state='UNKNOWN',observation_revision=4 WHERE id=?", observation);
        assertThat(detail().path("title").asString()).isEqualTo(ImagePublicationBoundary.EMPTY_SUMMARY);
        when(client.snapshot(any())).thenAnswer(call -> reusableSnapshot(call.getArgument(0, String.class)));
        result(command(staff, "/tickets/" + ticket + "/work-records", work("VERIFIED_RESOLUTION")));
        awaitDeliveries();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket_work_log WHERE ticket_id=?", Integer.class, ticket)).isEqualTo(1);
        String curation = jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run WHERE inquiry_id=? AND task='CURATION'", String.class, inquiry);
        assertThat(curation).doesNotContain("화면 403 표시");
        assertThat(mapper.readTree(curation).path("problems").get(0).path("summary").asString())
                .isEqualTo(ImagePublicationBoundary.EMPTY_SUMMARY);
        assertThat(jdbc.queryForObject("SELECT summary FROM standard_request WHERE id=?", String.class, standard)).isEqualTo("가상 요청");
    }
}
