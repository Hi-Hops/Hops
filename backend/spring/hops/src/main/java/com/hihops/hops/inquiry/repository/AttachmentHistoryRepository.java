package com.hihops.hops.inquiry.repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.inquiry.dto.ImageAttachmentRef;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class AttachmentHistoryRepository {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;

    public Map<UUID, List<ImageAttachmentRef>> forMessages(UUID actorId, UUID inquiryId, List<UUID> messageIds) {
        if (messageIds.isEmpty()) return Map.of();
        return namedJdbc.query("""
                SELECT a.message_id, a.id, a.byte_size FROM inquiry_image_attachment_details a
                JOIN message m ON m.id = a.message_id
                JOIN inquiry i ON i.id = m.inquiry_id
                WHERE a.attachment_status = 'BOUND' AND a.owner_member_id = :actorId
                  AND i.id = :inquiryId AND i.requester_member_id = :actorId AND i.deleted_at IS NULL
                  AND m.deleted_at IS NULL AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED'
                  AND m.id IN (:messageIds)
                ORDER BY a.message_id, a.message_position
                """, Map.of("actorId", actorId, "inquiryId", inquiryId, "messageIds", messageIds),
                (rs, row) -> new MessageAttachment(rs.getObject("message_id", UUID.class),
                        new ImageAttachmentRef(rs.getObject("id", UUID.class), "image/png", rs.getInt("byte_size"))))
                .stream().collect(Collectors.groupingBy(MessageAttachment::messageId,
                        Collectors.mapping(MessageAttachment::attachment, Collectors.toList())));
    }

    public Optional<StoredContent> readable(UUID actorId, UUID inquiryId, UUID attachmentId) {
        return jdbc.query("""
                SELECT a.content_sha256, a.byte_size FROM inquiry_image_attachment_details a
                JOIN message m ON m.id = a.message_id
                JOIN inquiry i ON i.id = m.inquiry_id
                WHERE a.id = ? AND a.attachment_status = 'BOUND' AND a.owner_member_id = ?
                  AND i.id = ? AND i.requester_member_id = ? AND i.deleted_at IS NULL
                  AND m.deleted_at IS NULL AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED'
                """, (rs, row) -> new StoredContent(rs.getString("content_sha256"), rs.getInt("byte_size")),
                attachmentId, actorId, inquiryId, actorId).stream().findFirst();
    }
    private record MessageAttachment(UUID messageId, ImageAttachmentRef attachment) { }
    public record StoredContent(String digest, int size) { }

}
