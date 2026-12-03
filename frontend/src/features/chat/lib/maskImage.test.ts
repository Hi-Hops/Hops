import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { maskImage } from './maskImage';

describe('maskImage', () => {
  const close = vi.fn();
  const drawImage = vi.fn();
  const fillRect = vi.fn();
  const context = { drawImage, fillRect, fillStyle: '' };
  const encode = vi.fn((callback: BlobCallback) => {
    callback(new Blob(['masked'], { type: 'image/png' }));
  });

  beforeEach(() => {
    vi.stubGlobal(
      'createImageBitmap',
      vi.fn().mockResolvedValue({ width: 100, height: 60, close }),
    );
    context.fillStyle = '';
    vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(
      context as unknown as CanvasRenderingContext2D,
    );
    encode.mockClear();
    vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation(encode);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    close.mockClear();
    drawImage.mockClear();
    fillRect.mockClear();
  });

  it('원본 이미지를 그리고 지정 영역 전체를 불투명하게 가린 뒤 새 PNG를 만든다', async () => {
    const file = new File(['original'], 'image.jpg', { type: 'image/jpeg' });
    const result = await maskImage(file, [{ x: 1.2, y: 2.4, width: 4, height: 5 }]);
    expect(drawImage).toHaveBeenCalledOnce();
    expect(fillRect).toHaveBeenCalledWith(1, 2, 5, 6);
    expect(context.fillStyle).toBe('#000000');
    expect(encode).toHaveBeenCalledWith(expect.any(Function), 'image/png');
    expect(result.type).toBe('image/png');
    expect(close).toHaveBeenCalledOnce();
  });

  it('이미지 밖 가림 영역은 출력하지 않는다', async () => {
    const file = new File(['original'], 'image.png', { type: 'image/png' });
    await expect(maskImage(file, [{ x: 99, y: 1, width: 2, height: 1 }])).rejects.toThrow();
    expect(encode).not.toHaveBeenCalled();
    expect(close).toHaveBeenCalledOnce();
  });

  it('매우 작은 양의 영역도 최소 한 픽셀을 가린다', async () => {
    const file = new File(['original'], 'image.png', { type: 'image/png' });
    await maskImage(file, [{ x: 10, y: 20, width: Number.MIN_VALUE, height: Number.MIN_VALUE }]);
    expect(fillRect).toHaveBeenCalledWith(10, 20, 1, 1);
  });

  it('지원하지 않는 형식과 빈 파일은 디코딩 전에 거부한다', async () => {
    await expect(
      maskImage(new File(['x'], 'image.svg', { type: 'image/svg+xml' }), []),
    ).rejects.toThrow();
    await expect(maskImage(new File([], 'image.png', { type: 'image/png' }), [])).rejects.toThrow();
    expect(createImageBitmap).not.toHaveBeenCalled();
  });

  it('큰 사진을 서버 픽셀 상한 안으로 축소하고 가림 좌표도 같은 비율로 변환한다', async () => {
    const bitmap = { width: 4000, height: 4000, close };
    vi.mocked(createImageBitmap).mockResolvedValue(bitmap);
    await maskImage(new File(['photo'], 'photo.jpg', { type: 'image/jpeg' }), [
      { x: 100, y: 200, width: 400, height: 100 },
    ]);
    expect(drawImage).toHaveBeenCalledWith(bitmap, 0, 0, 2000, 2000);
    expect(fillRect).toHaveBeenCalledWith(50, 100, 200, 50);
  });

  it('PNG가 전송 상한을 넘으면 원본에서 더 작게 다시 그리고 인코딩한다', async () => {
    encode.mockImplementationOnce((callback) => {
      callback(new Blob([new Uint8Array(6 * 1024 * 1024)], { type: 'image/png' }));
    });
    const result = await maskImage(new File(['photo'], 'photo.jpg', { type: 'image/jpeg' }), []);
    expect(encode).toHaveBeenCalledTimes(2);
    expect(drawImage).toHaveBeenLastCalledWith(expect.anything(), 0, 0, 80, 48);
    expect(result.size).toBeLessThanOrEqual(5 * 1024 * 1024);
    expect(close).toHaveBeenCalledOnce();
  });

  it('반복 인코딩으로도 상한을 맞추지 못하면 횟수를 제한하고 비트맵을 해제한다', async () => {
    const oversized = new Blob([new Uint8Array(6 * 1024 * 1024)], { type: 'image/png' });
    encode.mockImplementation((callback) => {
      callback(oversized);
    });
    await expect(
      maskImage(new File(['photo'], 'photo.jpg', { type: 'image/jpeg' }), []),
    ).rejects.toThrow('5MB');
    expect(encode).toHaveBeenCalledTimes(3);
    expect(close).toHaveBeenCalledOnce();
    encode.mockImplementation((callback) => {
      callback(new Blob(['masked'], { type: 'image/png' }));
    });
  });
});
