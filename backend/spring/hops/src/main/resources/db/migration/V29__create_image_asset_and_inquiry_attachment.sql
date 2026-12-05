-- 이미지 원장·문의 연결의 최종 구조. 이미지 바이트는 객체 저장소에서 관리한다.
CREATE TABLE image_asset (
    id UUID PRIMARY KEY,
    owner_member_id UUID NOT NULL REFERENCES member(id),
    operation_id UUID NOT NULL UNIQUE REFERENCES idempotency_key(operation_id),
    purpose VARCHAR(30) NOT NULL CHECK (purpose IN ('INQUIRY_ATTACHMENT', 'PROFILE')),
    media_type VARCHAR(30) NOT NULL DEFAULT 'image/png' CHECK (media_type = 'image/png'),
    input_sha256 VARCHAR(64) NOT NULL CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    content_sha256 VARCHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    byte_size INT NOT NULL CHECK (byte_size BETWEEN 1 AND 8388608),
    image_status VARCHAR(30) NOT NULL,
    processing_version VARCHAR(40),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ,
    object_cleaned_at TIMESTAMPTZ,
    upload_lease_token UUID,
    upload_lease_until TIMESTAMPTZ,
    CONSTRAINT uk_image_asset_purpose UNIQUE (id, purpose),
    CONSTRAINT ck_image_asset_state CHECK (
        (image_status = 'PENDING' AND expires_at IS NULL AND object_cleaned_at IS NULL)
        OR (image_status = 'READY' AND expires_at IS NOT NULL AND object_cleaned_at IS NULL)
        OR (image_status = 'BOUND' AND expires_at IS NULL AND object_cleaned_at IS NULL)
        OR (image_status = 'EXPIRED' AND expires_at IS NULL)
    ),
    CONSTRAINT ck_image_asset_upload_lease CHECK (
        (upload_lease_token IS NULL AND upload_lease_until IS NULL)
        OR (image_status = 'PENDING' AND upload_lease_token IS NOT NULL AND upload_lease_until IS NOT NULL)
    )
);

-- 문의 연결은 파일 원장을 참조한다. 다른 용도의 이미지는 연결할 수 없다.
CREATE TABLE inquiry_image_attachment (
    id UUID NOT NULL,
    message_id UUID CONSTRAINT image_attachment_message_id_fkey REFERENCES message(id),
    message_position INT,
    link_revision INT NOT NULL DEFAULT 0,
    analysis_revision INT NOT NULL DEFAULT 0,
    image_purpose VARCHAR(30) GENERATED ALWAYS AS ('INQUIRY_ATTACHMENT') STORED,
    CONSTRAINT image_attachment_pkey PRIMARY KEY (id),
    CONSTRAINT ck_image_attachment_link_revision CHECK (link_revision >= 0),
    CONSTRAINT ck_inquiry_image_analysis_revision CHECK (analysis_revision >= 0),
    CONSTRAINT fk_inquiry_image_asset FOREIGN KEY (id, image_purpose)
        REFERENCES image_asset(id, purpose) ON DELETE CASCADE,
    CONSTRAINT ck_inquiry_image_binding CHECK (
        (message_id IS NULL AND message_position IS NULL AND link_revision = 0 AND analysis_revision = 0)
        OR (message_id IS NOT NULL AND message_position BETWEEN 0 AND 4 AND message_position IS NOT NULL)
    ),
    CONSTRAINT uk_image_attachment_message_position UNIQUE (message_id, message_position)
);

CREATE INDEX idx_image_attachment_message ON inquiry_image_attachment(message_id) WHERE message_id IS NOT NULL;

CREATE INDEX idx_image_asset_owner ON image_asset(owner_member_id, created_at);
CREATE INDEX idx_image_asset_expiry ON image_asset(expires_at) WHERE image_status = 'READY';
CREATE INDEX idx_image_asset_uncleaned ON image_asset(id)
    WHERE image_status = 'EXPIRED' AND object_cleaned_at IS NULL;

-- 문의 조회·행 잠금용 결합 모델. 원장 데이터는 복제하지 않으며 쓰기는 각 소유 테이블로 수행한다.
CREATE VIEW inquiry_image_attachment_details AS
SELECT a.id, a.owner_member_id, a.operation_id, a.input_sha256, a.content_sha256, a.byte_size,
    a.image_status AS attachment_status, b.message_id, b.message_position, b.link_revision,
    a.created_at, a.expires_at, b.analysis_revision, a.processing_version AS privacy_guard_version,
    a.object_cleaned_at
FROM image_asset a JOIN inquiry_image_attachment b ON b.id = a.id
WHERE a.purpose = 'INQUIRY_ATTACHMENT';

CREATE INDEX idx_image_asset_pending_expiry ON image_asset(created_at, id)
    WHERE image_status = 'PENDING';
