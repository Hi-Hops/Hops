import { afterEach, expect, it, vi } from 'vitest';
import * as commands from '@/shared/api/systemCommands';
import { ApiError } from '@/shared/api/client';
import { localError } from '@/shared/api/wire';
import { uploadDraftImage } from './imageUpload';

afterEach(() => {
  vi.restoreAllMocks();
});

it('F003-IMAGE-RETRY-01 만료된 업로드도 같은 파일을 유지하고 새 요청 키를 전송 전에 보존한다', async () => {
  const requestId = crypto.randomUUID();
  const attachmentId = crypto.randomUUID();
  const blob = new Blob(['masked'], { type: 'image/png' });
  Object.defineProperty(blob, 'arrayBuffer', {
    value: () => Promise.resolve(new Uint8Array([1, 2, 3]).buffer),
  });
  const renewed = vi.fn();
  const send = vi
    .spyOn(commands, 'sendSystemCommand')
    .mockRejectedValueOnce(
      new ApiError(410, localError('OPERATION_RESULT_EXPIRED', '확인 기간 만료')),
    )
    .mockImplementationOnce((command) => {
      expect(renewed).toHaveBeenCalledWith(command.body.requestId);
      return Promise.resolve({
        requestId: command.body.requestId,
        operationId: crypto.randomUUID(),
        state: 'SUCCEEDED',
        resource: { type: 'IMAGE_ATTACHMENT', id: attachmentId },
        error: null,
      });
    });
  await expect(
    uploadDraftImage({ blob, requestId, attempted: true, attachmentId: null }, renewed),
  ).resolves.toBe(attachmentId);
  expect(send.mock.calls[0]?.[0].body.requestId).toBe(requestId);
  expect(send.mock.calls[1]?.[0].body.requestId).not.toBe(requestId);
  expect(send.mock.calls[1]?.[0].body).toMatchObject({
    mediaType: 'image/png',
    dataBase64: 'AQID',
  });
  expect(renewed).toHaveBeenCalledOnce();
});

it('F003-IMAGE-RETRY-01 확인되지 않은 네트워크 오류에는 요청 키를 바꾸지 않는다', async () => {
  const requestId = crypto.randomUUID();
  const blob = new Blob(['masked'], { type: 'image/png' });
  Object.defineProperty(blob, 'arrayBuffer', {
    value: () => Promise.resolve(new Uint8Array([1]).buffer),
  });
  const renewed = vi.fn();
  const error = new ApiError(0, localError('NETWORK_ERROR', '연결 오류'));
  const send = vi.spyOn(commands, 'sendSystemCommand').mockRejectedValue(error);
  await expect(
    uploadDraftImage({ blob, requestId, attempted: true, attachmentId: null }, renewed),
  ).rejects.toBe(error);
  expect(send).toHaveBeenCalledOnce();
  expect(send.mock.calls[0]?.[0].body.requestId).toBe(requestId);
  expect(renewed).not.toHaveBeenCalled();
});

it('F003-CONTRACT 접수 중인 이미지는 같은 요청 키와 같은 가림 바이트로 다시 확인한다', async () => {
  const requestId = crypto.randomUUID();
  const attachmentId = crypto.randomUUID();
  const blob = new Blob(['masked'], { type: 'image/png' });
  Object.defineProperty(blob, 'arrayBuffer', {
    value: () => Promise.resolve(new Uint8Array([1, 2, 3]).buffer),
  });
  const send = vi
    .spyOn(commands, 'sendSystemCommand')
    .mockResolvedValueOnce({
      requestId,
      operationId: crypto.randomUUID(),
      state: 'PENDING',
      resource: null,
      error: null,
    })
    .mockResolvedValueOnce({
      requestId,
      operationId: crypto.randomUUID(),
      state: 'SUCCEEDED',
      resource: { type: 'IMAGE_ATTACHMENT', id: attachmentId },
      error: null,
    });
  await expect(
    uploadDraftImage({ blob, requestId, attempted: true, attachmentId: null }),
  ).resolves.toBe(attachmentId);
  expect(send).toHaveBeenCalledTimes(2);
  expect(send.mock.calls[0]?.[1]).toBe(true);
  expect(send.mock.calls[1]?.[1]).toBeUndefined();
  expect(send.mock.calls[0]?.[0]).toEqual(send.mock.calls[1]?.[0]);
  expect(send.mock.calls[1]?.[0].body).toMatchObject({
    requestId,
    mediaType: 'image/png',
    dataBase64: 'AQID',
  });
});
