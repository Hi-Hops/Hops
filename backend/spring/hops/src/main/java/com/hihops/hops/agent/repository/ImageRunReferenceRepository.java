package com.hihops.hops.agent.repository;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.inquiry.repository.ImageAnalysisTargetSql;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class ImageRunReferenceRepository {
    private final NamedParameterJdbcTemplate jdbc;

    public List<Row> boundAttachments(Set<UUID> messageIds) {
        return jdbc.query("""
                SELECT message_id, id, owner_member_id, content_sha256, byte_size FROM inquiry_image_attachment_details
                WHERE attachment_status = 'BOUND' AND message_id IN (:messageIds)
                ORDER BY message_id, message_position
                """, Map.of("messageIds", messageIds), (rs, row) -> new Row(
                        rs.getObject("message_id", UUID.class), rs.getObject("id", UUID.class),
                        rs.getObject("owner_member_id", UUID.class), rs.getString("content_sha256"),
                        rs.getInt("byte_size")));
    }

    public List<Selection> selectedTargets(UUID ownerId, List<UUID> attachmentIds) {
        return jdbc.query(ImageAnalysisTargetSql.EVIDENCE_CTE + """
                SELECT attachment_id, problem_id,
                    COALESCE(owner_member_id = :owner AND source_valid AND evidence_valid
                        AND history_problem_count = target_count, false) AS valid
                FROM analysis_target_evidence
                ORDER BY attachment_id, problem_id LIMIT 501
                """, Map.of("owner", ownerId, "attachmentIds", attachmentIds),
                (rs, row) -> new Selection(rs.getObject("attachment_id", UUID.class),
                        rs.getObject("problem_id", UUID.class), rs.getBoolean("valid")));
    }

    public record Row(UUID messageId, UUID id, UUID owner, String digest, int size) { }
    public record Selection(UUID attachmentId, UUID problemId, boolean valid) { }
}
