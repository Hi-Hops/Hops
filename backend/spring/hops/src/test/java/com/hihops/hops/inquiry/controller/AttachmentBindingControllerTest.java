package com.hihops.hops.inquiry.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.hihops.hops.agent.service.AgentDispatchProperties;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.service.ImageCleanupService;
import com.hihops.hops.image.service.ImageExpiryService;
import com.hihops.hops.image.service.ImageSweepService;
import com.hihops.hops.image.service.port.ImageObjectStore;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;
import com.hihops.hops.inquiry.service.AttachmentBindingService;
import com.hihops.hops.inquiry.service.ImageAnalysisTargets;
import com.hihops.hops.inquiry.service.ImageDisclosureIntents;

import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"hops.image-attachments.message-link-enabled=true",
        "hops.image-attachments.enabled=true", "hops.image-attachments.bucket=test-private",
        "SPRING_SERVICE_TOKEN=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
@AutoConfigureMockMvc
@ActiveProfiles({"db", "test"})
class AttachmentBindingControllerTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper mapper;
    @Autowired ImageAnalysisTargets analysisTargets;
    @Autowired ImageExpiryService expiry;
    @Autowired ImageCleanupService cleanup;
    @Autowired ImageSweepService sweep;
    @Autowired AttachmentBindingService binding;
    @Autowired ImageDisclosureIntents disclosure;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean S3Client s3Client;
    @MockitoBean ImageObjectStore store;
    @MockitoBean ImagePrivacyProtector privacy;
    @MockitoBean AgentDispatchProperties dispatchProperties;
    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();

    @BeforeEach
    void setup() {
        when(privacy.protect(any())).thenAnswer(call -> call.getArgument(0));
        jdbc.update("INSERT INTO department (id, code, name) VALUES (?, ?, '첨부 결합 테스트')", department,
                "IB_" + department.toString().substring(0, 8));
        for (UUID id : List.of(owner, other)) {
            jdbc.update("INSERT INTO member (id, login_id, employee_no, password_hash, name, department_id) "
                    + "VALUES (?, ?, ?, 'fixture', '테스트', ?)", id, id.toString(), id.toString(), department);
        }
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM image_attachment_disclosure_intent WHERE attachment_id IN (SELECT id FROM inquiry_image_attachment_details WHERE owner_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM image_attachment_analysis_target WHERE attachment_id IN (SELECT id FROM inquiry_image_attachment_details WHERE owner_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM image_attachment_analysis_history WHERE attachment_id IN (SELECT id FROM inquiry_image_attachment_details WHERE owner_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM image_attachment_problem_link WHERE attachment_id IN (SELECT id FROM inquiry_image_attachment_details WHERE owner_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM image_attachment_problem_link_history WHERE attachment_id IN (SELECT id FROM inquiry_image_attachment_details WHERE owner_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM image_asset WHERE owner_member_id IN (?, ?)", owner, other);
        jdbc.update("UPDATE inquiry SET current_run_id = NULL WHERE requester_member_id IN (?, ?)", owner, other);
        jdbc.update("DELETE FROM message_revision WHERE message_id IN (SELECT id FROM message WHERE inquiry_id IN (SELECT id FROM inquiry WHERE requester_member_id IN (?, ?)))", owner, other);
        jdbc.update("DELETE FROM standard_request WHERE inquiry_problem_id IN (SELECT id FROM inquiry_problem WHERE inquiry_id IN (SELECT id FROM inquiry WHERE requester_member_id IN (?, ?)))", owner, other);
        jdbc.update("DELETE FROM inquiry_problem WHERE inquiry_id IN (SELECT id FROM inquiry WHERE requester_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM agent_run WHERE inquiry_id IN (SELECT id FROM inquiry WHERE requester_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM message WHERE inquiry_id IN (SELECT id FROM inquiry WHERE requester_member_id IN (?, ?))", owner, other);
        jdbc.update("DELETE FROM inquiry WHERE requester_member_id IN (?, ?)", owner, other);
        jdbc.update("DELETE FROM idempotency_key WHERE actor_member_id IN (?, ?)", owner, other);
        jdbc.update("DELETE FROM member WHERE id IN (?, ?)", owner, other);
        jdbc.update("DELETE FROM department WHERE id = ?", department);
    }

    @Test
    void 이미지_단독_첫_문의는_빈_원문과_첨부를_저장하고_재전송해도_한번만_생성한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID request = UUID.randomUUID();
        var body = createBody(request, List.of(image));
        body.put("content", "");
        String receipt = create(owner, request, body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        create(owner, request, body).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT content FROM message WHERE inquiry_id=?", String.class, inquiry)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT title FROM inquiry WHERE id=?", String.class, inquiry)).isEqualTo("이미지 문의");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM message WHERE inquiry_id=?", Integer.class, inquiry)).isEqualTo(1);
        var input = mapper.readTree(jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run WHERE inquiry_id=?",
                String.class, inquiry));
        assertThat(input.path("messages").size()).isEqualTo(1);
        assertThat(input.path("messages").get(0).path("content").asString()).isEmpty();
        assertThat(input.path("messages").get(0).path("imageAttachments").get(0).path("attachmentId").asString())
                .isEqualTo(image.toString());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void 전송_때_공개_동의는_단일_문제에만_한번_적용한다(int count) throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID request = UUID.randomUUID();
        var body = createBody(request, List.of(image));
        body.put("discloseAttachmentIds", List.of(image));
        String receipt = create(owner, request, body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        create(owner, request, body).andExpect(status().isOk());
        finishCurrent(inquiry);
        for (int i = 1; i <= count; i++) problem(inquiry, i);
        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(ignored -> disclosure.apply(inquiry, owner));
        transaction.executeWithoutResult(ignored -> disclosure.apply(inquiry, owner));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id = ?",
                Integer.class, image)).isEqualTo(count == 1 ? 1 : 0);
        assertThat(jdbc.queryForObject("SELECT pending FROM image_attachment_disclosure_intent WHERE attachment_id = ?",
                Boolean.class, image)).isFalse();
    }

    @Test
    void 이번_메시지에_없는_이미지의_공개_동의는_문의와_함께_거부한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID otherImage = attachment(other, "READY", false);
        UUID request = UUID.randomUUID();
        var body = createBody(request, List.of(image));
        body.put("discloseAttachmentIds", List.of(otherImage));
        create(owner, request, body).andExpect(status().isBadRequest());
        assertThat(state(image)).isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry WHERE requester_member_id = ?", Integer.class, owner)).isZero();
    }

    @Test
    void 메시지_차수가_달라지면_전송_때의_공개_의사를_적용하지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID request = UUID.randomUUID();
        var body = createBody(request, List.of(image));
        body.put("discloseAttachmentIds", List.of(image));
        String receipt = create(owner, request, body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        finishCurrent(inquiry);
        problem(inquiry, 1);
        jdbc.update("UPDATE message SET revision = 2 WHERE id = (SELECT message_id FROM inquiry_image_attachment_details WHERE id = ?)", image);
        new TransactionTemplate(transactions)
                .executeWithoutResult(ignored -> disclosure.apply(inquiry, owner));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id = ?",
                Integer.class, image)).isZero();
        assertThat(jdbc.queryForObject("SELECT pending FROM image_attachment_disclosure_intent WHERE attachment_id = ?",
                Boolean.class, image)).isFalse();
    }

    @Test
    void 후속_이미지_단독_메시지도_실행_대화에서_제외되지_않는다() throws Exception {
        UUID firstRequest = UUID.randomUUID();
        String receipt = create(owner, firstRequest, createBody(firstRequest, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        UUID image = attachment(owner, "READY", false);
        UUID request = UUID.randomUUID();
        mvc.perform(post("/api/v2/inquiries/" + inquiry + "/messages")
                .with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", request)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", 1,
                        "content", "", "problemIds", List.of(), "attachmentIds", List.of(image)))))
                .andExpect(status().isOk());
        var input = mapper.readTree(jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run "
                + "WHERE id=(SELECT current_run_id FROM inquiry WHERE id=?)", String.class, inquiry));
        assertThat(input.path("messages").size()).isEqualTo(2);
        assertThat(input.path("messages").get(1).path("content").asString()).isEmpty();
        assertThat(input.path("messages").get(1).path("imageAttachments").get(0).path("attachmentId").asString())
                .isEqualTo(image.toString());
    }

    @Test
    void 이미지가_있는_메시지만_빈_본문으로_정정하고_기존_이미지와_원문_이력을_보존한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        UUID message = jdbc.queryForObject("SELECT message_id FROM inquiry_image_attachment_details WHERE id=?", UUID.class, image);
        UUID request = UUID.randomUUID();
        var body = mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", 1,
                "expectedMessageRevision", 1, "content", ""));
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post("/api/v2/inquiries/" + inquiry + "/messages/" + message + "/revisions")
                    .with(jwt().jwt(token -> token.subject(owner.toString())))
                    .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", request).content(body))
                    .andExpect(status().isOk());
        }
        assertThat(jdbc.queryForObject("SELECT content FROM message WHERE id=?", String.class, message)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT revision FROM message WHERE id=?", Integer.class, message)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT content FROM message_revision WHERE message_id=?", String.class, message))
                .isEqualTo("화면 오류");
        assertThat(jdbc.queryForObject("SELECT message_id FROM inquiry_image_attachment_details WHERE id=?", UUID.class, image)).isEqualTo(message);
    }

    @Test
    void 첨부_없는_빈_문의와_공백_본문은_거부하고_타인_이미지는_결합하지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        for (String content : List.of("", " \u3000\n")) {
            UUID request = UUID.randomUUID();
            var body = createBody(request, content.isEmpty() ? List.of() : List.of(image));
            body.put("content", content);
            create(owner, request, body).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fieldErrors[0].field").value("content"));
        }
        UUID request = UUID.randomUUID();
        var body = createBody(request, List.of(image));
        body.put("content", "");
        create(other, request, body).andExpect(status().isNotFound());
        assertThat(state(image)).isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry WHERE requester_member_id IN (?,?)",
                Integer.class, owner, other)).isZero();
    }

    @Test
    void 텍스트_단독_메시지를_빈_원문으로_정정하면_기존_본문과_차수를_유지한다() throws Exception {
        UUID firstRequest = UUID.randomUUID();
        String receipt = create(owner, firstRequest, createBody(firstRequest, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        UUID message = jdbc.queryForObject("SELECT id FROM message WHERE inquiry_id=?", UUID.class, inquiry);
        UUID request = UUID.randomUUID();
        mvc.perform(post("/api/v2/inquiries/" + inquiry + "/messages/" + message + "/revisions")
                .with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", request)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", 1,
                        "expectedMessageRevision", 1, "content", ""))))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT content FROM message WHERE id=?", String.class, message)).isEqualTo("화면 오류");
        assertThat(jdbc.queryForObject("SELECT revision FROM message WHERE id=?", Integer.class, message)).isEqualTo(1);
    }

    private UUID createWithImage(UUID id) throws Exception {
        UUID request = UUID.randomUUID();
        String response = create(owner, request, createBody(request, List.of(id))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
    }

    private void finishCurrent(UUID inquiry) {
        jdbc.update("UPDATE agent_run SET run_status='SUCCEEDED', started_at=now(), completed_at=now() "
                + "WHERE id=(SELECT current_run_id FROM inquiry WHERE id=?)", inquiry);
    }

    private UUID imageDerivedAnswer(UUID inquiry) {
        UUID run = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        UUID answer = UUID.randomUUID();
        jdbc.update("INSERT INTO message(id,inquiry_id,sequence_no,sender_type,content,message_status,payload) "
                + "VALUES (?,?,2,'AI','가상 이미지 관찰','COMPLETED',?::jsonb)", answer, inquiry,
                mapper.writeValueAsString(Map.of("answerRunId", run)));
        jdbc.update("UPDATE agent_run SET run_status='SUCCEEDED', started_at=now(), completed_at=now(), "
                + "input_snapshot=jsonb_set(jsonb_set(input_snapshot,'{answerMessageId}',to_jsonb(?::text)), "
                + "'{messages,0,imageAttachments}',?::jsonb) WHERE id=?", answer.toString(),
                mapper.writeValueAsString(List.of(Map.of("attachmentId", UUID.randomUUID(), "digest", "a".repeat(64)))), run);
        return answer;
    }

    private UUID problem(UUID inquiry, int number) {
        UUID id = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_run (id,inquiry_id,task,run_status,input_version,input_snapshot,model_version,prompt_version,schema_version,started_at,completed_at) "
                + "VALUES (?,?,'INQUIRY_ANALYSIS','SUCCEEDED',1,'{}','test','test','test',now(),now())", run, inquiry);
        jdbc.update("INSERT INTO inquiry_problem (id,inquiry_id,problem_no,title,problem_status) VALUES (?,?,?,'테스트','CLARIFYING')", id, inquiry, number);
        String details = "{\"taskOrScreen\":null,\"requestedAccess\":null,\"businessPurpose\":null,\"expectedBehavior\":null,\"actualBehavior\":null,\"occurredAt\":null,\"currentWorkflow\":null,\"desiredChange\":null,\"acceptanceCriteria\":[]}";
        jdbc.update("INSERT INTO standard_request (inquiry_problem_id,inquiry_version,agent_run_id,intent,work_type,summary,type_detail) "
                + "VALUES (?,1,?,'OBSERVED_SYMPTOM','INVESTIGATION','테스트',?::jsonb)", id, run, details);
        return id;
    }

    private ResultActions link(UUID actor, UUID inquiry, UUID image, UUID request, int inquiryVersion,
            int linkRevision, List<UUID> problems, boolean confirmed) throws Exception {
        return mvc.perform(post("/api/v2/inquiries/{inquiry}/image-attachments/{image}/problem-links", inquiry, image)
                .with(jwt().jwt(token -> token.subject(actor.toString())))
                .header("Idempotency-Key", request).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", inquiryVersion,
                        "expectedLinkRevision", linkRevision, "problemIds", problems, "confirmImageDisclosure", confirmed))));
    }

    private ResultActions selectAnalysis(UUID actor, UUID inquiry, UUID image, UUID request, int inquiryVersion,
            int analysisRevision, List<UUID> problems) throws Exception {
        return mvc.perform(post("/api/v2/inquiries/{inquiry}/image-attachments/{image}/analysis-targets", inquiry, image)
                .with(jwt().jwt(token -> token.subject(actor.toString())))
                .header("Idempotency-Key", request).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", inquiryVersion,
                        "expectedAnalysisRevision", analysisRevision, "problemIds", problems))));
    }

    private ResultActions runImageAnalysis(UUID actor, UUID inquiry, UUID image, UUID request, int inquiryVersion,
            int analysisRevision) throws Exception {
        return mvc.perform(post("/api/v2/inquiries/{inquiry}/image-attachments/{image}/analysis-runs", inquiry, image)
                .with(jwt().jwt(token -> token.subject(actor.toString())))
                .header("Idempotency-Key", request).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", inquiryVersion,
                        "expectedAnalysisRevision", analysisRevision))));
    }

    @Test
    void 이미지_재분석은_현재_선택과_그_이미지만_새_실행에_고정하고_중복_요청을_재사용한다() throws Exception {
        UUID first = attachment(owner, "READY", false);
        UUID second = attachment(owner, "READY", false);
        UUID createKey = UUID.randomUUID();
        String receipt = create(owner, createKey, createBody(createKey, List.of(first, second)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        UUID oldRun = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        jdbc.update("UPDATE agent_run SET run_status='FAILED',error_code='MODEL_UNAVAILABLE',started_at=now(),completed_at=now() WHERE id=?", oldRun);
        UUID problem = problem(inquiry, 1);
        selectAnalysis(owner, inquiry, first, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isOk());
        UUID request = UUID.randomUUID();
        String created = runImageAnalysis(owner, inquiry, first, request, 2, 1).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String replay = runImageAnalysis(owner, inquiry, first, request, 2, 1).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID newRun = UUID.fromString(mapper.readTree(created).path("resource").path("id").asString());
        assertThat(mapper.readTree(replay).path("resource").path("id").asString()).isEqualTo(newRun.toString());
        assertThat(mapper.readTree(created).path("resource").path("type").asString()).isEqualTo("RUN");
        assertThat(newRun).isNotEqualTo(oldRun);
        var input = mapper.readTree(jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run WHERE id=?", String.class, newRun));
        assertThat(input.path("inquiryVersion").asInt()).isEqualTo(2);
        assertThat(input.path("problemIds").get(0).asString()).isEqualTo(problem.toString());
        var images = input.path("messages").get(0).path("imageAttachments");
        assertThat(images.size()).isEqualTo(1);
        assertThat(images.get(0).path("attachmentId").asString()).isEqualTo(first.toString());
        assertThat(images.get(0).path("analysisProblemIds").get(0).asString()).isEqualTo(problem.toString());
        assertThat(input.toString()).doesNotContain(second.toString());
        assertThat(jdbc.queryForObject("SELECT run_status FROM agent_run WHERE id=?", String.class, oldRun)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket WHERE inquiry_id=?", Integer.class, inquiry)).isZero();
        runImageAnalysis(owner, inquiry, first, UUID.randomUUID(), 2, 1).andExpect(status().isConflict());
        jdbc.update("UPDATE agent_run SET run_status='FAILED',error_code='MODEL_UNAVAILABLE',started_at=now(),completed_at=now() WHERE id=?", newRun);
        mvc.perform(get("/api/v2/runs/{id}", newRun).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.error.retryable").value(true));
        UUID retryKey = UUID.randomUUID();
        String retry = mvc.perform(post("/api/v2/runs/{id}/retries", newRun)
                .with(jwt().jwt(token -> token.subject(owner.toString()))).header("Idempotency-Key", retryKey)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of(
                        "requestId", retryKey, "expectedInquiryVersion", 2))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        UUID retryRun = UUID.fromString(mapper.readTree(retry).path("resource").path("id").asString());
        var retried = mapper.readTree(jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run WHERE id=?", String.class, retryRun));
        assertThat(retried.path("messages").get(0).path("imageAttachments").get(0).path("analysisProblemIds").get(0).asString())
                .isEqualTo(problem.toString());
        assertThat(retried.toString()).doesNotContain(second.toString());
    }

    @Test
    void 이미지_재분석은_소유권과_하나의_유효한_선택을_요구한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID first = problem(inquiry, 1);
        UUID second = problem(inquiry, 2);
        runImageAnalysis(other, inquiry, image, UUID.randomUUID(), 1, 0).andExpect(status().isNotFound());
        runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0).andExpect(status().isConflict());
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(first, second)).andExpect(status().isOk());
        runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INQUIRY_VERSION_CONFLICT"));
        runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ATTACHMENT_ANALYSIS_VERSION_CONFLICT"));
        runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));
    }

    @Test
    void 이미지_재분석은_범위_밖이_된_문제나_손상된_선택을_사용하지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isOk());
        UUID before = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        jdbc.update("UPDATE inquiry_problem SET problem_status='OUT_OF_SCOPE' WHERE id=?", problem);
        runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 1).andExpect(status().isConflict());
        jdbc.update("UPDATE inquiry_problem SET problem_status='CLARIFYING' WHERE id=?", problem);
        jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids='[]'::jsonb WHERE attachment_id=?", image);
        runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 1).andExpect(status().isConflict());
        jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids=?::jsonb WHERE attachment_id=?",
                mapper.writeValueAsString(List.of(problem)), image);
        jdbc.update("UPDATE message SET payload=jsonb_set(payload,'{pendingTarget}','true'::jsonb) "
                + "WHERE id=(SELECT message_id FROM inquiry_image_attachment_details WHERE id=?)", image);
        runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 1).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry)).isEqualTo(before);
    }

    @Test
    void 이미지_재분석_동시_접수는_한_실행만_만든다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isOk());
        int before = jdbc.queryForObject("SELECT count(*) FROM agent_run WHERE inquiry_id=?", Integer.class, inquiry);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var calls = IntStream.range(0, 2).mapToObj(index -> pool.submit(() -> {
                start.await();
                return runImageAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 1)
                        .andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            assertThat(List.of(calls.get(0).get(10, TimeUnit.SECONDS), calls.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_run WHERE inquiry_id=?", Integer.class, inquiry))
                .isEqualTo(before + 1);
    }

    @Test
    void 분석_대상을_선택하고_조회해도_담당자에게_공개되지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID first = problem(inquiry, 1);
        UUID second = problem(inquiry, 2);
        UUID request = UUID.randomUUID();
        selectAnalysis(owner, inquiry, image, request, 1, 0, List.of(first, second)).andExpect(status().isOk());
        selectAnalysis(owner, inquiry, image, request, 1, 0, List.of(first, second)).andExpect(status().isOk());
        mvc.perform(get("/api/v2/image-attachments/{id}", image).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.analysisRevision").value(1))
                .andExpect(jsonPath("$.analysisProblemIds.length()").value(2))
                .andExpect(jsonPath("$.linkRevision").value(0)).andExpect(jsonPath("$.problemIds").isEmpty());
        assertThat(jdbc.queryForObject("SELECT version FROM inquiry WHERE id=?", Integer.class, inquiry)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_analysis_history WHERE attachment_id=?", Integer.class, image)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, image)).isZero();
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 1, List.of()).andExpect(status().isOk());
        mvc.perform(get("/api/v2/image-attachments/{id}", image).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.analysisRevision").value(2))
                .andExpect(jsonPath("$.analysisProblemIds").isEmpty());
    }

    @Test
    void 새_실행_입력에는_대상_문제에_해당하는_이미지별_선택만_포함한다() throws Exception {
        UUID first = attachment(owner, "READY", false);
        UUID second = attachment(owner, "READY", false);
        UUID request = UUID.randomUUID();
        String receipt = create(owner, request, createBody(request, List.of(first, second)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        finishCurrent(inquiry);
        UUID firstProblem = problem(inquiry, 1);
        UUID secondProblem = problem(inquiry, 2);
        selectAnalysis(owner, inquiry, first, UUID.randomUUID(), 1, 0, List.of(firstProblem)).andExpect(status().isOk());
        selectAnalysis(owner, inquiry, second, UUID.randomUUID(), 2, 0, List.of(secondProblem)).andExpect(status().isOk());
        UUID sendKey = UUID.randomUUID();
        mvc.perform(post("/api/v2/inquiries/{id}/messages", inquiry)
                .with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", sendKey)
                .content(mapper.writeValueAsBytes(Map.of("requestId", sendKey, "expectedInquiryVersion", 3,
                        "content", "첫 번째 문제 보완", "problemIds", List.of(firstProblem), "attachmentIds", List.of()))))
                .andExpect(status().isOk());
        var input = mapper.readTree(jdbc.queryForObject("SELECT r.input_snapshot::text FROM inquiry i "
                + "JOIN agent_run r ON r.id=i.current_run_id WHERE i.id=?", String.class, inquiry));
        var images = input.path("messages").get(0).path("imageAttachments");
        assertThat(images.size()).isEqualTo(1);
        assertThat(images.get(0).path("attachmentId").asString()).isEqualTo(first.toString());
        assertThat(images.get(0).path("analysisProblemIds").get(0).asString()).isEqualTo(firstProblem.toString());
        assertThat(input.toString()).doesNotContain(second.toString());
    }

    @Test
    void 실행_입력의_이미지_분석_선택_이력이_불일치하면_메시지도_저장하지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isOk());
        jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids='[]'::jsonb WHERE attachment_id=?", image);
        UUID request = UUID.randomUUID();
        mvc.perform(post("/api/v2/inquiries/{id}/messages", inquiry)
                .with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", request)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", 2,
                        "content", "선택한 문제 보완", "problemIds", List.of(problem), "attachmentIds", List.of()))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
        assertThat(jdbc.queryForObject("SELECT version FROM inquiry WHERE id=?", Integer.class, inquiry)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM message WHERE inquiry_id=?", Integer.class, inquiry)).isEqualTo(1);
    }

    @Test
    void 분석_대상_변경은_소유권_차수와_진행중인_실행을_확인한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        UUID problem = problem(inquiry, 1);
        selectAnalysis(other, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isNotFound());
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_analysis_target WHERE attachment_id=?", Integer.class, image)).isZero();
        finishCurrent(inquiry);
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem, problem)).andExpect(status().isBadRequest());
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(UUID.randomUUID())).andExpect(status().isBadRequest());
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 2, 0, List.of(problem)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INQUIRY_VERSION_CONFLICT"));
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 1, List.of(problem)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ATTACHMENT_ANALYSIS_VERSION_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT version FROM inquiry WHERE id=?", Integer.class, inquiry)).isEqualTo(1);
    }

    @Test
    void 분석_대상_변경_전의_실패_입력은_새_버전으로_재시도하지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        UUID run = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        jdbc.update("UPDATE agent_run SET run_status='FAILED',error_code='MODEL_UNAVAILABLE',started_at=now(),completed_at=now() WHERE id=?", run);
        UUID problem = problem(inquiry, 1);
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isOk());
        mvc.perform(get("/api/v2/runs/{id}", run).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.error.retryable").value(false));
        UUID request = UUID.randomUUID();
        mvc.perform(post("/api/v2/runs/{id}/retries", run).with(jwt().jwt(token -> token.subject(owner.toString())))
                .header("Idempotency-Key", request).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", 2))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RUN_NOT_RETRYABLE"));
        assertThat(jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry)).isEqualTo(run);
    }

    @Test
    void 동시_분석_대상_변경은_하나만_적용한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var calls = IntStream.range(0, 2).mapToObj(index -> pool.submit(() -> {
                start.await();
                return selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem))
                        .andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            assertThat(List.of(calls.get(0).get(10, TimeUnit.SECONDS), calls.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_analysis_history WHERE attachment_id=?", Integer.class, image)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_analysis_target WHERE attachment_id=?", Integer.class, image)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "extra", "other-actor"})
    void 분석_대상_이력이_현재_선택과_다르면_조회하지_않는다(String tamper) throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem)).andExpect(status().isOk());
        switch (tamper) {
            case "empty" -> jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids='[]'::jsonb WHERE attachment_id=?", image);
            case "extra" -> jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids=?::jsonb WHERE attachment_id=?",
                    mapper.writeValueAsString(List.of(problem, UUID.randomUUID())), image);
            case "other-actor" -> jdbc.update("UPDATE image_attachment_analysis_history SET actor_member_id=? WHERE attachment_id=?", other, image);
            default -> throw new IllegalArgumentException(tamper);
        }
        mvc.perform(get("/api/v2/image-attachments/{id}", image).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
        mvc.perform(get("/api/v2/image-attachments/{id}", image).with(jwt().jwt(token -> token.subject(other.toString()))))
                .andExpect(status().isNotFound());
    }

    @Test
    void 문의자가_이미지_공개_대상을_확인하면_이력과_차수를_저장하고_재전송은_재사용한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID first = problem(inquiry, 1);
        UUID second = problem(inquiry, 2);
        UUID key = UUID.randomUUID();
        link(owner, inquiry, image, key, 1, 0, List.of(first, second), true).andExpect(status().isOk());
        link(owner, inquiry, image, key, 1, 0, List.of(first, second), true).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT version FROM inquiry WHERE id=?", Integer.class, inquiry)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link_history WHERE attachment_id=?", Integer.class, image)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT problem_id FROM image_attachment_problem_link WHERE attachment_id=?", UUID.class, image))
                .containsExactlyInAnyOrder(first, second);
        mvc.perform(get("/api/v2/image-attachments/{id}", image).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.linkRevision").value(1))
                .andExpect(jsonPath("$.problemIds.length()").value(2));
        link(owner, inquiry, image, key, 1, 0, List.of(first), true).andExpect(status().isConflict());
    }

    @Test
    void 공개_확인과_본인_소유_같은_문의_차수를_검사한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        UUID key = UUID.randomUUID();
        link(other, inquiry, image, key, 1, 0, List.of(problem), true).andExpect(status().isNotFound());
        key = UUID.randomUUID();
        link(owner, inquiry, image, key, 1, 0, List.of(problem), false).andExpect(status().isBadRequest());
        key = UUID.randomUUID();
        link(owner, inquiry, image, key, 1, 0, List.of(problem, problem), true).andExpect(status().isBadRequest());
        key = UUID.randomUUID();
        link(owner, inquiry, image, key, 1, 0, List.of(UUID.randomUUID()), true).andExpect(status().isBadRequest());
        key = UUID.randomUUID();
        link(owner, inquiry, image, key, 2, 0, List.of(problem), true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INQUIRY_VERSION_CONFLICT"));
        key = UUID.randomUUID();
        link(owner, inquiry, image, key, 1, 1, List.of(problem), true).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ATTACHMENT_LINK_VERSION_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link_history WHERE attachment_id=?", Integer.class, image)).isZero();
    }

    @Test
    void 같은_문의자의_다른_문의에_속한_이미지나_문제도_연결하지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID ownProblem = problem(inquiry, 1);
        UUID createKey = UUID.randomUUID();
        String receipt = create(owner, createKey, createBody(createKey, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID otherInquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        UUID otherProblem = problem(otherInquiry, 1);
        link(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(otherProblem), true).andExpect(status().isBadRequest());
        link(owner, otherInquiry, image, UUID.randomUUID(), 1, 0, List.of(ownProblem), true).andExpect(status().isNotFound());
        selectAnalysis(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(otherProblem)).andExpect(status().isBadRequest());
        selectAnalysis(owner, otherInquiry, image, UUID.randomUUID(), 1, 0, List.of(ownProblem)).andExpect(status().isNotFound());
        runImageAnalysis(owner, otherInquiry, image, UUID.randomUUID(), 1, 0).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link_history WHERE attachment_id=?", Integer.class, image)).isZero();
    }

    @Test
    void 공개_철회와_메시지_정정은_연결을_보류하고_이미지와_이력을_보존한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        UUID key = UUID.randomUUID();
        link(owner, inquiry, image, key, 1, 0, List.of(problem), true).andExpect(status().isOk());
        UUID operation = jdbc.queryForObject("SELECT operation_id FROM idempotency_key WHERE actor_member_id=? AND idempotency_key=?",
                UUID.class, owner, key.toString());
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                analysisTargets.replace(owner, inquiry, image, operation, 0, List.of(problem)));
        UUID message = jdbc.queryForObject("SELECT message_id FROM inquiry_image_attachment_details WHERE id=?", UUID.class, image);
        UUID revise = UUID.randomUUID();
        mvc.perform(post("/api/v2/inquiries/{inquiry}/messages/{message}/revisions", inquiry, message)
                .with(jwt().jwt(token -> token.subject(owner.toString()))).header("Idempotency-Key", revise)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of("requestId", revise,
                        "expectedInquiryVersion", 2, "expectedMessageRevision", 1, "content", "정정한 화면 설명"))))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, image)).isZero();
        assertThat(jdbc.queryForList("SELECT reason FROM image_attachment_problem_link_history WHERE attachment_id=? ORDER BY link_revision", String.class, image))
                .containsExactly("USER_CONFIRMED", "MESSAGE_REVISED");
        assertThat(jdbc.queryForObject("SELECT link_revision FROM inquiry_image_attachment_details WHERE id=?", Integer.class, image)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_analysis_target WHERE attachment_id=?", Integer.class, image)).isZero();
        assertThat(jdbc.queryForList("SELECT reason FROM image_attachment_analysis_history WHERE attachment_id=? ORDER BY analysis_revision", String.class, image))
                .containsExactly("USER_SELECTED", "MESSAGE_REVISED");
        assertThat(state(image)).isEqualTo("BOUND");
    }

    @Test
    void 빈_문제_목록은_공개를_철회하고_이전_선택을_이력에_남긴다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        link(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem), true).andExpect(status().isOk());
        link(owner, inquiry, image, UUID.randomUUID(), 2, 1, List.of(), false).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, image)).isZero();
        var history = jdbc.queryForList("SELECT problem_ids::text FROM image_attachment_problem_link_history WHERE attachment_id=? ORDER BY link_revision", String.class, image);
        assertThat(history).hasSize(2);
        assertThat(mapper.readTree(history.get(0)).get(0).asString()).isEqualTo(problem.toString());
        assertThat(mapper.readTree(history.get(1))).isEmpty();
        mvc.perform(get("/api/v2/image-attachments/{id}", image).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.linkRevision").value(2))
                .andExpect(jsonPath("$.problemIds").isEmpty());
    }

    @Test
    void 공개_변경은_진행_중인_분석을_같은_대상으로_이어가고_티켓을_만들지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        UUID oldRun = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        UUID key = UUID.randomUUID();
        link(owner, inquiry, image, key, 1, 0, List.of(), false).andExpect(status().isOk());
        UUID next = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        assertThat(next).isNotEqualTo(oldRun);
        assertThat(jdbc.queryForObject("SELECT run_status FROM agent_run WHERE id=?", String.class, oldRun)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT input_version FROM agent_run WHERE id=?", Integer.class, next)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket WHERE inquiry_id=?", Integer.class, inquiry)).isZero();
    }

    @Test
    void 공개_변경으로_새_문제_분석을_재개할_때_기존_원문_범위를_유지한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        UUID original = jdbc.queryForObject("SELECT message_id FROM inquiry_image_attachment_details WHERE id=?", UUID.class, image);
        UUID unrelated = UUID.randomUUID();
        jdbc.update("INSERT INTO message (id,inquiry_id,sequence_no,sender_type,content,message_status) "
                + "VALUES (?,?,2,'USER','다른 문제','COMPLETED')", unrelated, inquiry);

        link(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(), false).andExpect(status().isOk());

        var input = mapper.readTree(jdbc.queryForObject("SELECT r.input_snapshot::text FROM inquiry i "
                + "JOIN agent_run r ON r.id=i.current_run_id WHERE i.id=?", String.class, inquiry));
        assertThat(input.path("problems").isEmpty()).isTrue();
        assertThat(input.path("messages").size()).isEqualTo(1);
        assertThat(input.path("messages").get(0).path("id").asString()).isEqualTo(original.toString());
    }

    @Test
    void 진행_중인_분석의_대상_문제도_공개_범위_변경_후_유지한다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        UUID problem = problem(inquiry, 1);
        UUID oldRun = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        jdbc.update("UPDATE agent_run SET input_snapshot=jsonb_set(input_snapshot,'{problemIds}',?::jsonb) WHERE id=?",
                mapper.writeValueAsString(List.of(problem)), oldRun);
        link(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem), true).andExpect(status().isOk());
        UUID next = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        var snapshot = mapper.readTree(jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run WHERE id=?", String.class, next));
        assertThat(snapshot.path("problemIds").get(0).asString()).isEqualTo(problem.toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ticket WHERE inquiry_id=?", Integer.class, inquiry)).isZero();
    }

    @Test
    void 동시_공개_변경은_한_요청만_반영하고_이력을_중복하지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID inquiry = createWithImage(image);
        finishCurrent(inquiry);
        UUID problem = problem(inquiry, 1);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var calls = IntStream.range(0, 2).mapToObj(n -> pool.submit(() -> {
                start.await();
                return link(owner, inquiry, image, UUID.randomUUID(), 1, 0, List.of(problem), true)
                        .andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            assertThat(List.of(calls.get(0).get(10, TimeUnit.SECONDS), calls.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link_history WHERE attachment_id=?", Integer.class, image)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, image)).isEqualTo(1);
    }

    @Test
    void 첫_문의에_여러_이미지를_순서대로_연결하고_같은_요청은_재사용한다() throws Exception {
        UUID first = attachment(owner, "READY", false);
        UUID second = attachment(owner, "READY", false);
        UUID request = UUID.randomUUID();
        Map<String, Object> body = createBody(request, List.of(second, first));
        String response = create(owner, request, body).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        create(owner, request, body).andExpect(status().isOk());
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        List<UUID> ordered = jdbc.queryForList("SELECT a.id FROM inquiry_image_attachment_details a JOIN message m ON m.id = a.message_id "
                + "WHERE m.inquiry_id = ? ORDER BY a.message_position", UUID.class, inquiry);
        assertThat(ordered).containsExactly(second, first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry WHERE requester_member_id = ?", Integer.class, owner)).isEqualTo(1);
        create(owner, UUID.randomUUID(), createBody(UUID.randomUUID(), List.of(first))).andExpect(status().isBadRequest());
        UUID retryKey = UUID.randomUUID();
        create(owner, retryKey, createBody(retryKey, List.of(first))).andExpect(status().isConflict());
    }

    @Test
    void 다른_사용자_첨부가_섞이면_모든_연결과_문의_생성을_취소한다() throws Exception {
        UUID mine = attachment(owner, "READY", false);
        UUID theirs = attachment(other, "READY", false);
        UUID request = UUID.randomUUID();
        create(owner, request, createBody(request, List.of(mine, theirs))).andExpect(status().isNotFound());
        assertThat(state(mine)).isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry WHERE requester_member_id = ?", Integer.class, owner)).isZero();
    }

    @Test
    void 후속_메시지는_준비된_첨부만_연결하며_만료되거나_중복된_목록은_거부한다() throws Exception {
        UUID createKey = UUID.randomUUID();
        String response = create(owner, createKey, createBody(createKey, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        UUID good = attachment(owner, "READY", false);
        UUID expired = attachment(owner, "READY", true);
        UUID pending = attachment(owner, "PENDING", false);
        UUID firstKey = UUID.randomUUID();
        send(owner, inquiry, firstKey, List.of(good, expired)).andExpect(status().isConflict());
        assertThat(state(good)).isEqualTo("READY");
        UUID pendingKey = UUID.randomUUID();
        send(owner, inquiry, pendingKey, List.of(good, pending)).andExpect(status().isConflict());
        assertThat(state(good)).isEqualTo("READY");
        UUID duplicateKey = UUID.randomUUID();
        send(owner, inquiry, duplicateKey, List.of(good, good)).andExpect(status().isBadRequest());
        UUID nullKey = UUID.randomUUID();
        send(owner, inquiry, nullKey, Arrays.asList(good, null)).andExpect(status().isBadRequest());
        UUID limitKey = UUID.randomUUID();
        send(owner, inquiry, limitKey, List.of(good, good, good, good, good, good)).andExpect(status().isBadRequest());
        UUID validKey = UUID.randomUUID();
        send(owner, inquiry, validKey, List.of(good)).andExpect(status().isOk());
        send(owner, inquiry, validKey, List.of(good)).andExpect(status().isOk());
        assertThat(state(good)).isEqualTo("BOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM message WHERE inquiry_id = ?", Integer.class, inquiry)).isEqualTo(2);
    }

    @Test
    void 텍스트_후속_실행에서는_이미지_유래_자유_답변을_제외하고_공개_정책을_유지한다() throws Exception {
        UUID request = UUID.randomUUID();
        String created = create(owner, request, createBody(request, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(created).path("resource").path("id").asString());
        imageDerivedAnswer(inquiry);
        UUID run = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);

        send(owner, inquiry, UUID.randomUUID(), List.of()).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM message WHERE inquiry_id=?", Integer.class, inquiry)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_run WHERE inquiry_id=?", Integer.class, inquiry)).isEqualTo(2);
        UUID next = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry);
        assertThat(next).isNotEqualTo(run);
        var input = mapper.readTree(jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run WHERE id=?", String.class, next));
        assertThat(input.path("publicationPolicy").asString()).isEqualTo("CONFIRMED_IMAGE_V1");
        assertThat(input.path("messages").toString()).doesNotContain("가상 이미지 관찰");
        assertThat(jdbc.queryForObject("SELECT version FROM inquiry WHERE id=?", Integer.class, inquiry)).isEqualTo(2);
    }

    @Test
    void 이전에_저장한_이미지_유래_텍스트_실행도_재시도하지_않는다() throws Exception {
        UUID request = UUID.randomUUID();
        String created = create(owner, request, createBody(request, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(created).path("resource").path("id").asString());
        UUID answer = imageDerivedAnswer(inquiry);
        UUID failed = UUID.randomUUID();
        String snapshot = mapper.writeValueAsString(Map.of("answerMessageId", UUID.randomUUID(),
                "messages", List.of(Map.of("sender", "AI", "id", answer))));
        UUID trigger = jdbc.queryForObject("SELECT id FROM message WHERE inquiry_id=? AND sequence_no=1", UUID.class, inquiry);
        jdbc.update("INSERT INTO agent_run(id,inquiry_id,trigger_message_id,task,run_status,input_version,input_snapshot,model_version,prompt_version,schema_version,error_code,started_at,completed_at) "
                + "VALUES (?,?,?,'INQUIRY_ANALYSIS','FAILED',1,?::jsonb,'test','test','test','MODEL_UNAVAILABLE',now(),now())",
                failed, inquiry, trigger, snapshot);
        jdbc.update("UPDATE inquiry SET current_run_id=? WHERE id=?", failed, inquiry);
        mvc.perform(get("/api/v2/runs/{id}", failed).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.error.code").value("MODEL_UNAVAILABLE"))
                .andExpect(jsonPath("$.error.retryable").value(false));
        mvc.perform(get("/api/v2/inquiries/{id}", inquiry).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.currentRun.error.retryable").value(false));
        mvc.perform(get("/api/v2/runs/{id}", failed).with(jwt().jwt(token -> token.subject(other.toString()))))
                .andExpect(status().isNotFound());
        jdbc.update("UPDATE agent_run SET run_status='TIMED_OUT',error_code=NULL WHERE id=?", failed);
        mvc.perform(get("/api/v2/runs/{id}", failed).with(jwt().jwt(token -> token.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.error.code").value("DEADLINE_EXCEEDED"))
                .andExpect(jsonPath("$.error.retryable").value(false));
        jdbc.update("UPDATE agent_run SET run_status='FAILED',error_code='MODEL_UNAVAILABLE' WHERE id=?", failed);
        UUID retryKey = UUID.randomUUID();
        mvc.perform(post("/api/v2/runs/{id}/retries", failed).with(jwt().jwt(token -> token.subject(owner.toString())))
                .header("Idempotency-Key", retryKey).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(Map.of("requestId", retryKey, "expectedInquiryVersion", 1))))
                .andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_run WHERE inquiry_id=?", Integer.class, inquiry)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id=?", UUID.class, inquiry)).isEqualTo(failed);
    }

    @Test
    void 이미지는_메시지가_아니라_문의_전체에서_5장까지만_연결한다() throws Exception {
        UUID createKey = UUID.randomUUID();
        List<UUID> initial = List.of(attachment(owner, "READY", false), attachment(owner, "READY", false),
                attachment(owner, "READY", false));
        String response = create(owner, createKey, createBody(createKey, initial)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        List<UUID> tooMany = List.of(attachment(owner, "READY", false), attachment(owner, "READY", false),
                attachment(owner, "READY", false));
        send(owner, inquiry, UUID.randomUUID(), tooMany).andExpect(status().isBadRequest());
        assertThat(tooMany).allSatisfy(id -> assertThat(state(id)).isEqualTo("READY"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM message WHERE inquiry_id = ?", Integer.class, inquiry)).isEqualTo(1);
        send(owner, inquiry, UUID.randomUUID(), tooMany.subList(0, 2)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry_image_attachment_details a JOIN message m ON m.id = a.message_id "
                + "WHERE m.inquiry_id = ? AND a.attachment_status = 'BOUND'", Integer.class, inquiry)).isEqualTo(5);
    }

    @Test
    void 기존_본문의_해시는_유지하고_빈_목록은_같은_요청으로_취급한다() throws Exception {
        UUID request = UUID.randomUUID();
        Map<String, Object> body = createBody(request, null);
        create(owner, request, body).andExpect(status().isOk());
        record Legacy(UUID requestId, String content, UUID reportedSystemId) { }
        String oldHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsBytes(new Legacy(request, "화면 오류", null))));
        assertThat(jdbc.queryForObject("SELECT request_hash FROM idempotency_key WHERE actor_member_id = ?",
                String.class, owner)).isEqualTo(oldHash);
        body.put("attachmentIds", List.of());
        create(owner, request, body).andExpect(status().isOk());
        body.put("attachmentIds", null);
        create(owner, request, body).andExpect(status().isBadRequest());
    }

    @Test
    void 기존_후속_메시지_해시도_유지한다() throws Exception {
        UUID createKey = UUID.randomUUID();
        String response = create(owner, createKey, createBody(createKey, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        UUID request = UUID.randomUUID();
        Map<String, Object> body = new HashMap<>(Map.of("requestId", request, "expectedInquiryVersion", 1,
                "content", "추가 화면", "problemIds", List.of()));
        var base = post("/api/v2/inquiries/" + inquiry + "/messages").with(jwt().jwt(token -> token.subject(owner.toString())))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", request);
        mvc.perform(base.content(mapper.writeValueAsBytes(body))).andExpect(status().isOk());
        record Legacy(UUID requestId, Integer expectedInquiryVersion, String content, List<UUID> problemIds) { }
        String oldHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsBytes(new Legacy(request, 1, "추가 화면", List.of()))));
        assertThat(jdbc.queryForObject("SELECT request_hash FROM idempotency_key WHERE actor_member_id = ? AND idempotency_key = ?",
                String.class, owner, request.toString())).isEqualTo(oldHash);
        body.put("attachmentIds", List.of());
        mvc.perform(base.content(mapper.writeValueAsBytes(body))).andExpect(status().isOk());
        body.put("attachmentIds", null);
        mvc.perform(base.content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
    }

    @Test
    void 같은_이미지를_두_문의에_동시에_연결하면_하나만_성공한다() throws Exception {
        UUID id = attachment(owner, "READY", false);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> create(owner, a, createBody(a, List.of(id))).andReturn().getResponse().getStatus());
            var second = executor.submit(() -> create(owner, b, createBody(b, List.of(id))).andReturn().getResponse().getStatus());
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry WHERE requester_member_id = ?", Integer.class, owner)).isEqualTo(1);
        assertThat(state(id)).isEqualTo("BOUND");
    }

    @Test
    void 문의자는_연결된_이미지만_무결성_검사_후_조회한다() throws Exception {
        UUID id = attachment(owner, "READY", false);
        byte[] png = {1, 2, 3};
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
        jdbc.update("UPDATE image_asset SET content_sha256 = ? WHERE id = ?", digest, id);
        UUID request = UUID.randomUUID();
        String response = create(owner, request, createBody(request, List.of(id))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        String path = "/api/v2/inquiries/" + inquiry + "/image-attachments/" + id + "/content";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).with(jwt().jwt(token -> token.subject(other.toString())))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v2/inquiries/" + UUID.randomUUID() + "/image-attachments/" + id + "/content")
                .with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isNotFound());
        verify(store, never()).get(any());
        mvc.perform(get("/api/v2/inquiries/" + inquiry + "/messages")
                .with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].attachments[0].id").value(id.toString()))
                .andExpect(jsonPath("$.items[0].attachments[0].byteSize").value(3));
        when(store.get(id)).thenReturn(png, new byte[]{3, 2, 1});
        mvc.perform(get(path).with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isOk())
                .andExpect(content().bytes(png)).andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(get(path).with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isServiceUnavailable());
    }

    @Test
    void 저장소를_읽는_사이_문의_권한이_없어지면_이미지를_반환하지_않는다() throws Exception {
        UUID id = attachment(owner, "READY", false);
        byte[] png = {1, 2, 3};
        jdbc.update("UPDATE image_asset SET content_sha256 = ? WHERE id = ?",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png)), id);
        UUID request = UUID.randomUUID();
        String response = create(owner, request, createBody(request, List.of(id))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        when(store.get(id)).thenAnswer(invocation -> {
            jdbc.update("UPDATE inquiry SET deleted_at = now() WHERE id = ?", inquiry);
            return png;
        });
        mvc.perform(get("/api/v2/inquiries/" + inquiry + "/image-attachments/" + id + "/content")
                .with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isNotFound());
    }

    @Test
    void 내부_이미지_조회는_서비스_인증과_실행_참조_버전_무결성을_확인한다() throws Exception {
        UUID id = attachment(owner, "READY", false);
        byte[] png = {1, 2, 3};
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
        jdbc.update("UPDATE image_asset SET content_sha256 = ? WHERE id = ?", digest, id);
        UUID request = UUID.randomUUID();
        String response = create(owner, request, createBody(request, List.of(id))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        UUID run = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id = ?", UUID.class, inquiry);
        String snapshot = jdbc.queryForObject("SELECT input_snapshot::text FROM agent_run WHERE id = ?", String.class, run);
        assertThat(snapshot).contains(id.toString(), digest).doesNotContain("AQID", "analysisProblemIds");
        String path = "/internal/v2/runs/" + run + "/image-attachments/" + id + "?inquiryVersion=1";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).with(jwt().jwt(token -> token.subject(owner.toString())))).andExpect(status().isUnauthorized());
        String auth = "Bearer " + "A".repeat(43);
        mvc.perform(get("/internal/v2/runs/" + run + "/image-attachments/" + UUID.randomUUID() + "?inquiryVersion=1")
                .header("Authorization", auth)).andExpect(status().isNotFound());
        verify(store, never()).get(any());
        when(store.get(id)).thenReturn(png, new byte[]{3, 2, 1});
        mvc.perform(get(path).header("Authorization", auth)).andExpect(status().isOk()).andExpect(content().bytes(png))
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(get(path).header("Authorization", auth)).andExpect(status().isServiceUnavailable());
        jdbc.update("UPDATE message SET revision = 2 WHERE inquiry_id = ?", inquiry);
        mvc.perform(get(path).header("Authorization", auth)).andExpect(status().isNotFound());
    }

    @Test
    void 내부_이미지를_읽는_동안_문의_버전이_바뀌면_바이트를_반환하지_않는다() throws Exception {
        UUID id = attachment(owner, "READY", false);
        byte[] png = {1, 2, 3};
        jdbc.update("UPDATE image_asset SET content_sha256 = ? WHERE id = ?",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png)), id);
        UUID request = UUID.randomUUID();
        String response = create(owner, request, createBody(request, List.of(id))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(response).path("resource").path("id").asString());
        UUID run = jdbc.queryForObject("SELECT current_run_id FROM inquiry WHERE id = ?", UUID.class, inquiry);
        when(store.get(id)).thenAnswer(invocation -> {
            jdbc.update("UPDATE inquiry SET version = version + 1 WHERE id = ?", inquiry);
            return png;
        });
        mvc.perform(get("/internal/v2/runs/" + run + "/image-attachments/" + id + "?inquiryVersion=1")
                .header("Authorization", "Bearer " + "A".repeat(43))).andExpect(status().isConflict());
    }

    @Test
    void 정리_순회는_페이지를_이어가고_실패한_이미지를_다음_순회에서_다시_확인한다() throws Exception {
        UUID one = attachment(owner, "READY", true);
        UUID two = attachment(owner, "READY", true);
        UUID bound = attachment(owner, "READY", false);
        createWithImage(bound);
        UUID pending = attachment(owner, "PENDING", false);
        assertThat(expiry.expireBatch()).isEqualTo(2);
        List<UUID> ordered = jdbc.queryForList("SELECT id FROM inquiry_image_attachment_details WHERE id IN (?, ?) ORDER BY id", UUID.class, one, two);
        UUID first = ordered.get(0);
        UUID second = ordered.get(1);
        var nextPage = new ImageVersionCursor("chat-attachments/" + first, "version");
        when(store.deleteVersionPage(first, null)).thenReturn(new ImageObjectStore.VersionPage(1, nextPage),
                new ImageObjectStore.VersionPage(1, null));
        when(store.deleteVersionPage(first, nextPage)).thenReturn(new ImageObjectStore.VersionPage(1, null));
        when(store.deleteVersionPage(second, null)).thenThrow(new ImageStorageException())
                .thenReturn(new ImageObjectStore.VersionPage(0, null));

        var step = sweep.sweepNext(null);
        assertThat(step.next().current()).isEqualTo(first);
        assertThat(step.next().versions()).isEqualTo(nextPage);
        step = sweep.sweepNext(step.next());
        assertThat(step.next().after()).isEqualTo(first);
        step = sweep.sweepNext(step.next());
        assertThat(step.failed()).isTrue();
        assertThat(step.next().after()).isEqualTo(second);
        step = sweep.sweepNext(step.next());
        assertThat(step.cycleFinished()).isTrue();
        assertThat(step.next()).isNull();

        // 순회가 끝나면 처음부터 다시 확인하므로 늦게 도착한 버전도 다음 순회에 포함된다.
        step = sweep.sweepNext(null);
        assertThat(step.next().after()).isEqualTo(first);
        step = sweep.sweepNext(step.next());
        assertThat(step.failed()).isFalse();
        assertThat(step.next().after()).isEqualTo(second);
        assertThat(sweep.sweepNext(step.next()).cycleFinished()).isTrue();
        verify(store, times(2)).deleteVersionPage(first, null);
        verify(store, times(2)).deleteVersionPage(second, null);
        verify(store, never()).deleteVersionPage(bound, null);
        verify(store, never()).deleteVersionPage(pending, null);
    }

    @Test
    void S3_페이지_기준이_반복되면_무한_반복하지_않고_다음_순회에서_재시도한다() {
        UUID image = attachment(owner, "READY", true);
        assertThat(expiry.expireBatch()).isEqualTo(1);
        var marker = new ImageVersionCursor("chat-attachments/" + image, "version");
        when(store.deleteVersionPage(image, null)).thenReturn(new ImageObjectStore.VersionPage(0, marker));
        when(store.deleteVersionPage(image, marker)).thenReturn(new ImageObjectStore.VersionPage(0, marker));
        var first = sweep.sweepNext(null);
        var second = sweep.sweepNext(first.next());
        assertThat(second.failed()).isTrue();
        assertThat(second.next().after()).isEqualTo(image);
        assertThat(sweep.sweepNext(second.next()).cycleFinished()).isTrue();
        assertThat(sweep.sweepNext(null).next().current()).isEqualTo(image);
    }

    @Test
    void 확정된_정리_대상만_S3_버전_삭제를_요청한다() throws Exception {
        UUID expired = attachment(owner, "READY", true);
        UUID ready = attachment(owner, "READY", false);
        UUID pending = attachment(owner, "PENDING", false);
        UUID bound = attachment(owner, "READY", false);
        createWithImage(bound);
        for (UUID id : List.of(expired, ready, pending, bound, UUID.randomUUID())) {
            assertThatThrownBy(() -> cleanup.deleteVersionPage(id, null)).isInstanceOf(IllegalStateException.class);
        }
        verifyNoInteractions(store);
        assertThat(expiry.expireBatch()).isEqualTo(1);
        var result = new ImageObjectStore.VersionPage(1, null);
        when(store.deleteVersionPage(expired, null)).thenReturn(result);
        assertThat(cleanup.deleteVersionPage(expired, null)).isEqualTo(result);
        verify(store).deleteVersionPage(expired, null);
        assertThat(state(bound)).isEqualTo("BOUND");
    }

    @Test
    void 만료된_미결합_이미지만_정리_대상으로_확정하고_롤백_후_재시도한다() throws Exception {
        UUID expired = attachment(owner, "READY", true);
        UUID ready = attachment(owner, "READY", false);
        UUID pending = attachment(owner, "PENDING", false);
        UUID bound = attachment(owner, "READY", false);
        createWithImage(bound);

        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            assertThat(expiry.expireBatch()).isEqualTo(1);
            tx.setRollbackOnly();
        });
        assertThat(state(expired)).isEqualTo("READY");
        assertThat(expiry.expireBatch()).isEqualTo(1);
        assertThat(expiry.expireBatch()).isZero();
        assertThat(state(expired)).isEqualTo("EXPIRED");
        assertThat(state(ready)).isEqualTo("READY");
        assertThat(state(pending)).isEqualTo("PENDING");
        assertThat(state(bound)).isEqualTo("BOUND");
        assertThat(jdbc.queryForObject("SELECT expires_at IS NULL FROM inquiry_image_attachment_details WHERE id=?", Boolean.class, expired)).isTrue();
        verifyNoInteractions(store);
    }

    @Test
    void 메시지_결합이_먼저_잠근_이미지는_만료_정리가_건너뛴다() throws Exception {
        UUID image = attachment(owner, "READY", false);
        UUID request = UUID.randomUUID();
        String receipt = create(owner, request, createBody(request, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        UUID message = jdbc.queryForObject("SELECT id FROM message WHERE inquiry_id=? AND sender_type='USER'", UUID.class, inquiry);
        jdbc.update("UPDATE image_asset SET expires_at=clock_timestamp()+interval '3 seconds' WHERE id=?", image);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var task = pool.submit(() -> new TransactionTemplate(transactions)
                    .executeWithoutResult(tx -> {
                        binding.bind(owner, message, List.of(image));
                        locked.countDown();
                        try {
                            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("결합 거래 대기 시간 초과");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    }));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT expires_at <= clock_timestamp() FROM inquiry_image_attachment_details WHERE id=?", Boolean.class, image))
                        && System.nanoTime() < deadline) Thread.sleep(50);
                assertThat(jdbc.queryForObject("SELECT expires_at <= clock_timestamp() FROM inquiry_image_attachment_details WHERE id=?",
                        Boolean.class, image)).isTrue();
                assertThat(expiry.expireBatch()).isZero();
            } finally {
                release.countDown();
            }
            task.get(10, TimeUnit.SECONDS);
        }
        assertThat(expiry.expireBatch()).isZero();
        assertThat(state(image)).isEqualTo("BOUND");
        assertThat(jdbc.queryForObject("SELECT message_id FROM inquiry_image_attachment_details WHERE id=?", UUID.class, image)).isEqualTo(message);
        verifyNoInteractions(store);
    }

    @Test
    void 정리가_먼저_잠근_이미지는_커밋_후_메시지에_결합되지_않는다() throws Exception {
        UUID image = attachment(owner, "READY", true);
        UUID request = UUID.randomUUID();
        String receipt = create(owner, request, createBody(request, null)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID inquiry = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        UUID message = jdbc.queryForObject("SELECT id FROM message WHERE inquiry_id=? AND sender_type='USER'", UUID.class, inquiry);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var cleanup = pool.submit(() -> new TransactionTemplate(transactions)
                    .executeWithoutResult(tx -> {
                        assertThat(expiry.expireBatch()).isEqualTo(1);
                        locked.countDown();
                        try {
                            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("정리 거래 대기 시간 초과");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    }));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                CountDownLatch bindingStarted = new CountDownLatch(1);
                var bind = pool.submit(() -> {
                    bindingStarted.countDown();
                    try {
                        new TransactionTemplate(transactions)
                                .executeWithoutResult(tx -> binding.bind(owner, message, List.of(image)));
                        return null;
                    } catch (BusinessException e) {
                        return e.errorCode();
                    }
                });
                assertThat(bindingStarted.await(5, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                assertThat(bind.get(10, TimeUnit.SECONDS)).isEqualTo(ErrorCode.INVALID_STATE);
                cleanup.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertThat(state(image)).isEqualTo("EXPIRED");
        verifyNoInteractions(store);
    }

    private UUID attachment(UUID actor, String state, boolean expired) {
        UUID operation = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO idempotency_key (actor_member_id, contract_version, http_method, request_path,
                  idempotency_key, request_hash, operation_id, operation_state, expires_at)
                VALUES (?, 'hops-system-1', 'POST', '/api/v2/image-attachments', ?, ?, ?, 'PENDING', now() + interval '1 day')
                """, actor, UUID.randomUUID().toString(), "a".repeat(64), operation);
        jdbc.update("""
                INSERT INTO image_asset (id, owner_member_id, operation_id, input_sha256, content_sha256,
                   byte_size, image_status, expires_at, purpose)
                VALUES (?, ?, ?, ?, ?, 3, ?, CASE WHEN ? = 'PENDING' THEN NULL
                    WHEN ? THEN clock_timestamp() - interval '1 day' ELSE clock_timestamp() + interval '1 day' END, 'INQUIRY_ATTACHMENT')
                """, id, actor, operation, "a".repeat(64), "b".repeat(64), state, state, expired);
        // 결합/버전 검사 전용 합성 첨부다. 실제 가림 경계는 독립 guard 검사에서 검증한다.
        jdbc.update("INSERT INTO inquiry_image_attachment (id) VALUES (?)", id);
        jdbc.update("UPDATE image_asset SET processing_version = ? WHERE id = ?", ImagePrivacyProtector.VERSION, id);
        return id;
    }

    private String state(UUID id) {
        return jdbc.queryForObject("SELECT attachment_status FROM inquiry_image_attachment_details WHERE id = ?", String.class, id);
    }

    private Map<String, Object> createBody(UUID request, List<UUID> ids) {
        Map<String, Object> body = new HashMap<>();
        body.put("requestId", request);
        body.put("content", "화면 오류");
        body.put("reportedSystemId", null);
        if (ids != null) body.put("attachmentIds", ids);
        return body;
    }

    private ResultActions create(UUID actor, UUID request, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/v2/inquiries").with(jwt().jwt(token -> token.subject(actor.toString())))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", request).content(mapper.writeValueAsBytes(body)));
    }

    private ResultActions send(UUID actor, UUID inquiry, UUID request, List<UUID> ids) throws Exception {
        return mvc.perform(post("/api/v2/inquiries/" + inquiry + "/messages")
                .with(jwt().jwt(token -> token.subject(actor.toString())))
                .contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", request)
                .content(mapper.writeValueAsBytes(Map.of("requestId", request, "expectedInquiryVersion", 1,
                        "content", "추가 화면", "problemIds", List.of(), "attachmentIds", ids))));
    }
}
