import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { useState } from 'react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useSession } from '@/features/auth';
import * as commands from '@/shared/api/systemCommands';
import type { InquiryResult } from '@/shared/api/types/hopsSystem1';
import * as chatApi from '../api/systemChatApi';
import * as upload from '../api/imageUpload';
import { maskImage } from '../lib/maskImage';
import { useSystemDrafts } from '../model/systemDraftStore';
import { SystemMessageComposer } from './SystemMessageComposer';

vi.mock('../lib/maskImage', () => ({ maskImage: vi.fn() }));
const actor = crypto.randomUUID();
const inquiryId = crypto.randomUUID();
beforeEach(() => {
  vi.stubEnv('VITE_CHAT_IMAGE_ATTACHMENTS', 'true');
  useSession.setState({
    user: {
      id: actor,
      name: '가상 문의자',
      employeeNo: 'TEST',
      roles: [],
      primarySystemIds: [],
      department: { id: crypto.randomUUID(), code: 'TEST', name: '테스트' },
    },
  });
  vi.spyOn(chatApi, 'getChatSystems').mockResolvedValue([]);
  class TestURL extends URL {
    static override createObjectURL = vi.fn(() => 'blob:preview');
    static override revokeObjectURL = vi.fn();
  }
  vi.stubGlobal('URL', TestURL);
  vi.mocked(maskImage).mockResolvedValue(new Blob(['normalized-png'], { type: 'image/png' }));
});
afterEach(() => {
  cleanup();
  useSystemDrafts.getState().clear();
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
  vi.unstubAllGlobals();
});
function show(element: ReactNode) {
  return render(
    <QueryClientProvider
      client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}
    >
      {element}
    </QueryClientProvider>,
  );
}
function acceptCommands() {
  return vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
    Promise.resolve({
      requestId: command.body.requestId,
      operationId: crypto.randomUUID(),
      state: 'SUCCEEDED',
      resource: { type: 'INQUIRY', id: inquiryId },
      error: null,
    }),
  );
}

it.each(['', '이미지와 함께 자유롭게 입력한 문의'])(
  '파일 선택 뒤 확인 절차 없이 %s 문의를 전송한다',
  async (content) => {
    const imageId = crypto.randomUUID();
    const uploaded = vi.spyOn(upload, 'uploadDraftImage').mockResolvedValue(imageId);
    const sent = acceptCommands();
    const user = userEvent.setup();
    show(<SystemMessageComposer onStored={vi.fn()} />);
    await user.upload(
      screen.getByLabelText(/이미지 선택/),
      new File(['image'], 'screenshot.png', { type: 'image/png' }),
    );
    if (content) await user.type(screen.getByRole('textbox'), content);
    await waitFor(() => expect(screen.getByRole('button', { name: '질문하기 ↑' })).toBeEnabled());
    expect(uploaded).not.toHaveBeenCalled();
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: '질문하기 ↑' }));
    await waitFor(() => {
      expect(sent).toHaveBeenCalledOnce();
    });
    expect(sent.mock.calls[0]?.[0].body).toMatchObject({ content, attachmentIds: [imageId] });
  },
);

it('AI 분석 중에도 자유로운 후속 메시지를 연속해서 보낼 수 있다', async () => {
  const sent = acceptCommands();
  const user = userEvent.setup();
  function Conversation() {
    const [version, setVersion] = useState(3);
    const inquiry: InquiryResult = {
      id: inquiryId,
      inquiryNumber: 'TEST',
      inquiryVersion: version,
      status: 'IN_PROGRESS',
      problems: [],
      pendingTargetMessageIds: [],
      resultRevision: 1,
      currentRun: {
        id: crypto.randomUUID(),
        inquiryId,
        inquiryVersion: version,
        answerMessageId: crypto.randomUUID(),
        status: 'RUNNING',
        error: null,
      },
      createdAt: '2026-11-24T00:00:00Z',
      updatedAt: '2026-11-24T00:00:00Z',
    };
    return (
      <SystemMessageComposer
        inquiry={inquiry}
        onStored={() => {
          setVersion((current) => current + 1);
        }}
      />
    );
  }
  show(<Conversation />);
  for (const content of ['먼저 보낸 채팅', '추가로 바로 보낸 채팅']) {
    await user.type(screen.getByRole('textbox'), content);
    await user.click(screen.getByRole('button', { name: '보내기 ↑' }));
    await waitFor(() => expect(screen.getByRole('textbox')).toHaveValue(''));
  }
  expect(sent).toHaveBeenCalledTimes(2);
  expect(sent.mock.calls.map(([command]) => command.body.expectedInquiryVersion)).toEqual([3, 4]);
});

it('F003-IMAGE-CHAT-01 짧은 응답은 입력 시작 시 보인 AI 메시지에 고정한다', async () => {
  const sent = acceptCommands();
  const user = userEvent.setup();
  const firstAnswer = crypto.randomUUID();
  const secondAnswer = crypto.randomUUID();
  const inquiry: InquiryResult = {
    id: inquiryId,
    inquiryNumber: 'TEST',
    inquiryVersion: 3,
    status: 'WAITING_USER',
    problems: [],
    pendingTargetMessageIds: [],
    resultRevision: 1,
    currentRun: null,
    createdAt: '2026-11-24T00:00:00Z',
    updatedAt: '2026-11-24T00:00:00Z',
  };
  function Conversation() {
    const [answer, setAnswer] = useState(firstAnswer);
    return (
      <>
        <button
          onClick={() => {
            setAnswer(secondAnswer);
          }}
        >
          새 AI 답변 수신
        </button>
        <SystemMessageComposer inquiry={inquiry} replyToMessageId={answer} onStored={vi.fn()} />
      </>
    );
  }
  show(<Conversation />);
  await user.type(screen.getByRole('textbox'), '네');
  await user.click(screen.getByRole('button', { name: '새 AI 답변 수신' }));
  await user.click(screen.getByRole('button', { name: '보내기 ↑' }));
  await waitFor(() => {
    expect(sent).toHaveBeenCalledOnce();
  });
  expect(sent.mock.calls[0]?.[0].body).toMatchObject({
    content: '네',
    replyToMessageId: firstAnswer,
  });
});
