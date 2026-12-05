package com.hihops.hops.agent.repository;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.hihops.hops.agent.dto.AiRunRequest.InputImageObservation;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class ImageEvidenceRepository {
    private final JdbcTemplate jdbc;

    public boolean stillConfirmed(UUID inquiryId, UUID problemId, InputImageObservation item) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM image_observation o
                    WHERE o.id = ? AND hops_observation_matches(?, o.id, o.observation_revision,
                        ?, ?, ?, ?, ?, 'CONFIRMED', true)
                )
                """, Boolean.class, item.observationId(), inquiryId, item.attachmentId(), item.messageId(),
                item.messageRevision(), problemId, item.text()));
    }

    public boolean matches(UUID inquiry, InputImageObservation item, boolean staff) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT hops_observation_matches(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Boolean.class, inquiry, item.observationId(), item.observationRevision(), item.attachmentId(),
                item.messageId(), item.messageRevision(), item.problemId(), item.text(), item.state(), staff));
    }
}
