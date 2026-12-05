package com.hihops.hops.inquiry.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import com.hihops.hops.agent.repository.ImageRunReferenceRepository;
import com.hihops.hops.agent.repository.RunImageRepository;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;
import com.hihops.hops.inquiry.service.ImageAnalysisTargets;
import com.hihops.hops.inquiry.support.InquiryImageFixtures;

/** 실제 PostgreSQL에서 공통 SQL의 정상·잘못된 이력·접근 회수 결과를 확인한다. */
@SpringBootTest
@ActiveProfiles({"db", "test"})
@Transactional
class ImageQueryRepositoryTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired StaffImageRepository staffImages;
    @Autowired ImageAttachmentQueryRepository metadata;
    @Autowired ImageRunReferenceRepository runImages;
    @Autowired ImageAnalysisTargetRepository targets;
    @Autowired ImageAnalysisTargets analysisTargets;
    @Autowired RunImageRepository contentImages;
    @Autowired ImageStorageGrantRepository grants;

    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final UUID inquiry = UUID.randomUUID();
    private final UUID message = UUID.randomUUID();
    private final UUID image = UUID.randomUUID();
    private final UUID problem = UUID.randomUUID();
    private final UUID secondProblem = UUID.randomUUID();
    private final UUID operation = UUID.randomUUID();

    @BeforeEach
    void setup() {
        jdbc.update("INSERT INTO department (id, code, name) VALUES (?, ?, 'SQL 검증')",
                department, department.toString().substring(0, 8));
        for (UUID member : List.of(owner, other)) {
            jdbc.update("""
                    INSERT INTO member (id, login_id, employee_no, password_hash, name, department_id)
                    VALUES (?, ?, ?, 'fixture', '테스트', ?)
                    """, member, member.toString(), member.toString(), department);
        }
        jdbc.update("""
                INSERT INTO inquiry (id, inquiry_number, requester_member_id, title, inquiry_status)
                VALUES (?, ?, ?, 'SQL 검증', 'IN_PROGRESS')
                """, inquiry, inquiry.toString().substring(0, 8), owner);
        jdbc.update("""
                INSERT INTO message (id, inquiry_id, sequence_no, sender_type, content, message_status)
                VALUES (?, ?, 1, 'USER', '화면 문의', 'COMPLETED')
                """, message, inquiry);
        int number = 0;
        for (UUID id : List.of(problem, secondProblem)) {
            jdbc.update("""
                    INSERT INTO inquiry_problem (id, inquiry_id, problem_no, title, problem_status)
                    VALUES (?, ?, ?, '문제', 'CLARIFYING')
                    """, id, inquiry, ++number);
        }
        jdbc.update("""
                INSERT INTO idempotency_key (actor_member_id, contract_version, http_method, request_path,
                    idempotency_key, request_hash, operation_id, operation_state, expires_at)
                VALUES (?, 'test', 'POST', '/test', ?, ?, ?, 'SUCCEEDED', now() + interval '1 day')
                """, owner, operation.toString(), "a".repeat(64), operation);
        InquiryImageFixtures.bound(jdbc, image, owner, operation, "a".repeat(64), "b".repeat(64), 4, message);
        jdbc.update("UPDATE image_asset SET processing_version = ? WHERE id = ?", ImagePrivacyProtector.VERSION, image);
        jdbc.update("UPDATE inquiry_image_attachment SET link_revision = 1, analysis_revision = 1 WHERE id = ?", image);
        jdbc.update("""
                INSERT INTO image_attachment_problem_link_history
                    (id, attachment_id, link_revision, actor_member_id, operation_id,
                     source_message_revision, reason, problem_ids)
                VALUES (?, ?, 1, ?, ?, 1, 'USER_CONFIRMED', jsonb_build_array(?::text))
                """, UUID.randomUUID(), image, owner, operation, problem);
        jdbc.update("""
                INSERT INTO image_attachment_problem_link (attachment_id, problem_id, link_revision, source_message_revision)
                VALUES (?, ?, 1, 1)
                """, image, problem);
        jdbc.update("""
                INSERT INTO image_attachment_analysis_history
                    (id, attachment_id, analysis_revision, actor_member_id, operation_id,
                     source_message_revision, reason, problem_ids)
                VALUES (?, ?, 1, ?, ?, 1, 'USER_SELECTED', jsonb_build_array(?::text))
                """, UUID.randomUUID(), image, owner, operation, problem);
        jdbc.update("""
                INSERT INTO image_attachment_analysis_target (attachment_id, problem_id, analysis_revision, source_message_revision)
                VALUES (?, ?, 1, 1)
                """, image, problem);
    }

    @Test
    void 유효한_공유와_분석_선택은_각_조회에서_같은_대상을_반환한다() {
        assertThat(staffImages.list(inquiry, problem)).extracting(StaffImageRepository.LinkedRef::id).containsExactly(image);
        assertThat(staffImages.readable(inquiry, problem, image)).isPresent();
        assertThat(staffImages.list(inquiry, secondProblem)).isEmpty();
        assertThat(metadata.findOwned(owner, image).problemIds()).containsExactly(problem);
        assertThat(metadata.findOwned(owner, image).analysisProblemIds()).containsExactly(problem);
        assertThat(runImages.selectedTargets(owner, List.of(image))).allMatch(row -> row.valid());
        assertThat(runImages.selectedTargets(other, List.of(image))).hasSize(1).allMatch(row -> !row.valid());
        assertThat(targets.targets(image)).hasSize(1).allMatch(row -> row.valid());
        assertThat(analysisTargets.requireSingle(owner, inquiry, image, 1).problemId()).isEqualTo(problem);
    }

    private void automatic(boolean keepTargets) {
        jdbc.update("DELETE FROM image_attachment_problem_link WHERE attachment_id=?", image);
        jdbc.update("DELETE FROM image_attachment_problem_link_history WHERE attachment_id=?", image);
        jdbc.update("UPDATE inquiry_image_attachment SET link_revision=0 WHERE id=?", image);
        if (!keepTargets) {
            jdbc.update("DELETE FROM image_attachment_analysis_target WHERE attachment_id=?", image);
            jdbc.update("DELETE FROM image_attachment_analysis_history WHERE attachment_id=?", image);
            jdbc.update("UPDATE inquiry_image_attachment SET analysis_revision=0 WHERE id=?", image);
        }
        jdbc.update("UPDATE message SET payload=jsonb_build_object('problemLinks',jsonb_build_array("
                + "jsonb_build_object('problemId',?::text,'revision',1))) WHERE id=?", problem, message);
    }

    @Test
    void 허용_버전을_확장해도_이전_이미지가_유지되고_AI와_발급_담당자가_같은_판정을_쓴다() {
        assertThat(jdbc.queryForObject("SELECT hops_image_guard_accepted(NULL)", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT hops_image_guard_accepted('unknown')", Boolean.class)).isFalse();
        assertThat(staffImages.list(inquiry, problem)).hasSize(1);
        assertThat(grants.find(image).orElseThrow().guardAccepted()).isTrue();
        assertThat(contentImages.readable(image, owner, message, inquiry, 1, "b".repeat(64))).isPresent();

        jdbc.update("UPDATE image_asset SET processing_version='synthetic-v2' WHERE id=?", image);
        assertThat(staffImages.list(inquiry, problem)).isEmpty();
        assertThat(grants.find(image).orElseThrow().guardAccepted()).isFalse();
        assertThat(contentImages.readable(image, owner, message, inquiry, 1, "b".repeat(64))).isEmpty();

        // 이 테스트 거래 안에서만 검증용 새 버전을 허용한다. 종료 시 DDL도 롤백한다.
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION hops_image_guard_accepted(guard_version TEXT)
                RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
                    SELECT COALESCE(guard_version = ANY(ARRAY['tesseract-local-v1','synthetic-v2']::TEXT[]), FALSE);
                $$
                """);
        assertThat(jdbc.queryForObject("SELECT hops_image_guard_accepted('tesseract-local-v1')", Boolean.class)).isTrue();
        assertThat(staffImages.list(inquiry, problem)).hasSize(1);
        assertThat(grants.find(image).orElseThrow().guardAccepted()).isTrue();
        assertThat(contentImages.readable(image, owner, message, inquiry, 1, "b".repeat(64))).isPresent();
    }

    @Test
    void 명시적_공개_없이_현재_차수의_단일_메시지_관계로_가림_이미지를_제공한다() {
        automatic(false);
        assertThat(staffImages.list(inquiry, problem)).extracting(StaffImageRepository.LinkedRef::id).containsExactly(image);
        assertThat(staffImages.readable(inquiry, secondProblem, image)).isEmpty();
        jdbc.update("UPDATE message SET revision=2 WHERE id=?", message);
        assertThat(staffImages.readable(inquiry, problem, image)).isEmpty();
        jdbc.update("UPDATE message SET payload=jsonb_build_object('problemLinks',jsonb_build_array("
                + "jsonb_build_object('problemId',?::text,'revision',2))) WHERE id=?", problem, message);
        jdbc.update("UPDATE inquiry_image_attachment SET link_revision=1, analysis_revision=1 WHERE id=?", image);
        assertThat(staffImages.readable(inquiry, problem, image)).isPresent();
    }

    @Test
    void 이미지에_지정한_분석_대상은_메시지의_다른_문제보다_우선하며_증명을_검사한다() {
        automatic(true);
        jdbc.update("UPDATE message SET payload=jsonb_build_object('problemLinks',jsonb_build_array("
                + "jsonb_build_object('problemId',?::text,'revision',1))) WHERE id=?", secondProblem, message);
        assertThat(staffImages.readable(inquiry, problem, image)).isPresent();
        assertThat(staffImages.readable(inquiry, secondProblem, image)).isEmpty();
        jdbc.update("UPDATE image_attachment_analysis_history SET actor_member_id=? WHERE attachment_id=?", other, image);
        assertThat(staffImages.readable(inquiry, problem, image)).isEmpty();
        assertThat(staffImages.readable(inquiry, secondProblem, image)).isEmpty();
    }

    @Test
    void 자동_제공도_원_소유자의_소속이_삭제되면_차단한다() {
        automatic(false);
        jdbc.update("UPDATE department SET deleted_at=now() WHERE id=?", department);
        assertThat(staffImages.list(inquiry, problem)).isEmpty();
    }

    @Test
    void 차수가_없는_과거_관계나_다른_문의의_문제를_자동_제공에_재사용하지_않는다() {
        automatic(false);
        jdbc.update("UPDATE message SET payload=jsonb_build_object('problemLinks',jsonb_build_array("
                + "jsonb_build_object('problemId',?::text))) WHERE id=?", problem, message);
        assertThat(staffImages.readable(inquiry, problem, image)).isEmpty();
        jdbc.update("UPDATE message SET payload=jsonb_build_object('problemLinks',jsonb_build_array("
                + "jsonb_build_object('problemId',?::text,'revision',1))) WHERE id=?", UUID.randomUUID(), message);
        assertThat(staffImages.readable(inquiry, problem, image)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"message-revision", "message-deleted", "inquiry-deleted", "problem-deleted",
            "owner-deleted", "department-deleted", "link-revision", "history-revision", "history-actor",
            "history-problems", "operation-pending", "operation-actor", "guard-missing"})
    void 공유_증명이_유효하지_않으면_목록과_내용과_메타데이터에서_숨긴다(String change) {
        // 분석 선택 오류가 공유 목록 검증을 먼저 중단하지 않도록 두 관계를 분리한다.
        jdbc.update("DELETE FROM image_attachment_analysis_target WHERE attachment_id = ?", image);
        switch (change) {
            case "link-revision" -> jdbc.update("UPDATE inquiry_image_attachment SET link_revision = 2 WHERE id = ?", image);
            case "history-revision" -> jdbc.update("UPDATE image_attachment_problem_link_history SET source_message_revision = 2 WHERE attachment_id = ?", image);
            case "history-actor" -> jdbc.update("UPDATE image_attachment_problem_link_history SET actor_member_id = ? WHERE attachment_id = ?", other, image);
            case "history-problems" -> jdbc.update("UPDATE image_attachment_problem_link_history SET problem_ids = '[]'::jsonb WHERE attachment_id = ?", image);
            case "guard-missing" -> jdbc.update("UPDATE image_asset SET processing_version = NULL WHERE id = ?", image);
            default -> changeSource(change);
        }
        assertThat(staffImages.list(inquiry, problem)).isEmpty();
        assertThat(staffImages.readable(inquiry, problem, image)).isEmpty();
        assertThat(metadata.findOwned(owner, image).problemIds()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"message-revision", "message-deleted", "inquiry-deleted", "problem-deleted",
            "analysis-revision", "history-revision", "history-actor", "history-empty", "history-extra",
            "history-other-problem", "operation-pending", "operation-actor"})
    void 잘못된_분석_선택은_누락시키지_않고_조회와_실행에서_거부한다(String change) {
        switch (change) {
            case "analysis-revision" -> jdbc.update("UPDATE inquiry_image_attachment SET analysis_revision = 2 WHERE id = ?", image);
            case "history-revision" -> jdbc.update("UPDATE image_attachment_analysis_history SET source_message_revision = 2 WHERE attachment_id = ?", image);
            case "history-actor" -> jdbc.update("UPDATE image_attachment_analysis_history SET actor_member_id = ? WHERE attachment_id = ?", other, image);
            case "history-empty" -> jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids = '[]'::jsonb WHERE attachment_id = ?", image);
            case "history-extra" -> jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids = jsonb_build_array(?::text, ?::text) WHERE attachment_id = ?", problem, secondProblem, image);
            case "history-other-problem" -> jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids = jsonb_build_array(?::text) WHERE attachment_id = ?", secondProblem, image);
            default -> changeSource(change);
        }
        assertThat(runImages.selectedTargets(owner, List.of(image))).hasSize(1).allMatch(row -> !row.valid());
        assertThatThrownBy(() -> metadata.findOwned(owner, image))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> analysisTargets.requireSingle(owner, inquiry, image,
                "analysis-revision".equals(change) ? 2 : 1)).isInstanceOf(BusinessException.class);
    }

    @Test
    void 복수_분석_대상은_조회와_실행에서_보존하지만_단일_재분석은_거부한다() {
        jdbc.update("UPDATE image_attachment_analysis_history SET problem_ids = jsonb_build_array(?::text, ?::text) WHERE attachment_id = ?",
                problem, secondProblem, image);
        jdbc.update("INSERT INTO image_attachment_analysis_target (attachment_id, problem_id, analysis_revision, source_message_revision) VALUES (?, ?, 1, 1)",
                image, secondProblem);
        assertThat(metadata.findOwned(owner, image).analysisProblemIds()).containsExactlyInAnyOrder(problem, secondProblem);
        assertThat(runImages.selectedTargets(owner, List.of(image))).hasSize(2).allMatch(row -> row.valid());
        assertThatThrownBy(() -> analysisTargets.requireSingle(owner, inquiry, image, 1)).isInstanceOf(BusinessException.class);
    }

    @Test
    void 분석_선택이_없는_이미지는_빈_대상을_반환한다() {
        jdbc.update("DELETE FROM image_attachment_analysis_target WHERE attachment_id = ?", image);
        assertThat(metadata.findOwned(owner, image).analysisProblemIds()).isEmpty();
        assertThat(runImages.selectedTargets(owner, List.of(image))).isEmpty();
        assertThat(targets.targets(image)).isEmpty();
    }

    private void changeSource(String change) {
        switch (change) {
            case "message-revision" -> jdbc.update("UPDATE message SET revision = 2 WHERE id = ?", message);
            case "message-deleted" -> jdbc.update("UPDATE message SET deleted_at = now() WHERE id = ?", message);
            case "inquiry-deleted" -> jdbc.update("UPDATE inquiry SET deleted_at = now() WHERE id = ?", inquiry);
            case "problem-deleted" -> jdbc.update("UPDATE inquiry_problem SET deleted_at = now() WHERE id = ?", problem);
            case "owner-deleted" -> jdbc.update("UPDATE member SET deleted_at = now() WHERE id = ?", owner);
            case "department-deleted" -> jdbc.update("UPDATE department SET deleted_at = now() WHERE id = ?", department);
            case "operation-pending" -> jdbc.update("UPDATE idempotency_key SET operation_state = 'PENDING' WHERE operation_id = ?", operation);
            case "operation-actor" -> jdbc.update("UPDATE idempotency_key SET actor_member_id = ? WHERE operation_id = ?", other, operation);
            default -> throw new IllegalArgumentException(change);
        }
    }
}
