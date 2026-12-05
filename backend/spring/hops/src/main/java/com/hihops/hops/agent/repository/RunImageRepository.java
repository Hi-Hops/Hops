package com.hihops.hops.agent.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** 실행 입력에 고정된 메시지·이미지 참조와 현재 저장 상태를 대조한다. */
@Repository
@RequiredArgsConstructor
public class RunImageRepository {
    private final JdbcTemplate jdbc;

    public Optional<ContentRef> readable(UUID attachmentId, UUID ownerId, UUID messageId, UUID inquiryId, int messageRevision, String digest) {
        return jdbc.query("""
                SELECT a.content_sha256, a.byte_size FROM inquiry_image_attachment_details a
                JOIN message m ON m.id = a.message_id
                WHERE a.id = ? AND a.attachment_status = 'BOUND' AND a.owner_member_id = ?
                  AND m.id = ? AND m.inquiry_id = ? AND m.revision = ? AND m.sender_type = 'USER'
                  AND m.message_status = 'COMPLETED' AND m.deleted_at IS NULL AND a.content_sha256 = ?
                  AND hops_image_guard_accepted(a.privacy_guard_version)
                """, (rs, row) -> new ContentRef(rs.getString("content_sha256"), rs.getInt("byte_size")),
                attachmentId, ownerId, messageId, inquiryId, messageRevision, digest)
                .stream().findFirst();
    }

    public record ContentRef(String digest, int size) { }
}
