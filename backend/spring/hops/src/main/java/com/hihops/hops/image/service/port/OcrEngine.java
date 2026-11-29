package com.hihops.hops.image.service.port;

/** 이미지에서 위치를 포함하는 OCR 결과를 얻는 외부 실행 경계. */
@FunctionalInterface
public interface OcrEngine {
    /** 실행기와 결과 파서가 함께 지키는 OCR 출력 상한(1 MiB). */
    int MAX_OUTPUT_BYTES = 1024 * 1024;

    byte[] read(byte[] image) throws Exception;
}
