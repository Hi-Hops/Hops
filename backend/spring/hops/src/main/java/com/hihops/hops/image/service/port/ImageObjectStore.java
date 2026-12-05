package com.hihops.hops.image.service.port;

import java.util.UUID;

import org.jspecify.annotations.Nullable;

import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.dto.ImageVersionCursor;

/** 이미지의 업무 권한·가림은 호출자가 검사하며 저장 방식은 서버 설정으로 선택한다. */
public interface ImageObjectStore {
    enum SaveResult { STORED, CONFLICT, UNKNOWN }
    record VersionPage(int deletedVersions, @Nullable ImageVersionCursor next) { }

    SaveResult putOrVerify(UUID id, byte[] png);
    /** @throws ImageStorageException 저장소 오류 또는 무결성을 확인할 수 없는 응답 */
    byte[] get(UUID id);
    VersionPage deleteVersionPage(UUID id, @Nullable ImageVersionCursor cursor);
}
