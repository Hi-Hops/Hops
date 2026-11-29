package com.hihops.hops.inquiry.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

public record ImageAttachmentMetadata(UUID id, String state, String mediaType, int byteSize, Instant createdAt,
            @Nullable Instant expiresAt, @Nullable UUID messageId, int linkRevision, List<UUID> problemIds,
            int analysisRevision, List<UUID> analysisProblemIds) { }
