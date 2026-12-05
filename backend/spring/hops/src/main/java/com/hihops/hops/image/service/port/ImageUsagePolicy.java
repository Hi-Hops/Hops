package com.hihops.hops.image.service.port;

import java.time.Duration;
import java.util.UUID;

import com.hihops.hops.image.domain.ImagePurpose;

/** 사용처가 등록하는 미사용 이미지 보관 정책. 클라이언트 입력으로 선택하지 않는다. */
public interface ImageUsagePolicy {
    ImagePurpose purpose();
    Duration unboundTtl();

    /** 이미지 예약과 같은 거래에서 사용처의 연결 메타데이터를 등록한다. */
    default void onReserved(UUID imageId) { }
}
