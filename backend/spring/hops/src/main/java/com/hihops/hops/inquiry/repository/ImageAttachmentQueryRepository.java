package com.hihops.hops.inquiry.repository;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.inquiry.dto.ImageAttachmentMetadata;

import lombok.RequiredArgsConstructor;

/** 문의자에게 허용된 첨부 메타데이터만 조회한다. */
@Repository
@RequiredArgsConstructor
public class ImageAttachmentQueryRepository {
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public ImageAttachmentMetadata findOwned(UUID ownerId, UUID attachmentId) {
        return jdbc.query(ImageAnalysisTargetSql.EVIDENCE_CTE + """
                SELECT a.id, a.attachment_status, a.byte_size, a.created_at, a.expires_at, a.message_id, a.link_revision,
                    a.analysis_revision,
                    (SELECT COUNT(*) FROM image_attachment_analysis_target t WHERE t.attachment_id = a.id) AS analysis_target_count,
                    ARRAY(SELECT e.problem_id FROM analysis_target_evidence e
                        WHERE e.attachment_id = a.id AND e.attachment_status = 'BOUND'
                          AND e.source_valid AND e.evidence_valid AND e.history_problem_count = e.target_count
                        ORDER BY e.problem_id) AS analysis_problem_ids,
                    ARRAY(SELECT l.problem_id FROM image_attachment_problem_link l
                        JOIN message m ON m.id = a.message_id
                        WHERE l.attachment_id = a.id AND hops_image_disclosed(a.id, l.problem_id, m.revision)
                        ORDER BY l.problem_id) AS problem_ids
                FROM selected_attachments a
                WHERE a.id = :attachmentId AND a.owner_member_id = :ownerId
                """, Map.of("attachmentIds", List.of(attachmentId), "attachmentId", attachmentId, "ownerId", ownerId),
                (rs, row) -> {
                    String state = rs.getString("attachment_status");
                    var expires = rs.getTimestamp("expires_at");
                    if ("READY".equals(state) && expires != null && !clock.instant().isBefore(expires.toInstant())) {
                        state = "EXPIRED";
                        expires = null;
                    }
                    var analysisProblems = List.of((UUID[]) rs.getArray("analysis_problem_ids").getArray());
                    if (analysisProblems.size() != rs.getLong("analysis_target_count")) {
                        throw new BusinessException(ErrorCode.INVALID_STATE);
                    }
                    return new ImageAttachmentMetadata(rs.getObject("id", UUID.class), state, "image/png",
                            rs.getInt("byte_size"), rs.getTimestamp("created_at").toInstant(),
                            expires == null ? null : expires.toInstant(), rs.getObject("message_id", UUID.class),
                            rs.getInt("link_revision"), List.of((UUID[]) rs.getArray("problem_ids").getArray()),
                            rs.getInt("analysis_revision"), analysisProblems);
                }).stream().findFirst().orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

}
