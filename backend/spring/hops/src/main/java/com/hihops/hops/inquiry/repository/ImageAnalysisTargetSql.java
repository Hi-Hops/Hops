package com.hihops.hops.inquiry.repository;

/**
 * 문의 첨부 메타데이터·재분석·AI 입력에서 사용하는 분석 선택 증명 조회.
 * :attachmentIds로 범위를 제한하며, 잘못된 선택도 행으로 남겨 호출자가 거부할 수 있게 한다.
 * 원본 메시지 접근 조건과 선택 이력 조건은 구분한다. 담당자 공개 조건은 여기에 포함하지 않는다.
 */
public final class ImageAnalysisTargetSql {
    private ImageAnalysisTargetSql() { }

    public static final String EVIDENCE_CTE = """
            WITH selected_attachments AS (
                SELECT id, owner_member_id, attachment_status, byte_size, created_at, expires_at,
                    message_id, link_revision, analysis_revision
                FROM inquiry_image_attachment_details
                WHERE id IN (:attachmentIds)
            ), analysis_target_evidence AS (
                SELECT t.attachment_id, t.problem_id, a.owner_member_id, a.attachment_status,
                    (SELECT COUNT(*) FROM image_attachment_analysis_target sibling
                        WHERE sibling.attachment_id = t.attachment_id) AS target_count,
                    jsonb_array_length(h.problem_ids) AS history_problem_count,
                    COALESCE(
                        t.analysis_revision = a.analysis_revision
                        AND t.source_message_revision = m.revision
                        AND h.source_message_revision = m.revision
                        AND h.actor_member_id = a.owner_member_id
                        AND h.reason = 'USER_SELECTED'
                        AND h.problem_ids @> jsonb_build_array(t.problem_id::text)
                        AND op.actor_member_id = a.owner_member_id
                        AND op.operation_state = 'SUCCEEDED'
                        AND p.inquiry_id = m.inquiry_id AND p.deleted_at IS NULL,
                        false
                    ) AS evidence_valid,
                    COALESCE(
                        m.sender_type = 'USER' AND m.message_status = 'COMPLETED' AND m.deleted_at IS NULL
                        AND EXISTS (
                            SELECT 1 FROM inquiry i
                            WHERE i.id = m.inquiry_id AND i.requester_member_id = a.owner_member_id
                                AND i.deleted_at IS NULL
                        ),
                        false
                    ) AS source_valid
                FROM image_attachment_analysis_target t
                JOIN selected_attachments a ON a.id = t.attachment_id
                JOIN message m ON m.id = a.message_id
                LEFT JOIN image_attachment_analysis_history h ON h.attachment_id = t.attachment_id
                    AND h.analysis_revision = t.analysis_revision
                LEFT JOIN idempotency_key op ON op.operation_id = h.operation_id
                LEFT JOIN inquiry_problem p ON p.id = t.problem_id
                WHERE t.attachment_id IN (:attachmentIds)
            )
            """;
}
