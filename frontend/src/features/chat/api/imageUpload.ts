import { savedResource, sendSystemCommand } from '@/shared/api/systemCommands';
import { ApiError } from '@/shared/api/client';
import type { DraftImage } from '../model/systemDraftStore';

/** 확인된 PNG만 메모리에서 인코딩한다. 재시도에는 같은 바이트와 요청 키를 사용한다. */
export async function uploadDraftImage(
  image: DraftImage,
  onRequestRenewed?: (requestId: string) => void,
): Promise<string> {
  const bytes = new Uint8Array(await image.blob.arrayBuffer());
  const chunks: string[] = [];
  for (let i = 0; i < bytes.length; i += 32768) {
    chunks.push(String.fromCharCode(...bytes.subarray(i, i + 32768)));
  }
  let command = {
    path: '/api/v2/image-attachments',
    expectedResource: { type: 'IMAGE_ATTACHMENT' },
    body: { requestId: image.requestId, mediaType: 'image/png', dataBase64: btoa(chunks.join('')) },
  };
  async function upload(confirm: boolean) {
    let receipt = await sendSystemCommand(command, confirm);
    if (confirm && (receipt.state === 'PENDING' || receipt.state === 'UNKNOWN')) {
      receipt = await sendSystemCommand(command);
    }
    return savedResource(receipt, 'IMAGE_ATTACHMENT').id;
  }
  try {
    return await upload(image.attempted);
  } catch (error) {
    if (
      !(error instanceof ApiError) ||
      error.status !== 410 ||
      error.body.code !== 'OPERATION_RESULT_EXPIRED' ||
      !onRequestRenewed
    )
      throw error;
    // 메시지 전송 전의 미결합 업로드만 새로 접수한다. 파일은 유지하고 새 키는 전송 전에 보존한다.
    command = { ...command, body: { ...command.body, requestId: crypto.randomUUID() } };
    onRequestRenewed(command.body.requestId);
    return upload(false);
  }
}
