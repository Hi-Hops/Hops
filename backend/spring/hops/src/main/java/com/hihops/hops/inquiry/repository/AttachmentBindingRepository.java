package com.hihops.hops.inquiry.repository;

import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class AttachmentBindingRepository {
    private final JdbcTemplate jdbc;

    public boolean hasBound(UUID messageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM inquiry_image_attachment_details "
                + "WHERE message_id=? AND attachment_status='BOUND')", Boolean.class, messageId));
    }

    public @Nullable Integer countBound(UUID messageId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM inquiry_image_attachment_details a
                JOIN message m ON m.id = a.message_id
                WHERE a.attachment_status = 'BOUND' AND m.deleted_at IS NULL
                  AND m.inquiry_id = (SELECT inquiry_id FROM message WHERE id = ?)
                """, Integer.class, messageId);
    }

    public void register(UUID imageId) {
        jdbc.update("INSERT INTO inquiry_image_attachment (id) VALUES (?)", imageId);
    }

    public int bind(UUID ownerId, UUID messageId, UUID id, int position) {
        return jdbc.update("""
                UPDATE inquiry_image_attachment SET message_id = ?, message_position = ?
                WHERE id = ? AND message_id IS NULL
                  AND EXISTS (
                      SELECT 1 FROM message m
                      JOIN inquiry i ON i.id = m.inquiry_id
                      WHERE m.id = ? AND m.sender_type = 'USER' AND m.deleted_at IS NULL
                        AND i.requester_member_id = ? AND i.deleted_at IS NULL
                  )
                """, messageId, position, id, messageId, ownerId);
    }
}
