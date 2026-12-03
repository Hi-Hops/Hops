-- 문의자 분석 정본과 담당자 공개본은 별도로 보존한다.
ALTER TABLE standard_request ADD COLUMN publication_snapshot JSONB;

-- 읽기 허용 버전은 현재 쓰기 버전과 분리한다. 새 정책 도입 시 검증한 이전 버전을 함께 유지할 수 있다.
-- 알 수 없는 버전이나 NULL을 보호된 이미지로 인정하지 않는다.
CREATE FUNCTION hops_image_guard_accepted(guard_version TEXT)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT COALESCE(guard_version = ANY (ARRAY['tesseract-local-v1']::TEXT[]), FALSE);
$$;

-- 현재 공개·관찰·사례 검증은 최종 정의만 등록한다. 의존 함수부터 생성한다.
CREATE FUNCTION hops_image_disclosed(image_id UUID, target_problem UUID, source_revision INT)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT EXISTS (
        SELECT 1 FROM inquiry_image_attachment_details a
        JOIN message m ON m.id = a.message_id JOIN inquiry i ON i.id = m.inquiry_id
        JOIN member owner ON owner.id = i.requester_member_id
        JOIN department d ON d.id = owner.department_id
        JOIN image_attachment_problem_link l ON l.attachment_id = a.id
        JOIN image_attachment_problem_link_history h ON h.attachment_id = a.id AND h.link_revision = l.link_revision
        JOIN idempotency_key op ON op.operation_id = h.operation_id
        JOIN inquiry_problem p ON p.id = l.problem_id AND p.inquiry_id = i.id
        WHERE a.id = image_id AND p.id = target_problem AND m.revision = source_revision
          AND hops_image_guard_accepted(a.privacy_guard_version) AND a.attachment_status = 'BOUND'
          AND a.owner_member_id = i.requester_member_id AND i.deleted_at IS NULL
          AND owner.deleted_at IS NULL AND d.deleted_at IS NULL AND p.deleted_at IS NULL
          AND m.deleted_at IS NULL AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED'
          AND m.revision = l.source_message_revision AND a.link_revision = l.link_revision
          AND h.source_message_revision = l.source_message_revision AND h.reason = 'USER_CONFIRMED'
          AND h.actor_member_id = owner.id AND op.actor_member_id = owner.id AND op.operation_state = 'SUCCEEDED'
          AND h.problem_ids @> jsonb_build_array(p.id::text)
    );
$$;

-- 같은 거래 안의 새 확인도 분석 입력에 포함해야 하므로 여기서는 operation 완료 상태를 요구하지 않는다.
-- 직원 공개 여부는 hops_observation_matches의 기존 SUCCEEDED 검증에서 별도로 확인한다.
CREATE FUNCTION hops_observation_reply_current(target_observation UUID, target_revision INT)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT NOT EXISTS (
        SELECT 1 FROM image_observation_response response
        JOIN image_observation o ON o.id = response.observation_id
        WHERE response.observation_id = target_observation AND response.observation_revision = target_revision
          AND response.response_message_id IS NOT NULL
          AND NOT EXISTS (
              SELECT 1 FROM message reply
              JOIN inquiry i ON i.id = reply.inquiry_id
              JOIN message answer ON answer.id = o.answer_message_id AND answer.inquiry_id = i.id
              WHERE reply.id = response.response_message_id AND reply.inquiry_id = o.inquiry_id
                AND reply.revision = response.response_message_revision AND reply.deleted_at IS NULL
                AND reply.sender_type = 'USER' AND reply.message_status = 'COMPLETED'
                AND i.requester_member_id = response.actor_member_id AND i.deleted_at IS NULL
                AND answer.revision = response.answer_message_revision AND answer.deleted_at IS NULL
                AND answer.sender_type = 'AI' AND answer.message_status = 'COMPLETED'
                AND reply.sequence_no > answer.sequence_no
                AND reply.payload->>'replyToMessageId' = answer.id::text
          )
    );
$$;

CREATE FUNCTION hops_observation_matches(p_inquiry_id UUID, p_observation_id UUID, p_observation_revision INT,
    p_attachment_id UUID, p_message_id UUID, p_message_revision INT, p_problem_id UUID,
    p_observation_text TEXT, p_observation_state TEXT, p_require_disclosure BOOLEAN)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT EXISTS (
        SELECT 1 FROM image_observation o
        JOIN inquiry_image_attachment_details a ON a.id = o.attachment_id AND a.message_id = o.source_message_id
        JOIN message m ON m.id = o.source_message_id JOIN inquiry i ON i.id = o.inquiry_id
        JOIN member source_owner ON source_owner.id = i.requester_member_id
        JOIN department source_department ON source_department.id = source_owner.department_id
        JOIN message answer ON answer.id = o.answer_message_id
        JOIN inquiry_problem p ON p.id = o.problem_id AND p.inquiry_id = i.id
        JOIN agent_run r ON r.id = o.run_id AND r.inquiry_id = i.id
        WHERE o.id = p_observation_id AND i.id = p_inquiry_id AND i.deleted_at IS NULL
          AND o.observation_revision = p_observation_revision AND o.attachment_id = p_attachment_id
          AND o.source_message_id = p_message_id AND o.source_revision = p_message_revision AND o.problem_id = p_problem_id
          AND o.observation_text = p_observation_text AND o.observation_state = p_observation_state
          AND a.owner_member_id = i.requester_member_id AND a.attachment_status = 'BOUND'
          AND source_owner.deleted_at IS NULL AND source_department.deleted_at IS NULL
          AND m.inquiry_id = i.id AND m.revision = o.source_revision AND m.deleted_at IS NULL
          AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED'
          AND answer.inquiry_id = i.id AND answer.deleted_at IS NULL AND answer.sender_type = 'AI'
          AND answer.message_status = 'COMPLETED' AND answer.payload->>'answerRunId' = o.run_id::text
          AND p.deleted_at IS NULL AND r.run_status = 'SUCCEEDED' AND r.task = 'INQUIRY_ANALYSIS'
          AND hops_observation_reply_current(o.id, o.observation_revision)
          AND (NOT p_require_disclosure OR (o.observation_state = 'CONFIRMED'
              AND hops_image_guard_accepted(a.privacy_guard_version)
              AND EXISTS (SELECT 1 FROM image_observation_response response
                  JOIN idempotency_key operation ON operation.operation_id = response.operation_id
                  WHERE response.observation_id = o.id AND response.observation_revision = o.observation_revision
                    AND response.actor_member_id = i.requester_member_id AND response.decision = 'CONFIRMED'
                    AND operation.actor_member_id = i.requester_member_id AND operation.operation_state = 'SUCCEEDED')))
    );
$$;

-- 색인에 남은 이미지 파생 정보도 현재 확인 상태·원문 revision과 함께 재검증한다.
CREATE FUNCTION hops_case_image_sources_current(p_case_id UUID)
RETURNS BOOLEAN LANGUAGE plpgsql STABLE AS $$
DECLARE
    metadata JSONB;
    inquiry_id UUID;
    problem_id UUID;
    context JSONB;
    source_ids JSONB;
    item JSONB;
    seen UUID[] := ARRAY[]::UUID[];
    source UUID;
BEGIN
    SELECT c.confirmed_facts, t.inquiry_id, t.inquiry_problem_id INTO metadata, inquiry_id, problem_id
    FROM resolved_case c JOIN ticket_work_log w ON w.id = c.source_work_log_id
    JOIN ticket t ON t.id = w.ticket_id WHERE c.id = p_case_id;
    IF NOT FOUND THEN RETURN FALSE; END IF;
    context := metadata->'imageObservationContext';
    source_ids := metadata->'sourceImageObservationIds';
    IF context IS NULL THEN
        RETURN source_ids IS NULL OR source_ids = '[]'::jsonb;
    END IF;
    IF jsonb_typeof(context) <> 'array' OR jsonb_array_length(context) > 15 THEN RETURN FALSE; END IF;
    FOR item IN SELECT value FROM jsonb_array_elements(context) LOOP
        source := (item->>'observationId')::UUID;
        IF source IS NULL OR source = ANY(seen) OR (item->>'problemId')::UUID IS DISTINCT FROM problem_id
            OR NOT COALESCE(hops_observation_matches(inquiry_id, source, (item->>'observationRevision')::INT,
                (item->>'attachmentId')::UUID, (item->>'messageId')::UUID, (item->>'messageRevision')::INT,
                problem_id, item->>'text', item->>'state', TRUE), FALSE) THEN RETURN FALSE; END IF;
        seen := array_append(seen, source);
    END LOOP;
    IF source_ids IS NOT NULL THEN
        IF jsonb_typeof(source_ids) <> 'array' OR jsonb_array_length(source_ids) > 15 THEN RETURN FALSE; END IF;
        FOR item IN SELECT value FROM jsonb_array_elements(source_ids) LOOP
            source := (item #>> '{}')::UUID;
            IF source IS NULL OR NOT (source = ANY(seen)) THEN RETURN FALSE; END IF;
        END LOOP;
    END IF;
    RETURN TRUE;
EXCEPTION WHEN invalid_text_representation OR numeric_value_out_of_range THEN
    RETURN FALSE;
END;
$$;

-- 이미지의 문제 관계만 해석한다. 관찰 문구를 확인 사실로 승격하거나 담당 권한을 부여하지 않는다.
CREATE FUNCTION hops_image_automatic_problem(image_id UUID, source_revision INT)
RETURNS UUID LANGUAGE SQL STABLE AS $$
    WITH source AS (
        SELECT a.id, a.owner_member_id, a.analysis_revision, m.id AS message_id, m.inquiry_id, m.revision, m.payload,
            EXISTS (
                SELECT 1 FROM image_attachment_analysis_target t WHERE t.attachment_id = a.id
            ) AS has_targets
        FROM inquiry_image_attachment_details a JOIN message m ON m.id = a.message_id
        WHERE a.id = image_id AND m.revision = source_revision
    ), target_problems AS (
        SELECT t.problem_id, COALESCE(
            t.analysis_revision = s.analysis_revision AND t.source_message_revision = s.revision
            AND h.source_message_revision = s.revision AND h.actor_member_id = s.owner_member_id
            AND h.reason = 'USER_SELECTED' AND h.problem_ids @> jsonb_build_array(t.problem_id::text)
            AND op.actor_member_id = s.owner_member_id AND op.operation_state = 'SUCCEEDED'
            AND p.inquiry_id = s.inquiry_id AND p.deleted_at IS NULL, false) AS valid
        FROM source s JOIN image_attachment_analysis_target t ON t.attachment_id = s.id
        LEFT JOIN image_attachment_analysis_history h ON h.attachment_id = s.id AND h.analysis_revision = s.analysis_revision
        LEFT JOIN idempotency_key op ON op.operation_id = h.operation_id
        LEFT JOIN inquiry_problem p ON p.id = t.problem_id
    ), observation_problems AS (
        SELECT o.problem_id, hops_observation_matches(s.inquiry_id, o.id, o.observation_revision,
            o.attachment_id, o.source_message_id, o.source_revision, o.problem_id,
            o.observation_text, o.observation_state, false) AS valid
        FROM source s JOIN image_observation o ON o.attachment_id = s.id
            AND o.source_message_id = s.message_id AND o.source_revision = s.revision
    ), message_problems AS (
        SELECT p.id AS problem_id, COALESCE(
            jsonb_typeof(link->'revision') = 'number' AND link->>'revision' = s.revision::text
            AND p.inquiry_id = s.inquiry_id AND p.deleted_at IS NULL, false) AS valid
        FROM source s
        CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof(s.payload->'problemLinks') = 'array'
            THEN s.payload->'problemLinks' ELSE '[]'::jsonb END) link
        LEFT JOIN inquiry_problem p ON p.id::text = link->>'problemId'
        WHERE link->>'revision' = s.revision::text OR link->>'revision' IS NULL
    ), associations AS (
        SELECT t.* FROM target_problems t WHERE (SELECT has_targets FROM source)
        UNION ALL
        SELECT o.* FROM observation_problems o WHERE NOT (SELECT has_targets FROM source)
        UNION ALL
        SELECT m.* FROM message_problems m WHERE NOT (SELECT has_targets FROM source)
            AND NOT EXISTS (SELECT 1 FROM observation_problems)
    )
    SELECT CASE WHEN count(*) > 0 AND bool_and(valid) AND count(DISTINCT problem_id) = 1
        THEN min(problem_id::text)::UUID ELSE NULL END FROM associations;
$$;

-- 현재 담당자 검사는 Spring이 수행한다. 여기서는 보호 증명과 현재 소유자·출처·문제 관계를 검사한다.
CREATE FUNCTION hops_image_staff_visible(image_id UUID, target_problem UUID, source_revision INT)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT EXISTS (
        SELECT 1 FROM inquiry_image_attachment_details a
        JOIN message m ON m.id = a.message_id JOIN inquiry i ON i.id = m.inquiry_id
        JOIN member owner ON owner.id = i.requester_member_id
        JOIN department d ON d.id = owner.department_id
        JOIN inquiry_problem p ON p.inquiry_id = i.id AND p.id = target_problem
        JOIN idempotency_key upload ON upload.operation_id = a.operation_id
        WHERE a.id = image_id AND m.revision = source_revision
          AND a.attachment_status = 'BOUND' AND hops_image_guard_accepted(a.privacy_guard_version)
          AND a.owner_member_id = owner.id AND owner.deleted_at IS NULL AND d.deleted_at IS NULL
          AND i.deleted_at IS NULL AND p.deleted_at IS NULL AND m.deleted_at IS NULL
          AND m.sender_type = 'USER' AND m.message_status = 'COMPLETED'
          AND upload.actor_member_id = owner.id AND upload.operation_state = 'SUCCEEDED'
          AND CASE WHEN EXISTS (SELECT 1 FROM image_attachment_problem_link_history h
                  WHERE h.attachment_id = a.id AND h.reason = 'USER_CONFIRMED')
              OR EXISTS (SELECT 1 FROM image_attachment_problem_link l WHERE l.attachment_id = a.id)
            THEN hops_image_disclosed(a.id, p.id, m.revision)
            ELSE hops_image_automatic_problem(a.id, m.revision) = p.id END
    );
$$;
