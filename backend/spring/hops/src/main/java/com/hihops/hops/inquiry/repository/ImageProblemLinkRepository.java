package com.hihops.hops.inquiry.repository;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.inquiry.domain.ImageAttachmentSource;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;
import com.hihops.hops.realtime.dto.TicketChangedEvent;

import tools.jackson.databind.json.JsonMapper;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class ImageProblemLinkRepository {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final JsonMapper mapper;

    public Optional<ImageAttachmentSource> findOwned(UUID actorId, UUID inquiryId, UUID attachmentId, boolean lock) {
        var rows = jdbc.query("""
                SELECT a.message_id, a.link_revision, m.revision FROM inquiry_image_attachment_details a
                JOIN message m ON m.id = a.message_id
                JOIN inquiry i ON i.id = m.inquiry_id
                WHERE a.id = ? AND a.owner_member_id = ? AND a.attachment_status = 'BOUND'
                  AND i.id = ? AND i.requester_member_id = ? AND i.deleted_at IS NULL
                  AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED' AND m.deleted_at IS NULL
                """ + (lock ? " FOR UPDATE OF a" : ""), (rs, row) -> new ImageAttachmentSource(
                        rs.getObject("message_id", UUID.class), rs.getInt("revision"), rs.getInt("link_revision")),
                attachmentId, actorId, inquiryId, actorId);
        return rows.stream().findFirst();
    }

    public boolean guarded(UUID attachmentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT privacy_guard_version = ? FROM inquiry_image_attachment_details WHERE id = ?",
                Boolean.class, ImagePrivacyProtector.VERSION, attachmentId));
    }

    public List<UUID> knownProblems(UUID inquiryId, List<UUID> problemIds) {
        return namedJdbc.queryForList("SELECT id FROM inquiry_problem WHERE inquiry_id = :inquiry "
                + "AND deleted_at IS NULL AND id IN (:ids)", Map.of("inquiry", inquiryId, "ids", problemIds), UUID.class);
    }

    public List<UUID> linkedProblems(UUID attachmentId) {
        return jdbc.queryForList("SELECT problem_id FROM image_attachment_problem_link WHERE attachment_id = ?", UUID.class, attachmentId);
    }

    public int replace(UUID attachmentId, int next, int messageRevision, int expectedRevision, List<UUID> problemIds) {
        jdbc.update("DELETE FROM image_attachment_problem_link WHERE attachment_id = ?", attachmentId);
        if (!problemIds.isEmpty()) {
            List<Object[]> rows = problemIds.stream().map(problem -> new Object[] {
                    attachmentId, problem, next, messageRevision }).toList();
            jdbc.batchUpdate("INSERT INTO image_attachment_problem_link (attachment_id, problem_id, link_revision, source_message_revision) "
                    + "VALUES (?, ?, ?, ?)", rows);
        }
        return jdbc.update("UPDATE inquiry_image_attachment SET link_revision = ? WHERE id = ? AND link_revision = ?",
                next, attachmentId, expectedRevision);
    }

    public List<LinkVersion> lockRevisable(UUID actorId, UUID messageId) {
        return jdbc.query("""
                SELECT a.id, a.link_revision FROM inquiry_image_attachment_details a
                WHERE a.message_id = ? AND a.owner_member_id = ? AND a.attachment_status = 'BOUND'
                  AND EXISTS (SELECT 1 FROM image_attachment_problem_link l WHERE l.attachment_id = a.id)
                ORDER BY a.id FOR UPDATE OF a
                """, (rs, row) -> new LinkVersion(rs.getObject("id", UUID.class), rs.getInt("link_revision")),
                messageId, actorId);
    }

    public List<UUID> linkedProblems(List<UUID> ids) {
        return namedJdbc.queryForList("SELECT DISTINCT problem_id FROM image_attachment_problem_link WHERE attachment_id IN (:ids)",
                Map.of("ids", ids), UUID.class);
    }

    public void invalidate(List<LinkVersion> rows, UUID actorId, UUID operationId, int newMessageRevision) {
        var ids = rows.stream().map(LinkVersion::attachmentId).toList();
        List<Object[]> historyRows = rows.stream().map(row -> new Object[] { UUID.randomUUID(), row.attachmentId(),
                Math.incrementExact(row.revision()), actorId, operationId, newMessageRevision }).toList();
        jdbc.batchUpdate("INSERT INTO image_attachment_problem_link_history (id, attachment_id, link_revision, actor_member_id, "
                + "operation_id, source_message_revision, reason, problem_ids) VALUES (?, ?, ?, ?, ?, ?, 'MESSAGE_REVISED', '[]'::jsonb)",
                historyRows);
        namedJdbc.update("DELETE FROM image_attachment_problem_link WHERE attachment_id IN (:ids)", Map.of("ids", ids));
        namedJdbc.update("UPDATE inquiry_image_attachment SET link_revision = link_revision + 1 WHERE id IN (:ids)", Map.of("ids", ids));
    }

    public List<TicketChangedEvent> notifications(UUID inquiryId, Collection<UUID> problemIds) {
        return namedJdbc.query("SELECT id, responsible_system_id FROM ticket WHERE inquiry_id = :inquiry "
                + "AND inquiry_problem_id IN (:ids) AND deleted_at IS NULL",
                Map.of("inquiry", inquiryId, "ids", problemIds), (rs, row) -> new TicketChangedEvent(
                        rs.getObject("id", UUID.class), List.of(rs.getObject("responsible_system_id", UUID.class))));
    }

    public void history(UUID attachmentId, int revision, UUID actorId, UUID operationId, int messageRevision,
            String reason, List<UUID> problemIds) {
        jdbc.update("INSERT INTO image_attachment_problem_link_history (id, attachment_id, link_revision, actor_member_id, "
                + "operation_id, source_message_revision, reason, problem_ids) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)",
                UUID.randomUUID(), attachmentId, revision, actorId, operationId, messageRevision, reason,
                mapper.writeValueAsString(problemIds));
    }

    public record LinkVersion(UUID attachmentId, int revision) { }
}
