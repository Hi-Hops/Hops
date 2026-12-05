package com.hihops.hops.image.service.port;

import com.hihops.hops.image.domain.ImagePurpose;

/** 업무별 처리를 명시적으로 등록한다. 공통 모듈은 구체적인 업무 정책을 참조하지 않는다. */
public interface ImageProcessingPolicy {
    ImagePurpose purpose();
    String version();
    byte[] process(byte[] input);
}
