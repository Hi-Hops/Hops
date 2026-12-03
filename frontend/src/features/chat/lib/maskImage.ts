export type ImageMask = { x: number; y: number; width: number; height: number };

const maxBytes = 5 * 1024 * 1024;
const maxDimension = 8192;
const maxPixels = 16_000_000;
const maxOutputDimension = 2560;
const maxOutputPixels = 4_000_000;

/** 이미지는 브라우저 메모리에서만 읽고, 가린 픽셀을 새 PNG에 그려 원본 메타데이터를 전달하지 않는다. */
export async function maskImage(file: File, masks: readonly ImageMask[]): Promise<Blob> {
  if (!['image/png', 'image/jpeg'].includes(file.type) || file.size === 0 || file.size > maxBytes)
    throw new Error('PNG 또는 JPEG 이미지를 5MB 이하로 선택해 주세요.');
  const bitmap = await createImageBitmap(file);
  try {
    if (
      !bitmap.width ||
      !bitmap.height ||
      bitmap.width > maxDimension ||
      bitmap.height > maxDimension ||
      bitmap.width * bitmap.height > maxPixels
    )
      throw new Error('이미지의 가로·세로 크기가 허용 범위를 넘었어요.');
    // 가림 좌표는 선택한 원본 기준으로 먼저 검증한다.
    for (const mask of masks) {
      const { x, y, width, height } = mask;
      if (
        ![x, y, width, height].every(Number.isFinite) ||
        x < 0 ||
        y < 0 ||
        x >= bitmap.width ||
        y >= bitmap.height ||
        width <= 0 ||
        height <= 0 ||
        x + width > bitmap.width ||
        y + height > bitmap.height
      )
        throw new Error('이미지 가림 영역을 다시 지정해 주세요.');
    }
    const canvas = document.createElement('canvas');
    let scale = Math.min(
      1,
      maxOutputDimension / Math.max(bitmap.width, bitmap.height),
      Math.sqrt(maxOutputPixels / (bitmap.width * bitmap.height)),
    );
    try {
      for (let attempt = 0; attempt < 3; attempt++) {
        canvas.width = Math.max(1, Math.floor(bitmap.width * scale));
        canvas.height = Math.max(1, Math.floor(bitmap.height * scale));
        const context = canvas.getContext('2d');
        if (!context) throw new Error('이미지 가림 처리를 시작하지 못했어요.');
        context.fillStyle = '#ffffff';
        context.fillRect(0, 0, canvas.width, canvas.height);
        context.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
        context.fillStyle = '#000000';
        const sx = canvas.width / bitmap.width;
        const sy = canvas.height / bitmap.height;
        for (const { x, y, width, height } of masks) {
          const left = Math.floor(x * sx);
          const top = Math.floor(y * sy);
          const right = Math.min(canvas.width, Math.max(left + 1, Math.ceil((x + width) * sx)));
          const bottom = Math.min(canvas.height, Math.max(top + 1, Math.ceil((y + height) * sy)));
          context.fillRect(left, top, right - left, bottom - top);
        }
        const blob = await new Promise<Blob>((resolve, reject) => {
          canvas.toBlob((result) => {
            if (result?.type !== 'image/png' || !result.size) {
              reject(new Error('이미지를 PNG로 변환하지 못했어요.'));
              return;
            }
            resolve(result);
          }, 'image/png');
        });
        if (blob.size <= maxBytes) return blob;
        scale *= Math.min(0.8, Math.sqrt(maxBytes / blob.size) * 0.9);
      }
      throw new Error('이미지를 5MB 이하로 만들지 못했어요. 더 작은 이미지를 선택해 주세요.');
    } finally {
      canvas.width = canvas.height = 0;
    }
  } finally {
    bitmap.close();
  }
}
