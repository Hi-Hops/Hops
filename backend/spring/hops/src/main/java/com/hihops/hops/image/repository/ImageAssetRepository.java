package com.hihops.hops.image.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.image.domain.ImageAsset;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.domain.ImageState;

import lombok.RequiredArgsConstructor;

/** 이미지 원장의 등록·조회·조건부 상태 변경. 호출자의 짧은 거래에 참여한다. */
@Repository
@RequiredArgsConstructor
public class ImageAssetRepository {
    private final JdbcTemplate jdbc;

    public void reserve(UUID imageId, UUID owner, UUID operation, ImagePurpose purpose, String inputDigest,
            String contentDigest, int size, String processingVersion) {
        jdbc.update("""
                INSERT INTO image_asset (id, owner_member_id, operation_id, purpose, input_sha256, content_sha256,
                                              byte_size, image_status, processing_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
                """, imageId, owner, operation, purpose.name(), inputDigest, contentDigest, size, processingVersion);
    }

    public boolean markReady(UUID imageId, UUID owner, UUID operation, ImagePurpose purpose, String inputDigest,
            String contentDigest, int size, Instant expiresAt, UUID leaseToken) {
        return jdbc.update("""
                UPDATE image_asset SET image_status = 'READY', expires_at = ?,
                    upload_lease_token = NULL, upload_lease_until = NULL
                WHERE id = ? AND owner_member_id = ? AND operation_id = ? AND purpose = ? AND image_status = 'PENDING'
                  AND input_sha256 = ? AND content_sha256 = ? AND byte_size = ?
                  AND upload_lease_token = ? AND upload_lease_until > clock_timestamp()
                """, Timestamp.from(expiresAt), imageId, owner, operation, purpose.name(),
                inputDigest, contentDigest, size, leaseToken) == 1;
    }

    /** 같은 이미지의 동시 저장을 막고, 중단된 시도는 2분 뒤 다른 시도가 이어받게 한다. */
    public boolean acquireUpload(UUID imageId, UUID owner, UUID operation, UUID leaseToken) {
        return jdbc.update("""
                UPDATE image_asset a
                SET upload_lease_token = ?, upload_lease_until = clock_timestamp() + interval '2 minutes'
                WHERE a.id = ? AND a.owner_member_id = ? AND a.operation_id = ? AND a.image_status = 'PENDING'
                  AND (a.upload_lease_until IS NULL OR a.upload_lease_until <= clock_timestamp())
                  AND EXISTS (SELECT 1 FROM idempotency_key k WHERE k.operation_id = a.operation_id
                      AND k.operation_state = 'PENDING' AND k.expires_at > clock_timestamp())
                """, leaseToken, imageId, owner, operation) == 1;
    }

    public void finishUpload(UUID imageId, UUID leaseToken) {
        jdbc.update("""
                UPDATE image_asset SET upload_lease_token = NULL, upload_lease_until = NULL
                WHERE id = ? AND upload_lease_token = ?
                """, imageId, leaseToken);
        // 만료 뒤 늦게 끝난 저장도 다시 순회한다. 이미 완료된 객체 정리 기록에 기대지 않는다.
        jdbc.update("UPDATE image_asset SET object_cleaned_at = NULL WHERE id = ? AND image_status = 'EXPIRED'", imageId);
    }

    public Optional<ImageAsset> findOwned(UUID ownerId, UUID imageId) {
        return jdbc.query("""
                SELECT a.id, a.owner_member_id, a.purpose, a.image_status, a.media_type, a.byte_size,
                    a.created_at, a.expires_at
                FROM image_asset a
                JOIN member owner ON owner.id = a.owner_member_id
                JOIN department d ON d.id = owner.department_id
                WHERE a.id = ? AND a.owner_member_id = ? AND owner.deleted_at IS NULL AND d.deleted_at IS NULL
                """, (rs, row) -> new ImageAsset(rs.getObject("id", UUID.class), rs.getObject("owner_member_id", UUID.class),
                        ImagePurpose.valueOf(rs.getString("purpose")), ImageState.valueOf(rs.getString("image_status")),
                        rs.getString("media_type"), rs.getInt("byte_size"), rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("expires_at") == null ? null : rs.getTimestamp("expires_at").toInstant()),
                imageId, ownerId).stream().findFirst();
    }

    public boolean claim(UUID ownerId, UUID imageId, ImagePurpose purpose) {
        return jdbc.update("""
                UPDATE image_asset SET image_status = 'BOUND', expires_at = NULL
                WHERE id = ? AND owner_member_id = ? AND purpose = ?
                  AND image_status = 'READY' AND expires_at > clock_timestamp()
                """, imageId, ownerId, purpose.name()) == 1;
    }

    public boolean owned(UUID ownerId, UUID imageId, ImagePurpose purpose) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM image_asset WHERE id = ? AND owner_member_id = ? AND purpose = ?)
                """, Boolean.class, imageId, ownerId, purpose.name()));
    }
}
