import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useSession } from '@/features/auth';
import * as commands from '@/shared/api/systemCommands';
import * as chatApi from '../api/systemChatApi';
import * as upload from '../api/imageUpload';
import { useSystemDrafts } from '../model/systemDraftStore';
import { SystemMessageComposer } from './SystemMessageComposer';
import type { ChatMessage, InquiryResult } from '@/shared/api/types/hopsSystem1';
import { ApiError } from '@/shared/api/client';

vi.mock('./ImageAttachmentEditor', () => ({
  ImageAttachmentEditor: ({
    onReady,
    onInvalidate,
    onSelectionChange,
    disabled,
    maxImages,
  }: {
    onReady: (images: Blob[]) => void;
    onInvalidate: () => void;
    onSelectionChange: (count: number) => void;
    disabled: boolean;
    maxImages: number;
  }) => (
    <button
      type="button"
      disabled={disabled}
      data-max-images={maxImages}
      onClick={() => {
        onInvalidate();
        onSelectionChange(2);
        onReady([new Blob(['redacted-a']), new Blob(['redacted-b'])]);
      }}
    >
      가림 확인 테스트
    </button>
  ),
}));

const actor = crypto.randomUUID();
beforeEach(() => {
  vi.stubEnv('VITE_CHAT_IMAGE_ATTACHMENTS', 'true');
  useSession.setState({
    user: {
      id: actor,
      name: '테스트',
      employeeNo: 'TEST',
      roles: [],
      primarySystemIds: [],
      department: { id: crypto.randomUUID(), code: 'TEST', name: '테스트' },
    },
  });
  vi.spyOn(chatApi, 'getChatSystems').mockResolvedValue([]);
});
afterEach(() => {
  cleanup();
  useSystemDrafts.getState().clear();
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
});

it('이미지 선택 후 추가 체크 없이 이미지 단독 문의를 보내며 공개를 자동 동의하지 않는다', async () => {
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  const uploadImage = vi
    .spyOn(upload, 'uploadDraftImage')
    .mockResolvedValueOnce(ids[0] ?? '')
    .mockResolvedValueOnce(ids[1] ?? '');
  const send = vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
    Promise.resolve({
      requestId: command.body.requestId,
      operationId: crypto.randomUUID(),
      state: 'SUCCEEDED',
      resource: { type: 'INQUIRY', id: crypto.randomUUID() },
      error: null,
    }),
  );
  const user = userEvent.setup();
  render(
    <QueryClientProvider client={new QueryClient()}>
      <SystemMessageComposer onStored={vi.fn()} />
    </QueryClientProvider>,
  );
  await user.click(screen.getByRole('button', { name: '가림 확인 테스트' }));
  expect(uploadImage).not.toHaveBeenCalled();
  expect(
    screen.queryByRole('checkbox', { name: /담당자에게 첨부 이미지도 공유/ }),
  ).not.toBeInTheDocument();
  expect(screen.getByRole('button', { name: '질문하기 ↑' })).toBeEnabled();
  await user.click(screen.getByRole('button', { name: '질문하기 ↑' }));
  await waitFor(() => {
    expect(send).toHaveBeenCalledTimes(1);
  });
  expect(send.mock.calls[0]?.[0].body.content).toBe('');
  expect(send.mock.calls[0]?.[0].body.attachmentIds).toEqual(ids);
  expect(send.mock.calls[0]?.[0].body.discloseAttachmentIds).toBeUndefined();
});

it('F003-CONTRACT 부분 실패 후 같은 이미지 요청을 확인하고 한 번 저장된 이미지는 다시 올리지 않는다', async () => {
  const firstId = crypto.randomUUID();
  const secondId = crypto.randomUUID();
  const inquiryId = crypto.randomUUID();
  const imageUpload = vi
    .spyOn(upload, 'uploadDraftImage')
    .mockResolvedValueOnce(firstId)
    .mockRejectedValueOnce(new Error('연결 실패'))
    .mockResolvedValueOnce(secondId);
  const send = vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
    Promise.resolve({
      requestId: command.body.requestId,
      operationId: crypto.randomUUID(),
      state: 'SUCCEEDED',
      resource: { type: 'INQUIRY', id: inquiryId },
      error: null,
    }),
  );
  const stored = vi.fn();
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const user = userEvent.setup();
  const view = render(
    <QueryClientProvider client={client}>
      <SystemMessageComposer onStored={stored} />
    </QueryClientProvider>,
  );
  await user.type(screen.getByRole('textbox', { name: '문의 내용' }), '화면 오류');
  await user.click(screen.getByRole('button', { name: '가림 확인 테스트' }));

  await user.click(screen.getByRole('button', { name: '질문하기 ↑' }));
  const retry = await screen.findByRole('button', { name: '이미지 업로드 다시 시도' });
  expect(screen.getByRole('textbox', { name: '문의 내용' })).toHaveValue('화면 오류');
  expect(send).not.toHaveBeenCalled();
  const secondRequest = imageUpload.mock.calls[1]?.[0].requestId;
  expect(retry).toBeEnabled();
  view.unmount();
  render(
    <QueryClientProvider client={client}>
      <SystemMessageComposer onStored={stored} />
    </QueryClientProvider>,
  );
  await user.click(screen.getByRole('button', { name: '이미지 업로드 다시 시도' }));
  await waitFor(() => {
    expect(stored).toHaveBeenCalledWith(inquiryId);
  });
  expect(imageUpload).toHaveBeenCalledTimes(3);
  expect(imageUpload.mock.calls[2]?.[0]).toMatchObject({
    requestId: secondRequest,
    attempted: true,
  });
  expect(send.mock.calls[0]?.[0].body.attachmentIds).toEqual([firstId, secondId]);
  expect(useSystemDrafts.getState().images[`${actor}:new`]).toEqual([]);
});

it('F003-IMAGE-RETRY-01 갱신한 업로드 요청 키는 실패·화면 재진입 뒤에도 유지한다', async () => {
  const renewedRequestId = crypto.randomUUID();
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  const inquiryId = crypto.randomUUID();
  const imageUpload = vi
    .spyOn(upload, 'uploadDraftImage')
    .mockImplementationOnce((_image, renew) => {
      renew?.(renewedRequestId);
      return Promise.reject(new Error('연결 중단'));
    })
    .mockResolvedValueOnce(ids[0] ?? '')
    .mockResolvedValueOnce(ids[1] ?? '');
  vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
    Promise.resolve({
      requestId: command.body.requestId,
      operationId: crypto.randomUUID(),
      state: 'SUCCEEDED',
      resource: { type: 'INQUIRY', id: inquiryId },
      error: null,
    }),
  );
  const stored = vi.fn();
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const user = userEvent.setup();
  const view = render(
    <QueryClientProvider client={client}>
      <SystemMessageComposer onStored={stored} />
    </QueryClientProvider>,
  );
  await user.click(screen.getByRole('button', { name: '가림 확인 테스트' }));
  await user.click(screen.getByRole('button', { name: '질문하기 ↑' }));
  await screen.findByRole('button', { name: '이미지 업로드 다시 시도' });
  view.unmount();
  render(
    <QueryClientProvider client={client}>
      <SystemMessageComposer onStored={stored} />
    </QueryClientProvider>,
  );
  await user.click(screen.getByRole('button', { name: '이미지 업로드 다시 시도' }));
  await waitFor(() => {
    expect(stored).toHaveBeenCalledWith(inquiryId);
  });
  expect(imageUpload.mock.calls[1]?.[0]).toMatchObject({
    requestId: renewedRequestId,
    attempted: true,
  });
});

it.each(['', '추가 화면'])(
  'F003-CONTRACT 후속 메시지 %s에도 확인한 이미지 순서와 현재 문의 버전을 보낸다',
  async (content) => {
    const ids = [crypto.randomUUID(), crypto.randomUUID()];
    vi.spyOn(upload, 'uploadDraftImage')
      .mockResolvedValueOnce(ids[0] ?? '')
      .mockResolvedValueOnce(ids[1] ?? '');
    const inquiry: InquiryResult = {
      id: crypto.randomUUID(),
      inquiryNumber: 'INQ-TEST',
      inquiryVersion: 7,
      status: 'IN_PROGRESS',
      problems: [],
      currentRun: null,
      pendingTargetMessageIds: [],
      resultRevision: 1,
      createdAt: '2026-11-08T00:00:00Z',
      updatedAt: '2026-11-08T00:00:00Z',
    };
    const send = vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
      Promise.resolve({
        requestId: command.body.requestId,
        operationId: crypto.randomUUID(),
        state: 'SUCCEEDED',
        resource: { type: 'INQUIRY', id: inquiry.id },
        error: null,
      }),
    );
    const stored = vi.fn();
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const user = userEvent.setup();
    render(
      <QueryClientProvider client={client}>
        <SystemMessageComposer inquiry={inquiry} onStored={stored} />
      </QueryClientProvider>,
    );
    if (content) await user.type(screen.getByRole('textbox', { name: '메시지 입력' }), content);
    await user.click(screen.getByRole('button', { name: '가림 확인 테스트' }));

    await user.click(screen.getByRole('button', { name: '보내기 ↑' }));
    await waitFor(() => {
      expect(stored).toHaveBeenCalledWith(inquiry.id);
    });
    expect(send.mock.calls[0]?.[0]).toMatchObject({
      path: `/api/v2/inquiries/${inquiry.id}/messages`,
      body: { expectedInquiryVersion: 7, attachmentIds: ids, content },
    });
  },
);

it('F003-CONTRACT 이미지 단독 신규 문의도 빈 원문과 첨부 순서를 그대로 전송한다', async () => {
  const ids = [crypto.randomUUID(), crypto.randomUUID()];
  vi.spyOn(upload, 'uploadDraftImage')
    .mockResolvedValueOnce(ids[0] ?? '')
    .mockResolvedValueOnce(ids[1] ?? '');
  const inquiryId = crypto.randomUUID();
  const send = vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
    Promise.resolve({
      requestId: command.body.requestId,
      operationId: crypto.randomUUID(),
      state: 'SUCCEEDED',
      resource: { type: 'INQUIRY', id: inquiryId },
      error: null,
    }),
  );
  const stored = vi.fn();
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const user = userEvent.setup();
  render(
    <QueryClientProvider client={client}>
      <SystemMessageComposer onStored={stored} />
    </QueryClientProvider>,
  );
  expect(screen.getByRole('button', { name: '질문하기 ↑' })).toBeDisabled();
  await user.click(screen.getByRole('button', { name: '가림 확인 테스트' }));
  await user.type(screen.getByRole('textbox', { name: '문의 내용' }), '   ');
  expect(screen.getByRole('button', { name: '질문하기 ↑' })).toBeDisabled();
  await user.clear(screen.getByRole('textbox', { name: '문의 내용' }));
  await user.click(screen.getByRole('button', { name: '질문하기 ↑' }));
  await waitFor(() => {
    expect(stored).toHaveBeenCalledWith(inquiryId);
  });
  expect(send.mock.calls[0]?.[0]).toMatchObject({
    path: '/api/v2/inquiries',
    body: { content: '', attachmentIds: ids },
  });
});

it.each([true, false])(
  'F003-CONTRACT 이미지가 결합된 메시지 정정은 flag=%s에서도 빈 내용을 보존한다',
  async (enabled) => {
    vi.stubEnv('VITE_CHAT_IMAGE_ATTACHMENTS', String(enabled));
    const revise: ChatMessage = {
      id: crypto.randomUUID(),
      inquiryId: followUp.id,
      requestId: null,
      revision: 2,
      sequenceNo: 1,
      sender: 'USER',
      content: '기존 내용',
      problemIds: [],
      revisions: [],
      createdAt: followUp.createdAt,
      attachments: [{ id: crypto.randomUUID(), mediaType: 'image/png', byteSize: 100 }],
    };
    const send = vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
      Promise.resolve({
        requestId: command.body.requestId,
        operationId: crypto.randomUUID(),
        state: 'SUCCEEDED',
        resource: { type: 'INQUIRY', id: followUp.id },
        error: null,
      }),
    );
    const stored = vi.fn();
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const user = userEvent.setup();
    const view = render(
      <QueryClientProvider client={client}>
        <SystemMessageComposer inquiry={followUp} revise={revise} onStored={stored} />
      </QueryClientProvider>,
    );
    await user.clear(screen.getByRole('textbox', { name: '정정 내용' }));
    await user.click(screen.getByRole('button', { name: '정정 저장' }));
    await waitFor(() => {
      expect(stored).toHaveBeenCalledWith(followUp.id);
    });
    expect(send.mock.calls[0]?.[0]).toMatchObject({
      path: `/api/v2/inquiries/${followUp.id}/messages/${revise.id}/revisions`,
      body: {
        content: '',
        expectedInquiryVersion: followUp.inquiryVersion,
        expectedMessageRevision: 2,
      },
    });
    expect(send.mock.calls[0]?.[0].body).not.toHaveProperty('attachmentIds');
    view.rerender(
      <QueryClientProvider client={client}>
        <SystemMessageComposer
          inquiry={followUp}
          revise={{ ...revise, revision: 3, content: '현재 서버 원문' }}
          onStored={stored}
        />
      </QueryClientProvider>,
    );
    expect(screen.getByRole('textbox', { name: '정정 내용' })).toHaveValue('현재 서버 원문');
  },
);

const followUp: InquiryResult = {
  id: crypto.randomUUID(),
  inquiryNumber: 'INQ-LIMIT',
  inquiryVersion: 3,
  status: 'IN_PROGRESS',
  problems: [],
  currentRun: null,
  pendingTargetMessageIds: [],
  resultRevision: 1,
  createdAt: '2026-11-08T00:00:00Z',
  updatedAt: '2026-11-08T00:00:00Z',
};

function renderFollowUp(usedImages: number) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <SystemMessageComposer inquiry={followUp} onStored={vi.fn()} usedImages={usedImages} />
    </QueryClientProvider>,
  );
}

it('F003-CONTRACT 문의에 이미 첨부한 장수만큼 더 고를 수 있는 이미지를 줄인다', () => {
  renderFollowUp(3);
  expect(screen.getByRole('button', { name: '가림 확인 테스트' })).toHaveAttribute(
    'data-max-images',
    '2',
  );
});

it('F003-CONTRACT 문의 한도를 모두 쓰면 이미지 선택을 숨기고 안내한다', () => {
  renderFollowUp(5);
  expect(screen.queryByRole('button', { name: '가림 확인 테스트' })).not.toBeInTheDocument();
  expect(screen.getByText(/이 문의에는 이미지를 최대 5장까지/)).toBeInTheDocument();
});

it('F003-CONTRACT 서버가 문의 한도로 거부하면 이미지를 다시 고를 수 있다', async () => {
  vi.spyOn(upload, 'uploadDraftImage')
    .mockResolvedValueOnce(crypto.randomUUID())
    .mockResolvedValueOnce(crypto.randomUUID());
  vi.spyOn(commands, 'sendSystemCommand').mockRejectedValue(
    new ApiError(400, {
      code: 'INVALID_INPUT',
      message: '한 문의에는 이미지를 최대 5장까지 첨부할 수 있습니다.',
      requestId: crypto.randomUUID(),
      retryable: false,
      fieldErrors: [],
    }),
  );
  const user = userEvent.setup();
  renderFollowUp(0);
  await user.type(screen.getByRole('textbox', { name: '메시지 입력' }), '추가 화면');
  await user.click(screen.getByRole('button', { name: '가림 확인 테스트' }));

  await user.click(screen.getByRole('button', { name: '보내기 ↑' }));
  await waitFor(() => {
    expect(screen.getByRole('button', { name: '가림 확인 테스트' })).toBeEnabled();
  });
  expect(screen.queryByRole('button', { name: '이미지 업로드 다시 시도' })).not.toBeInTheDocument();
});
