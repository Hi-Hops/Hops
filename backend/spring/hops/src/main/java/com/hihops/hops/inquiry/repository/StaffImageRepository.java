package com.hihops.hops.inquiry.repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class StaffImageRepository {
    private final NamedParameterJdbcTemplate jdbc;

    // 현재 보호 증명과 단일 문제 관계를 검사한다. 과거의 명시적 공개·철회 이력도 보존한다.
    private static final String LINKED = """
            FROM inquiry_image_attachment_details a
            JOIN message m ON m.id = a.message_id
            JOIN inquiry i ON i.id = m.inquiry_id
            WHERE m.inquiry_id = :inquiryId
              AND hops_image_staff_visible(a.id, :problemId, m.revision)
            """;

    // 내용 조회 전후에 같은 관계를 보는지 비교한다. 문제 구간 외의 원문이나 바이트는 포함하지 않는다.
    private static final String ACCESS_REVISION = """
            jsonb_build_array(a.link_revision, a.analysis_revision, m.revision,
                i.version, i.result_revision, i.current_run_id, m.payload->'problemLinks',
                (SELECT jsonb_agg(jsonb_build_array(o.id, o.observation_revision, o.problem_id, o.run_id, o.observation_state)
                    ORDER BY o.id) FROM image_observation o WHERE o.attachment_id = a.id
                    AND o.source_message_id = m.id AND o.source_revision = m.revision))::text AS access_revision
            """;

    public List<LinkedRef> list(UUID inquiryId, UUID problemId) {
        return jdbc.query("SELECT a.id, a.byte_size, " + ACCESS_REVISION + LINKED
                + " ORDER BY m.sequence_no, a.message_position",
                Map.of("inquiryId", inquiryId, "problemId", problemId),
                (rs, row) -> new LinkedRef(rs.getObject("id", UUID.class), rs.getInt("byte_size"),
                        rs.getString("access_revision")));
    }

    public Optional<ContentRef> readable(UUID inquiryId, UUID problemId, UUID attachmentId) {
        return jdbc.query("SELECT a.content_sha256, a.byte_size, " + ACCESS_REVISION + LINKED
                + " AND a.id = :attachmentId",
                Map.of("inquiryId", inquiryId, "problemId", problemId, "attachmentId", attachmentId),
                (rs, row) -> new ContentRef(rs.getString("content_sha256"), rs.getInt("byte_size"),
                        rs.getString("access_revision"))).stream().findFirst();
    }

    public record LinkedRef(UUID id, int byteSize, String accessRevision) { }
    public record ContentRef(String digest, int size, String accessRevision) { }

}
