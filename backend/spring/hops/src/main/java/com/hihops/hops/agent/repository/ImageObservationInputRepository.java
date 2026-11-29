package com.hihops.hops.agent.repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.agent.dto.AiRunRequest.InputImageObservation;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class ImageObservationInputRepository {
    private final NamedParameterJdbcTemplate jdbc;

    public boolean requiresPublication(UUID inquiryId, UUID ownerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM inquiry_image_attachment_details a
                    JOIN message m ON m.id = a.message_id
                    JOIN inquiry i ON i.id = m.inquiry_id
                    WHERE i.id = :inquiry AND i.requester_member_id = :owner
                )
                """, Map.of("inquiry", inquiryId, "owner", ownerId), Boolean.class));
    }

    public List<InputImageObservation> current(UUID inquiryId, UUID ownerId, List<UUID> problems, boolean staff) {
        return jdbc.query("""
                SELECT o.id, o.observation_revision, o.attachment_id, o.source_message_id,
                    o.source_revision, o.problem_id, o.observation_text, o.observation_state
                FROM image_observation o
                JOIN inquiry_image_attachment_details a ON a.id = o.attachment_id AND a.message_id = o.source_message_id
                JOIN inquiry i ON i.id = o.inquiry_id
                JOIN message m ON m.id = o.source_message_id
                JOIN message answer ON answer.id = o.answer_message_id
                JOIN inquiry_problem p ON p.id = o.problem_id
                JOIN agent_run r ON r.id = o.run_id
                WHERE o.inquiry_id = :inquiry AND i.requester_member_id = :owner AND i.deleted_at IS NULL
                  AND a.owner_member_id = :owner AND a.attachment_status = 'BOUND'
                  AND m.inquiry_id = i.id AND m.revision = o.source_revision
                  AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED' AND m.deleted_at IS NULL
                  AND answer.inquiry_id = i.id AND answer.sender_type = 'AI' AND answer.deleted_at IS NULL
                  AND answer.message_status = 'COMPLETED' AND answer.payload->>'answerRunId' = o.run_id::text
                  AND p.inquiry_id = i.id AND p.deleted_at IS NULL AND p.id IN (:problems)
                  AND r.inquiry_id = i.id AND r.task = 'INQUIRY_ANALYSIS' AND r.run_status = 'SUCCEEDED'
                  AND hops_observation_reply_current(o.id, o.observation_revision)
                  AND (NOT :staff OR hops_observation_matches(i.id, o.id, o.observation_revision,
                      a.id, m.id, m.revision, p.id, o.observation_text, o.observation_state, true))
                ORDER BY o.attachment_id, o.updated_at DESC, o.id LIMIT 16
                """, Map.of("inquiry", inquiryId, "owner", ownerId, "problems", problems, "staff", staff),
                (rs, row) -> new InputImageObservation(rs.getObject("id", UUID.class), rs.getInt("observation_revision"),
                        rs.getObject("attachment_id", UUID.class), rs.getObject("source_message_id", UUID.class),
                        rs.getInt("source_revision"), rs.getObject("problem_id", UUID.class),
                        rs.getString("observation_text"), rs.getString("observation_state")));
    }
}
