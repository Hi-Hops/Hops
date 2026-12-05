package com.hihops.hops.inquiry.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class ImageAnalysisTargetRepository {
    private static final String LOCK_OWNED_ATTACHMENT = """
            SELECT a.analysis_revision, m.id, m.revision
            FROM inquiry_image_attachment_details a
            JOIN message m ON m.id = a.message_id
            JOIN inquiry i ON i.id = m.inquiry_id
            WHERE a.id = ? AND a.owner_member_id = ? AND a.attachment_status = 'BOUND'
              AND i.id = ? AND i.requester_member_id = ? AND i.deleted_at IS NULL
              AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED' AND m.deleted_at IS NULL
            FOR UPDATE OF a
            """;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final JsonMapper mapper;

    public List<Version> lockVersion(UUID actorId, UUID inquiryId, UUID attachmentId) {
        return jdbc.query(LOCK_OWNED_ATTACHMENT,
                (rs, row) -> new Version(rs.getInt("analysis_revision"), rs.getInt("revision")),
                attachmentId, actorId, inquiryId, actorId);
    }

    public List<UUID> knownProblems(UUID inquiryId, List<UUID> problemIds) {
        return namedJdbc.queryForList("SELECT id FROM inquiry_problem WHERE inquiry_id = :inquiry "
                + "AND deleted_at IS NULL AND id IN (:ids)", Map.of("inquiry", inquiryId, "ids", problemIds), UUID.class);
    }

    public int replace(UUID attachmentId, int next, int messageRevision, int expectedRevision, List<UUID> problemIds) {
        jdbc.update("DELETE FROM image_attachment_analysis_target WHERE attachment_id = ?", attachmentId);
        if (!problemIds.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO image_attachment_analysis_target (attachment_id, problem_id, analysis_revision, source_message_revision) "
                    + "VALUES (?, ?, ?, ?)", problemIds.stream().map(problem -> new Object[] {
                            attachmentId, problem, next, messageRevision }).toList());
        }
        return jdbc.update("UPDATE inquiry_image_attachment SET analysis_revision = ? WHERE id = ? AND analysis_revision = ?",
                next, attachmentId, expectedRevision);
    }

    public List<AttachmentVersion> lockRevisable(UUID actorId, UUID messageId) {
        return jdbc.query("""
                SELECT a.id, a.analysis_revision FROM inquiry_image_attachment_details a
                WHERE a.message_id = ? AND a.owner_member_id = ? AND a.attachment_status = 'BOUND'
                  AND EXISTS (SELECT 1 FROM image_attachment_analysis_target t WHERE t.attachment_id = a.id)
                ORDER BY a.id FOR UPDATE OF a
                """, (rs, row) -> new AttachmentVersion(rs.getObject("id", UUID.class), rs.getInt("analysis_revision")),
                messageId, actorId);
    }

    public void invalidate(List<UUID> ids) {
        namedJdbc.update("DELETE FROM image_attachment_analysis_target WHERE attachment_id IN (:ids)", Map.of("ids", ids));
        namedJdbc.update("UPDATE inquiry_image_attachment SET analysis_revision = analysis_revision + 1 WHERE id IN (:ids)", Map.of("ids", ids));
    }

    public List<SelectedVersion> lockSelected(UUID actorId, UUID inquiryId, UUID attachmentId) {
        return jdbc.query(LOCK_OWNED_ATTACHMENT,
                (rs, row) -> new SelectedVersion(rs.getInt("analysis_revision"), rs.getObject("id", UUID.class)),
                attachmentId, actorId, inquiryId, actorId);
    }

    public List<Target> targets(UUID attachmentId) {
        return namedJdbc.query(ImageAnalysisTargetSql.EVIDENCE_CTE + """
                SELECT problem_id, COALESCE(evidence_valid AND history_problem_count = 1, false) AS valid
                FROM analysis_target_evidence
                ORDER BY problem_id LIMIT 2
                """, Map.of("attachmentIds", List.of(attachmentId)),
                (rs, row) -> new Target(rs.getObject("problem_id", UUID.class), rs.getBoolean("valid")));
    }

    public void history(UUID attachmentId, int revision, UUID actorId, UUID operationId, int messageRevision,
            String reason, List<UUID> problemIds) {
        jdbc.update("INSERT INTO image_attachment_analysis_history (id, attachment_id, analysis_revision, actor_member_id, "
                + "operation_id, source_message_revision, reason, problem_ids) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)",
                UUID.randomUUID(), attachmentId, revision, actorId, operationId, messageRevision, reason,
                mapper.writeValueAsString(problemIds));
    }

    public record Version(int analysis, int message) { }
    public record AttachmentVersion(UUID id, int revision) { }
    public record SelectedVersion(int revision, UUID messageId) { }
    public record Target(UUID problemId, boolean valid) { }
}
