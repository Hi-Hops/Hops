package com.hihops.hops.inquiry.support;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

/** 문의 통합 검사의 이미지 원장·메시지 연결 합성 데이터. */
public final class InquiryImageFixtures {
    private InquiryImageFixtures() {
    }

    public static void bound(JdbcTemplate jdbc, UUID image, UUID owner, UUID operation, String inputDigest,
            String contentDigest, int size, UUID message) {
        jdbc.update("""
                INSERT INTO image_asset (id, owner_member_id, operation_id, purpose, input_sha256,
                    content_sha256, byte_size, image_status)
                VALUES (?, ?, ?, 'INQUIRY_ATTACHMENT', ?, ?, ?, 'BOUND')
                """, image, owner, operation, inputDigest, contentDigest, size);
        jdbc.update("INSERT INTO inquiry_image_attachment (id, message_id, message_position) VALUES (?, ?, 0)",
                image, message);
    }
}
