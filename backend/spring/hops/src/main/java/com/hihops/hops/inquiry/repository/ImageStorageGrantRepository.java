package com.hihops.hops.inquiry.repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class ImageStorageGrantRepository {
    private final JdbcTemplate jdbc;

    public Optional<Stored> find(UUID id) {
        return jdbc.query("""
                SELECT a.attachment_status, a.message_id, a.content_sha256, a.byte_size,
                    hops_image_guard_accepted(a.privacy_guard_version) AS guard_accepted, a.expires_at,
                    EXISTS (
                        SELECT 1 FROM member owner
                        JOIN department d ON d.id = owner.department_id
                        WHERE owner.id = a.owner_member_id AND owner.deleted_at IS NULL AND d.deleted_at IS NULL
                    ) AS owner_active,
                    EXISTS (
                        SELECT 1 FROM message m
                        JOIN inquiry i ON i.id = m.inquiry_id
                        WHERE m.id = a.message_id AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED'
                          AND m.deleted_at IS NULL AND i.deleted_at IS NULL
                          AND i.requester_member_id = a.owner_member_id
                    ) AS source_current
                FROM inquiry_image_attachment_details a WHERE a.id = ?
                """, (rs, index) -> new Stored(rs.getString("attachment_status"), rs.getObject("message_id", UUID.class),
                        rs.getString("content_sha256"), rs.getLong("byte_size"), rs.getBoolean("guard_accepted"),
                        rs.getTimestamp("expires_at") == null ? null : rs.getTimestamp("expires_at").toInstant(),
                        rs.getBoolean("owner_active"), rs.getBoolean("source_current")), id).stream().findFirst();
    }

    public record Stored(String state, @Nullable UUID messageId, String digest, long size, boolean guardAccepted, @Nullable Instant expiresAt,
            boolean ownerActive, boolean sourceCurrent) { }

}
