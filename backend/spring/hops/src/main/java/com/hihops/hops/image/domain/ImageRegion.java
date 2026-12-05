package com.hihops.hops.image.domain;

/** 이미지 안에서 덮어쓸 불투명 사각형의 좌표. */
public record ImageRegion(int x, int y, int width, int height) { }
