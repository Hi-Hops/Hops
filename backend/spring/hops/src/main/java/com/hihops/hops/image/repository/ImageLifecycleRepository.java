package com.hihops.hops.image.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/** 만료·객체 정리의 DB 상태만 관리한다. 외부 저장소를 호출하지 않는다. */
@Repository
@RequiredArgsConstructor
public class ImageLifecycleRepository {
    private static final int BATCH_SIZE = 1000;
    private final JdbcTemplate jdbc;

    public int expireUnboundBatch() {
        return jdbc.update("""
                WITH candidates AS (
                    SELECT a.id FROM image_asset a
                    WHERE (a.image_status = 'READY' AND a.expires_at <= clock_timestamp())
                        OR (a.image_status = 'PENDING'
                            AND (a.upload_lease_until IS NULL OR a.upload_lease_until <= clock_timestamp())
                            AND EXISTS (SELECT 1 FROM idempotency_key k WHERE k.operation_id = a.operation_id
                                AND k.expires_at <= clock_timestamp()))
                    ORDER BY a.created_at, a.id
                    LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE image_asset a SET image_status = 'EXPIRED', expires_at = NULL,
                    upload_lease_token = NULL, upload_lease_until = NULL
                FROM candidates c
                WHERE a.id = c.id AND a.image_status IN ('READY', 'PENDING')
                """, BATCH_SIZE);
    }

    public boolean eligibleForCleanup(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM image_asset
                    WHERE id = ? AND image_status = 'EXPIRED')
                """, Boolean.class, id));
    }

    public Optional<UUID> nextExpired(@Nullable UUID after) {
        List<UUID> ids = after == null
                ? jdbc.queryForList("SELECT id FROM image_asset WHERE image_status='EXPIRED' AND object_cleaned_at IS NULL ORDER BY id LIMIT 1", UUID.class)
                : jdbc.queryForList("SELECT id FROM image_asset WHERE image_status='EXPIRED' AND object_cleaned_at IS NULL AND id > ? ORDER BY id LIMIT 1", UUID.class, after);
        return ids.stream().findFirst();
    }

    public void markCleaned(UUID id) {
        jdbc.update("UPDATE image_asset SET object_cleaned_at = clock_timestamp() "
                + "WHERE id = ? AND image_status = 'EXPIRED' AND object_cleaned_at IS NULL", id);
    }
}
