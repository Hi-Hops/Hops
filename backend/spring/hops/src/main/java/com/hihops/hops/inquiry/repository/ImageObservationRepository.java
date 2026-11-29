package com.hihops.hops.inquiry.repository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import lombok.RequiredArgsConstructor;

/** 이미지 관찰과 문의자 응답의 조회·잠금·조건부 갱신·이력을 같은 거래에서 수행한다. */
@Repository
@RequiredArgsConstructor
public class ImageObservationRepository {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final JsonMapper mapper;

    public Map<UUID, Source> currentSources(Set<UUID> ids, UUID ownerId, UUID inquiryId) {
        Map<UUID, Source> current = new HashMap<>();
        namedJdbc.query("""
                SELECT a.id, a.content_sha256, m.id AS message_id, m.revision
                FROM inquiry_image_attachment_details a
                JOIN message m ON m.id = a.message_id
                WHERE a.id IN (:ids) AND a.attachment_status = 'BOUND' AND a.owner_member_id = :owner
                  AND m.inquiry_id = :inquiry AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED'
                  AND m.deleted_at IS NULL
                """, Map.of("ids", ids, "owner", ownerId, "inquiry", inquiryId), rs -> {
            current.put(rs.getObject("id", UUID.class), new Source(rs.getObject("message_id", UUID.class),
                    rs.getInt("revision"), rs.getString("content_sha256")));
        });
        return current;
    }

    public List<UUID> knownProblems(UUID inquiryId, Set<UUID> problemIds) {
        return namedJdbc.queryForList("SELECT id FROM inquiry_problem WHERE inquiry_id = :inquiry "
                + "AND deleted_at IS NULL AND id IN (:ids)", Map.of("inquiry", inquiryId, "ids", problemIds), UUID.class);
    }

    public List<Answer> answers(UUID answerId, UUID inquiryId) {
        return jdbc.query("SELECT content, payload::text FROM message WHERE id = ? AND inquiry_id = ? "
                + "AND sender_type = 'AI' AND message_status = 'COMPLETED' AND deleted_at IS NULL",
                (rs, row) -> new Answer(rs.getString(1), mapper.readTree(rs.getString(2))), answerId, inquiryId);
    }

    public void store(List<NewObservation> rows) {
        jdbc.batchUpdate("INSERT INTO image_observation (id, inquiry_id, run_id, observation_ref, attachment_id, "
                + "source_message_id, source_revision, problem_id, answer_message_id, observation_text, question_bundle_ref) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", rows.stream().map(row -> new Object[] { row.id(), row.inquiryId(), row.runId(), row.observationRef(),
                        row.attachmentId(), row.sourceMessageId(), row.sourceRevision(), row.problemId(), row.answerMessageId(),
                        row.text(), row.questionRef() }).toList());
    }

    public List<ProblemReference> ticketProblems(UUID runId, UUID inquiryId, Set<String> required) {
        return namedJdbc.query("""
                SELECT r.problem_ref, r.problem_id FROM agent_ticket_request r
                JOIN inquiry_problem p ON p.id = r.problem_id
                WHERE r.run_id = :run AND r.problem_ref IN (:refs)
                  AND p.inquiry_id = :inquiry AND p.deleted_at IS NULL
                """, Map.of("run", runId, "refs", required, "inquiry", inquiryId), (rs, row) -> new ProblemReference(rs.getString("problem_ref"), rs.getObject("problem_id", UUID.class)));
    }

    public Map<UUID, Row> lockVisible(UUID actorId, UUID inquiryId, List<UUID> ids) {
        return namedJdbc.query("SELECT o.id, o.observation_revision, o.answer_message_id, o.source_message_id, o.problem_id "
                + ImageObservationVisibility.FROM_WHERE + " AND o.id IN (:ids) ORDER BY o.id FOR UPDATE OF o",
                Map.of("ids", ids, "inquiry", inquiryId, "actor", actorId), (rs, row) ->
                new Row(rs.getObject("id", UUID.class), rs.getInt("observation_revision"),
                        rs.getObject("answer_message_id", UUID.class), rs.getObject("source_message_id", UUID.class),
                        rs.getObject("problem_id", UUID.class))).stream()
                .collect(Collectors.toMap(Row::id, row -> row));
    }

    public int[] updateResponses(List<ResponseUpdate> updates) {
        return jdbc.batchUpdate("UPDATE image_observation SET observation_state = ?, "
                + "observation_revision = observation_revision + 1, updated_at = now() WHERE id = ? AND observation_revision = ?",
                updates.stream().map(row -> new Object[] { row.decision(), row.id(), row.revision() }).toList());
    }

    public void appendResponses(List<ResponseUpdate> updates, UUID operationId, UUID actorId) {
        jdbc.batchUpdate("INSERT INTO image_observation_response (id, observation_id, observation_revision, operation_id, "
                + "actor_member_id, decision) VALUES (?, ?, ?, ?, ?, ?)", updates.stream().map(row -> new Object[] {
                    UUID.randomUUID(), row.id(), row.revision() + 1, operationId, actorId, row.decision() }).toList());
    }

    public void appendChatResponse(ResponseUpdate update, UUID operationId, UUID actorId,
            UUID messageId, int messageRevision, int answerRevision) {
        jdbc.update("""
                INSERT INTO image_observation_response
                    (id, observation_id, observation_revision, operation_id, actor_member_id, decision,
                     response_message_id, response_message_revision, answer_message_revision)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), update.id(), update.revision() + 1, operationId, actorId, update.decision(),
                messageId, messageRevision, answerRevision);
    }

    /** 정정한 USER 답변에서 파생한 현재 상태만 잠근다. 이후 전용 API로 다시 확인한 상태는 건드리지 않는다. */
    public List<ChatResponse> lockChatResponses(UUID actorId, UUID inquiryId, UUID messageId, int previousRevision) {
        return jdbc.query("""
                SELECT o.id, o.observation_revision, o.answer_message_id, r.answer_message_revision
                FROM image_observation o
                JOIN image_observation_response r ON r.observation_id = o.id
                    AND r.observation_revision = o.observation_revision
                WHERE o.inquiry_id = ? AND r.actor_member_id = ?
                    AND r.response_message_id = ? AND r.response_message_revision = ?
                ORDER BY o.id FOR UPDATE OF o
                """, (rs, row) -> new ChatResponse(rs.getObject("id", UUID.class), rs.getInt("observation_revision"),
                        rs.getObject("answer_message_id", UUID.class), rs.getInt("answer_message_revision")),
                inquiryId, actorId, messageId, previousRevision);
    }

    public List<VisibleObservation> visible(UUID actorId, UUID inquiryId, Set<UUID> messageIds) {
        return namedJdbc.query("SELECT o.answer_message_id, o.id, o.observation_revision, o.attachment_id, "
                + "o.problem_id, o.observation_text, o.observation_state " + ImageObservationVisibility.FROM_WHERE
                + " AND o.answer_message_id IN (:messages) ORDER BY o.created_at, o.id",
                Map.of("actor", actorId, "inquiry", inquiryId, "messages", messageIds),
                (rs, row) -> new VisibleObservation(rs.getObject("answer_message_id", UUID.class),
                        rs.getObject("id", UUID.class), rs.getInt("observation_revision"),
                        rs.getObject("attachment_id", UUID.class), rs.getObject("problem_id", UUID.class),
                        rs.getString("observation_text"), rs.getString("observation_state")));
    }

    public record Source(UUID messageId, int revision, String digest) { }
    public record Answer(String content, JsonNode payload) { }
    public record NewObservation(UUID id, UUID inquiryId, UUID runId, String observationRef, UUID attachmentId,
            UUID sourceMessageId, int sourceRevision, UUID problemId, UUID answerMessageId, String text, @Nullable String questionRef) { }
    public record ProblemReference(String ref, UUID id) { }
    public record Row(UUID id, int revision, UUID answerId, UUID sourceId, UUID problemId) { }
    public record ResponseUpdate(UUID id, int revision, String decision) { }
    public record ChatResponse(UUID id, int revision, UUID answerId, int answerRevision) { }
    public record VisibleObservation(UUID answerId, UUID id, int revision, UUID attachmentId, UUID problemId, String text, String state) { }
}
