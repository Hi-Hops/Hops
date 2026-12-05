package com.hihops.hops.inquiry.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import com.hihops.hops.agent.internal.ImagePublicationBoundary;
import com.hihops.hops.image.service.port.ImageObjectStore;
import com.hihops.hops.image.service.port.OcrEngine;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;
import com.hihops.hops.inquiry.support.InquiryImageFixtures;
import com.hihops.hops.realtime.dto.TicketChangedEvent;
import com.hihops.hops.ticket.controller.TicketCommandFixture;

import software.amazon.awssdk.services.s3.S3Client;

@SpringBootTest(properties = {"hops.agent.dispatch-enabled=false", "hops.image-attachments.enabled=true",
        "hops.image-attachments.bucket=test-private", "hops.image-attachments.message-link-enabled=true"})
@RecordApplicationEvents
class StaffImageControllerTest extends TicketCommandFixture {
    @MockitoBean S3Client s3;
    @MockitoBean ImageObjectStore storage;
    @MockitoBean OcrEngine ocr;
    @Autowired ApplicationEvents events;
    private final UUID source = UUID.randomUUID();
    private final UUID image = UUID.randomUUID();
    private final UUID uploadOperation = UUID.randomUUID();
    private final byte[] bytes = {1, 2, 3, 4};

    @BeforeEach
    void imageFixture() throws Exception {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        jdbc.update("INSERT INTO message(id,inquiry_id,sequence_no,sender_type,content,message_status) "
                + "VALUES (?,?,2,'USER','오류 화면 설명','COMPLETED')", source, inquiry);
        jdbc.update("INSERT INTO idempotency_key (actor_member_id, contract_version, http_method, request_path, idempotency_key, request_hash, operation_id, operation_state, expires_at) "
                + "VALUES (?, 'test', 'POST', '/upload', ?, ?, ?, 'SUCCEEDED', now() + interval '1 day')",
                requester, uploadOperation.toString(), "a".repeat(64), uploadOperation);
        InquiryImageFixtures.bound(jdbc, image, requester, uploadOperation, "a".repeat(64), digest, 4, source);
        // 이 검사는 권한 경계이며 실제 OCR은 별도 guard 검사에서 수행한다.
        jdbc.update("UPDATE image_asset SET processing_version = ? WHERE id = ?", ImagePrivacyProtector.VERSION, image);
    }

    @AfterEach
    void imageCleanup() {
        jdbc.update("DELETE FROM image_observation_response WHERE observation_id IN (SELECT id FROM image_observation WHERE inquiry_id=?)", inquiry);
        jdbc.update("DELETE FROM image_observation WHERE inquiry_id=?", inquiry);
        jdbc.update("DELETE FROM image_attachment_problem_link WHERE attachment_id=?", image);
        jdbc.update("DELETE FROM image_attachment_problem_link_history WHERE attachment_id=?", image);
        jdbc.update("DELETE FROM image_asset WHERE owner_member_id=?", requester);
    }

    private void share(UUID problemId) throws Exception {
        UUID request = UUID.randomUUID();
        var payload = mapper.valueToTree(Map.of("requestId", request, "expectedInquiryVersion", 1,
                "expectedLinkRevision", 0, "problemIds", List.of(problemId), "confirmImageDisclosure", true));
        mvc.perform(command(requester, "/inquiries/" + inquiry + "/image-attachments/" + image + "/problem-links", payload))
                .andExpect(status().isOk());
    }

    private void relateTo(UUID problemId) {
        jdbc.update("UPDATE message SET payload=?::jsonb WHERE id=?", mapper.writeValueAsString(Map.of(
                "problemLinks", List.of(Map.of("problemId", problemId, "revision", 1, "spans", List.of())))), source);
    }

    @Test
    void 업로드_가림과_메시지_결합을_거친_바이트만_담당자에게_자동_제공한다() throws Exception {
        BufferedImage original = new BufferedImage(200, 80, BufferedImage.TYPE_INT_RGB);
        var graphics = original.createGraphics();
        graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, 200, 80);
        graphics.setColor(Color.BLACK); graphics.setFont(new Font("Dialog", Font.PLAIN, 12));
        graphics.drawString("staff-test@example.test", 10, 25); graphics.dispose();
        var output = new ByteArrayOutputStream();
        ImageIO.write(original, "png", output);
        byte[] raw = output.toByteArray();
        String tsv = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
                + "5\t1\t1\t1\t1\t1\t10\t8\t180\t24\t90\tstaff-test@example.test\n";
        when(ocr.read(any())).thenReturn(tsv.getBytes(StandardCharsets.UTF_8));
        Map<UUID, byte[]> saved = new HashMap<>();
        when(storage.putOrVerify(any(), any())).thenAnswer(call -> {
            saved.put(call.getArgument(0), call.getArgument(1));
            return ImageObjectStore.SaveResult.STORED;
        });
        when(storage.get(any())).thenAnswer(call -> saved.get(call.getArgument(0)));
        UUID upload = UUID.randomUUID();
        var uploadBody = mapper.valueToTree(Map.of("requestId", upload, "mediaType", "image/png",
                "dataBase64", Base64.getEncoder().encodeToString(raw)));
        var receipt = mvc.perform(command(requester, "/image-attachments", uploadBody)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID uploaded = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        UUID send = UUID.randomUUID();
        var messageBody = mapper.valueToTree(Map.of("requestId", send, "expectedInquiryVersion", 1,
                "content", "추가 오류 화면", "problemIds", List.of(problem), "attachmentIds", List.of(uploaded)));
        mvc.perform(command(requester, "/inquiries/" + inquiry + "/messages", messageBody)).andExpect(status().isOk());
        byte[] masked = mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, uploaded)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", containsString("no-store")))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(masked).isEqualTo(saved.get(uploaded)).isNotEqualTo(raw);
        BufferedImage rendered = ImageIO.read(new ByteArrayInputStream(masked));
        assertThat(rendered.getRGB(10, 8)).isEqualTo(Color.BLACK.getRGB());
        assertThat(rendered.getRGB(195, 65)).isEqualTo(Color.WHITE.getRGB());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, uploaded)).isZero();
    }

    @Test
    void 별도_공개_선택_없이_현재_문제에_연결된_가림_이미지를_담당자에게_제공한다() throws Exception {
        relateTo(problem);
        when(storage.get(image)).thenReturn(bytes);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(image.toString()))
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isOk()).andExpect(content().bytes(bytes));
        for (UUID actor : List.of(other, requester, admin)) {
            mvc.perform(as(actor, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                    .andExpect(status().isNotFound());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, image)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-guard", "old-policy", "upload-pending", "upload-actor", "unbound",
            "message-revision", "message-deleted", "message-failed", "owner-deleted", "inquiry-deleted", "problem-deleted"})
    void 자동_제공도_현재_보호_증명과_소유자와_출처가_유효해야_한다(String change) throws Exception {
        relateTo(problem);
        switch (change) {
            case "no-guard" -> jdbc.update("UPDATE image_asset SET processing_version=NULL WHERE id=?", image);
            case "old-policy" -> jdbc.update("UPDATE image_asset SET processing_version='legacy' WHERE id=?", image);
            case "upload-pending" -> jdbc.update("UPDATE idempotency_key SET operation_state='PENDING' WHERE operation_id=?", uploadOperation);
            case "upload-actor" -> jdbc.update("UPDATE idempotency_key SET actor_member_id=? WHERE operation_id=?", other, uploadOperation);
            case "unbound" -> jdbc.update("UPDATE image_asset SET image_status='READY', expires_at=now()+interval '1 day' WHERE id=?", image);
            case "message-revision" -> jdbc.update("UPDATE message SET revision=2 WHERE id=?", source);
            case "message-deleted" -> jdbc.update("UPDATE message SET deleted_at=now() WHERE id=?", source);
            case "message-failed" -> jdbc.update("UPDATE message SET message_status='FAILED' WHERE id=?", source);
            case "owner-deleted" -> jdbc.update("UPDATE member SET deleted_at=now() WHERE id=?", requester);
            case "inquiry-deleted" -> jdbc.update("UPDATE inquiry SET deleted_at=now() WHERE id=?", inquiry);
            case "problem-deleted" -> jdbc.update("UPDATE inquiry_problem SET deleted_at=now() WHERE id=?", problem);
            default -> throw new IllegalArgumentException(change);
        }
        var list = mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)));
        if (change.equals("inquiry-deleted") || change.equals("problem-deleted")) list.andExpect(status().isNotFound());
        else list.andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
        verify(storage, never()).get(image);
    }

    @Test
    void 여러_문제로_연결된_메시지는_대상을_추정해_이미지를_노출하지_않는다() throws Exception {
        UUID second = UUID.randomUUID();
        jdbc.update("INSERT INTO inquiry_problem(id,inquiry_id,problem_no,title,problem_status) VALUES (?,?,2,'다른 문제','CLARIFYING')", second, inquiry);
        jdbc.update("UPDATE message SET payload=?::jsonb WHERE id=?", mapper.writeValueAsString(Map.of("problemLinks", List.of(
                Map.of("problemId", problem, "revision", 1), Map.of("problemId", second, "revision", 1)))), source);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        verify(storage, never()).get(image);
    }

    @Test
    void 저장_관찰의_단일_문제_관계는_자동_제공에만_쓰고_확인_사실로_승격하지_않는다() throws Exception {
        relateTo(problem);
        UUID answerId = UUID.randomUUID();
        UUID observation = UUID.randomUUID();
        jdbc.update("INSERT INTO message(id,inquiry_id,sequence_no,sender_type,content,message_status,payload) "
                + "VALUES (?,?,3,'AI','화면 관찰','COMPLETED',jsonb_build_object('answerRunId',?::text))", answerId, inquiry, analysis);
        jdbc.update("INSERT INTO image_observation (id,inquiry_id,run_id,observation_ref,attachment_id,source_message_id,source_revision,problem_id,answer_message_id,observation_text) "
                + "VALUES (?,?,?,?,?,?,1,?,?,'화면 관찰')", observation, inquiry, analysis, observation.toString(), image, source, problem, answerId);
        when(storage.get(image)).thenReturn(bytes);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isOk());
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.standardRequest.confirmedFacts.length()").value(0));
        // 개별 이미지 증명이 깨진 뒤 메시지의 넓은 관계로 우회하지 않는다.
        jdbc.update("UPDATE message SET payload='{}'::jsonb WHERE id=?", answerId);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 자동_연결이_있어도_과거의_명시적_공개_철회를_덮어쓰지_않는다() throws Exception {
        relateTo(problem);
        share(problem);
        UUID request = UUID.randomUUID();
        var payload = mapper.valueToTree(Map.of("requestId", request, "expectedInquiryVersion", 2,
                "expectedLinkRevision", 1, "problemIds", List.of(), "confirmImageDisclosure", true));
        mvc.perform(command(requester, "/inquiries/" + inquiry + "/image-attachments/" + image + "/problem-links", payload))
                .andExpect(status().isOk());
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void 읽는_중_문제_관계가_바뀌거나_같은_관계로_되돌아와도_이전_권한으로_반환하지_않는다() throws Exception {
        relateTo(problem);
        when(storage.get(image)).thenAnswer(call -> {
            jdbc.update("UPDATE inquiry SET version=version+1 WHERE id=?", inquiry);
            relateTo(problem);
            return bytes;
        });
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 가림_증명이_없는_기존_첨부는_공개하지_않는다() throws Exception {
        share(problem);
        jdbc.update("UPDATE image_asset SET processing_version = NULL WHERE id = ?", image);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
        verify(storage, never()).get(image);
    }

    @Test
    void 문의자가_공개한_이미지만_현재_담당자에게_목록과_내용을_반환한다() throws Exception {
        when(storage.get(image)).thenReturn(bytes);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
        verify(storage, never()).get(image);

        share(problem);
        assertThat(events.stream(TicketChangedEvent.class).anyMatch(event -> event.ticketId().equals(ticket)
                && event.systemIds().contains(system))).isTrue();
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$[0].id").value(image.toString()));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isOk()).andExpect(content().bytes(bytes))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        mvc.perform(as(other, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 이미지_원본_공개와_업무_본문_재투영을_분리하고_처리는_유지한다() throws Exception {
        share(problem);
        jdbc.update("UPDATE agent_run SET input_snapshot=?::jsonb WHERE id=?",
                "{\"messages\":[{\"imageAttachments\":[{\"attachmentId\":\"" + image + "\"}]}]}", analysis);
        when(storage.get(image)).thenReturn(bytes);

        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(image.toString()));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isOk()).andExpect(content().bytes(bytes));
        mvc.perform(as(other, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}", ticket))).andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value(ImagePublicationBoundary.EMPTY_SUMMARY))
                .andExpect(jsonPath("$.standardRequest.confirmedFacts.length()").value(0));
        mvc.perform(command(staff, "/tickets/" + ticket + "/work-records", work("PROGRESS")))
                .andExpect(status().isOk());

        jdbc.update("DELETE FROM image_attachment_problem_link WHERE attachment_id=?", image);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 담당자_변경과_메시지_정정은_이전_접근을_차단한다() throws Exception {
        when(storage.get(image)).thenReturn(bytes);
        share(problem);
        jdbc.update("UPDATE it_system SET primary_owner_member_id=? WHERE id=?", other, system);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
        mvc.perform(as(other, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isOk());
        jdbc.update("UPDATE message SET revision=2 WHERE id=?", source);
        mvc.perform(as(other, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 저장소를_읽는_동안_공개가_철회되면_바이트를_반환하지_않는다() throws Exception {
        share(problem);
        when(storage.get(image)).thenAnswer(invocation -> {
            jdbc.update("DELETE FROM image_attachment_problem_link WHERE attachment_id=?", image);
            return bytes;
        });
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 읽는_동안_같은_문제로_다시_공개돼도_이전_권한을_재사용하지_않는다() throws Exception {
        share(problem);
        when(storage.get(image)).thenAnswer(invocation -> {
            UUID request = UUID.randomUUID();
            var payload = mapper.valueToTree(Map.of("requestId", request, "expectedInquiryVersion", 2,
                    "expectedLinkRevision", 1, "problemIds", List.of(problem), "confirmImageDisclosure", true));
            mvc.perform(command(requester, "/inquiries/" + inquiry + "/image-attachments/" + image + "/problem-links", payload))
                    .andExpect(status().isOk());
            return bytes;
        });
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 저장소를_읽는_동안_담당자가_바뀌면_이전_담당자에게_바이트를_반환하지_않는다() throws Exception {
        share(problem);
        when(storage.get(image)).thenAnswer(invocation -> {
            jdbc.update("UPDATE it_system SET primary_owner_member_id=? WHERE id=?", other, system);
            return bytes;
        });
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("AUTH_CONTEXT_CHANGED"));
    }

    @Test
    void 확인_이력과_현재_연결이_어긋나면_이미지를_숨긴다() throws Exception {
        share(problem);
        jdbc.update("UPDATE image_attachment_problem_link_history SET problem_ids='[]'::jsonb WHERE attachment_id=?", image);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
    }

    @Test
    void 저장_바이트의_무결성이_다르면_이미지를_반환하지_않는다() throws Exception {
        share(problem);
        when(storage.get(image)).thenReturn(new byte[] {4, 3, 2, 1});
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void 다른_문제에만_공개된_이미지는_현재_티켓에_노출하지_않는다() throws Exception {
        UUID otherProblem = UUID.randomUUID();
        jdbc.update("INSERT INTO inquiry_problem(id,inquiry_id,problem_no,title,problem_status) VALUES (?,?,2,'다른 문제','CLARIFYING')", otherProblem, inquiry);
        share(otherProblem);
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments", ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(as(staff, get("/api/v2/tickets/{ticket}/image-attachments/{image}/content", ticket, image)))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_attachment_problem_link WHERE attachment_id=?", Integer.class, image)).isEqualTo(1);
    }
}
