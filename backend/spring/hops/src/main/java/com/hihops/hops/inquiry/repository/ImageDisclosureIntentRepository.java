package com.hihops.hops.inquiry.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class ImageDisclosureIntentRepository {
    private final JdbcTemplate jdbc;

    public int remember(UUID owner, UUID message, UUID operation, UUID attachment) {
        return jdbc.update("""
                INSERT INTO image_attachment_disclosure_intent
                    (attachment_id, operation_id, source_message_revision)
                SELECT a.id, ?, m.revision FROM inquiry_image_attachment_details a
                JOIN message m ON m.id = a.message_id
                WHERE a.id = ? AND a.message_id = ? AND a.owner_member_id = ?
                  AND a.attachment_status = 'BOUND' AND a.privacy_guard_version = ?
                """, operation, attachment, message, owner, ImagePrivacyProtector.VERSION);
    }

    public List<Pending> lockPending(UUID inquiry, UUID owner) {
        return jdbc.query("""
                SELECT d.attachment_id, d.operation_id, d.source_message_revision,
                       a.message_id, a.link_revision, m.revision
                FROM image_attachment_disclosure_intent d
                JOIN inquiry_image_attachment_details a ON a.id = d.attachment_id
                JOIN message m ON m.id = a.message_id
                WHERE d.pending AND m.inquiry_id = ? AND a.owner_member_id = ?
                ORDER BY a.id FOR UPDATE OF d, a
                """, (rs, row) -> new Pending(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getInt(3), rs.getObject(4, UUID.class), rs.getInt(5), rs.getInt(6)), inquiry, owner);
    }

    public List<UUID> problems(UUID inquiry) {
        return jdbc.queryForList("SELECT id FROM inquiry_problem WHERE inquiry_id = ? AND deleted_at IS NULL", UUID.class, inquiry);
    }

    public void finish(UUID attachment) {
        jdbc.update("UPDATE image_attachment_disclosure_intent SET pending = false WHERE attachment_id = ?", attachment);
    }

    public record Pending(UUID attachment, UUID operation, int sourceRevision, UUID message,
            int linkRevision, int currentRevision) { }
}
