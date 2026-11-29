import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { useState } from 'react';
import type { ReactNode } from 'react';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useSession } from '@/features/auth';
import { useSystemOperations } from '@/features/inquiry';
import * as commands from '@/shared/api/systemCommands';
import { systems } from '@/shared/api/systemMockData';
import type { ChatMessage, InquiryResult, Problem } from '@/shared/api/types/hopsSystem1';
import { useSystemChat } from '../hooks/useSystemChat';
import { SystemChatView } from './SystemChatView';

vi.mock('../hooks/useSystemChat', () => ({ useSystemChat: vi.fn() }));

const inquiryId = crypto.randomUUID();
const problemId = crypto.randomUUID();
const system = systems[0];
const person = {
  id: crypto.randomUUID(),
  name: '가상 담당자',
  department: { id: crypto.randomUUID(), code: 'TEST', name: '가상 부서' },
};
const problem: Problem = {
  id: problemId,
  inquiryId,
  summary: '가상 결재 문서 오류',
  intent: 'INCIDENT',
  processingType: 'INCIDENT',
  reportedSystemId: system.id,
  reportedFeatureId: null,
  state: 'TICKET_CREATED',
  questionCount: 0,
  guide: null,
  creationResult: {
    workItemId: crypto.randomUUID(),
    problemId,
    inquiryVersion: 1,
    outcome: 'STORED',
    ticketId: crypto.randomUUID(),
    error: null,
    updatedAt: '2026-11-01T00:00:00Z',
  },
  ticket: {
    id: crypto.randomUUID(),
    inquiryId,
    problemId,
    workItemId: crypto.randomUUID(),
    ticketNumber: 'TK-TEST',
    title: '가상 결재 문서 오류',
    processingType: 'INCIDENT',
    reportedSystem: system,
    responsibleSystem: system,
    assignee: person,
    state: 'WAITING',
    ticketRevision: 1,
    createdAt: '2026-11-01T00:00:00Z',
    updatedAt: '2026-11-01T00:00:00Z',
  },
  activeResolutionRequest: null,
};
const answer: ChatMessage = {
  id: crypto.randomUUID(),
  inquiryId,
  requestId: null,
  revision: 1,
  sequenceNo: 2,
  sender: 'AI',
  content: '가상 접수 결과 답변',
  problemIds: [problemId],
  revisions: [],
  createdAt: '2026-11-01T00:00:00Z',
};
const inquiry = (resultRevision: number, problems = [problem]): InquiryResult => ({
  id: inquiryId,
  inquiryNumber: 'INQ-TEST',
  inquiryVersion: 1,
  status: 'IN_PROGRESS',
  problems,
  currentRun: null,
  pendingTargetMessageIds: [],
  resultRevision,
  createdAt: '2026-11-01T00:00:00Z',
  updatedAt: '2026-11-01T00:00:00Z',
});
function chatState(
  resultRevision: number,
  active: boolean,
  problems = [problem],
  status = 'IN_PROGRESS',
) {
  return {
    inquiry: {
      data: { ...inquiry(resultRevision, problems), status },
      isPending: false,
      isError: false,
      error: null,
    },
    messages: { error: null, isError: false, hasNextPage: false, isFetching: false },
    runQuery: { error: null, isError: false },
    subscription: { denied: false },
    items: [answer],
    live: active ? { runId: 'run', text: '' } : null,
    trails: {},
    active,
    run: null,
    ready: !active,
  } as unknown as ReturnType<typeof useSystemChat>;
}

// 분석 상태 변화를 rerender로 재현하므로 Provider를 wrapper로 유지한다.
function Providers({ children }: { children: ReactNode }) {
  const [client] = useState(
    () => new QueryClient({ defaultOptions: { queries: { retry: false } } }),
  );
  return (
    <QueryClientProvider client={client}>
      <MemoryRouter>{children}</MemoryRouter>
    </QueryClientProvider>
  );
}

beforeEach(() => {
  useSession.setState({
    user: {
      id: 'synthetic-actor',
      name: '가상 문의자',
      employeeNo: 'TEST',
      roles: [],
      primarySystemIds: [],
      department: { id: 'synthetic-department', code: 'TEST', name: '가상 부서' },
    },
  });
});
afterEach(() => {
  vi.mocked(useSystemChat).mockReset();
  vi.restoreAllMocks();
  useSystemOperations.setState({ pending: {} });
  vi.unstubAllEnvs();
  localStorage.clear();
});

it.each(['FAILED', 'TIMED_OUT'])(
  'F003-CONTRACT %s 실행은 다시 보내기로 같은 요청을 재시도하고 새 메시지를 만들지 않는다',
  async (status) => {
    const runId = crypto.randomUUID();
    const state = chatState(0, false, []);
    vi.mocked(useSystemChat).mockReturnValue({
      ...state,
      run: {
        id: runId,
        inquiryId,
        inquiryVersion: 1,
        answerMessageId: answer.id,
        status,
        error: {
          code: 'AI_UNAVAILABLE',
          message: '답변을 완료하지 못했어요.',
          requestId: crypto.randomUUID(),
          retryable: true,
          fieldErrors: [],
        },
      },
    });
    const sent = vi.spyOn(commands, 'sendSystemCommand').mockImplementation((command) =>
      Promise.resolve({
        requestId: command.body.requestId,
        operationId: crypto.randomUUID(),
        state: 'SUCCEEDED',
        resource: { type: 'RUN', id: crypto.randomUUID() },
        error: null,
      }),
    );
    render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
    expect(screen.queryByRole('button', { name: '다시 분석' })).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole('button', { name: '다시 보내기' }));
    await waitFor(() => {
      expect(sent).toHaveBeenCalledOnce();
    });
    expect(sent.mock.calls[0]?.[0]).toMatchObject({
      path: `/api/v2/runs/${runId}/retries`,
      body: { expectedInquiryVersion: 1 },
      expectedResource: { type: 'RUN' },
    });
    await screen.findByText('저장했어요. 최신 상태를 확인해 주세요.');
  },
);

it('F003-CONTRACT 이미지 확인 질문은 채팅 본문에만 표시하고 별도 선택 폼을 요구하지 않는다', () => {
  const observation = {
    observationId: crypto.randomUUID(),
    observationRevision: 1,
    attachmentId: crypto.randomUUID(),
    problemId,
    text: '오류 화면',
    state: 'UNCONFIRMED' as const,
  };
  const state = chatState(1, false, []);
  vi.mocked(useSystemChat).mockReturnValue({
    ...state,
    items: [
      { ...answer, content: '화면에 오류가 표시되나요?', imageObservationQuestions: [observation] },
    ],
  });
  vi.stubEnv('VITE_CHAT_IMAGE_ATTACHMENTS', 'true');
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  expect(screen.getAllByText('화면에 오류가 표시되나요?')).toHaveLength(1);
  expect(screen.queryByRole('region', { name: '이미지 관찰 확인' })).not.toBeInTheDocument();
  expect(screen.queryByRole('radio')).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '응답 저장' })).not.toBeInTheDocument();
  expect(screen.getByRole('textbox', { name: '메시지 입력' })).toBeEnabled();
});

it('F003-CONTRACT 이미지 이력은 관리 메뉴 없이 기존 메시지 정정을 제공한다', () => {
  const state = chatState(1, false, []);
  vi.stubEnv('VITE_CHAT_IMAGE_ATTACHMENTS', 'true');
  vi.stubEnv('VITE_DATA_MODE', 'mock');
  vi.mocked(useSystemChat).mockReturnValue({
    ...state,
    items: [
      {
        ...answer,
        sender: 'USER',
        attachments: [{ id: crypto.randomUUID(), mediaType: 'image/png', byteSize: 10 }],
      },
    ],
  });
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  expect(
    screen.queryByText('시연에서는 이미지 공개 및 분석 대상을 설정할 수 없어요.'),
  ).not.toBeInTheDocument();
  expect(screen.queryByText('이미지 공유·재분석 관리')).not.toBeInTheDocument();
  expect(screen.getByRole('button', { name: '내용 정정' })).toBeEnabled();
  expect(screen.queryByRole('button', { name: '공개 문제 선택' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '분석 문제 선택' })).not.toBeInTheDocument();
});

it('F005-CONTRACT-03 분석이 시작·종료돼도 닫은 접수 결과의 모달은 다시 열지 않는다', async () => {
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false));
  const view = render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  await userEvent.click(await screen.findByRole('button', { name: '닫기' }));
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  expect(screen.getByText(`${system.name} 담당자에게 접수했어요`)).toBeVisible();

  vi.mocked(useSystemChat).mockReturnValue(chatState(1, true));
  view.rerender(<SystemChatView inquiryId={inquiryId} />);
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false));
  view.rerender(<SystemChatView inquiryId={inquiryId} />);
  expect(screen.getByRole('region', { name: '문제별 처리 결과' })).toBeInTheDocument();
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();

  vi.mocked(useSystemChat).mockReturnValue(chatState(2, false));
  view.rerender(<SystemChatView inquiryId={inquiryId} />);
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();

  if (!problem.ticket) throw new Error('가상 티켓 없음');
  for (const state of ['IN_PROGRESS', 'WAITING_CONFIRMATION', 'RESOLVED'] as const) {
    const changed = { ...problem, ticket: { ...problem.ticket, state, ticketRevision: 5 } };
    vi.mocked(useSystemChat).mockReturnValue(chatState(5, false, [changed]));
    view.rerender(<SystemChatView inquiryId={inquiryId} />);
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  }

  // 이후 다른 문제의 새 접수 결과가 생기면 다시 안내한다.
  const another = { ...problem, id: crypto.randomUUID() };
  vi.mocked(useSystemChat).mockReturnValue(chatState(3, false, [problem, another]));
  view.rerender(<SystemChatView inquiryId={inquiryId} />);
  expect(await screen.findByRole('dialog', { name: '티켓 접수 결과' })).toBeVisible();
});

it('F005-CONTRACT-03 안내한 접수 결과의 모달은 새로고침·재진입해도 다시 열지 않는다', async () => {
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false));
  const first = render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  expect(await screen.findByRole('dialog', { name: '티켓 접수 결과' })).toBeVisible();

  // 닫지 않고 새로고침해도 이미 안내한 결과로 기록돼 있다.
  first.unmount();
  const second = render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  expect(await screen.findByRole('region', { name: '문제별 처리 결과' })).toBeInTheDocument();
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();

  // 다른 소유자의 기록과는 분리한다.
  second.unmount();
  useSession.setState((state) => ({
    user: state.user ? { ...state.user, id: 'other-user' } : null,
  }));
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  expect(await screen.findByRole('dialog', { name: '티켓 접수 결과' })).toBeVisible();
});

it('F005-DETAIL-05 접수 결과 모달은 티켓 번호·책임 시스템·담당자와 미생성 항목을 구분해 보여준다', async () => {
  const failed: Problem = {
    ...problem,
    id: crypto.randomUUID(),
    summary: '가상 미생성 문제',
    ticket: null,
    creationResult: problem.creationResult && {
      ...problem.creationResult,
      outcome: 'NOT_CREATED',
      ticketId: null,
    },
  };
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false, [problem, failed]));
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  const dialog = await screen.findByRole('dialog', { name: '티켓 접수 결과' });
  const [stored, missing] = within(dialog).getAllByRole('listitem');
  if (!stored || !missing) throw new Error('결과 항목 없음');
  expect(within(stored).getByText('TK-TEST')).toBeVisible();
  expect(within(stored).getByText('처리 대기')).toBeVisible();
  expect(within(stored).getByText(person.name)).toBeVisible();
  expect(within(missing).getByText('미생성 확인')).toBeVisible();
  expect(within(dialog).getByText(/1건은 저장하지 못했어요/)).toBeVisible();
  const panel = screen.getByRole('region', { name: '문제별 처리 결과', hidden: true });
  expect(within(panel).getByText('티켓 없음')).toBeInTheDocument();
});

it('F005-DETAIL-05 긴 티켓 번호는 앞자리 0을 줄여 표시하고 전체 번호를 title에 남긴다', async () => {
  if (!problem.ticket) throw new Error('가상 티켓 없음');
  const fullNumber = 'T-0000000000000123';
  const long = { ...problem, ticket: { ...problem.ticket, ticketNumber: fullNumber } };
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false, [long]));
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  const dialog = await screen.findByRole('dialog', { name: '티켓 접수 결과' });
  expect(within(dialog).getByText('T-0123')).toHaveAttribute('title', fullNumber);
  const panel = screen.getByRole('region', { name: '문제별 처리 결과', hidden: true });
  expect(within(panel).getByText('T-0123')).toHaveAttribute('title', fullNumber);
  expect(screen.queryByText(fullNumber)).not.toBeInTheDocument();
});

it('F005-DETAIL-02 보고 시스템과 책임 시스템이 다른 저장 티켓은 결과 카드에 두 시스템을 모두 표시한다', async () => {
  const [reported, responsible] = systems;
  if (!problem.ticket) throw new Error('가상 티켓 없음');
  const moved: Problem = {
    ...problem,
    ticket: { ...problem.ticket, reportedSystem: reported, responsibleSystem: responsible },
  };
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false, [moved]));
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  await userEvent.click(await screen.findByRole('button', { name: '닫기' }));
  const row = within(screen.getByRole('region', { name: '문제별 처리 결과' })).getByRole(
    'listitem',
    { name: moved.summary },
  );
  expect(within(row).getByText(new RegExp(`보고 시스템 ${reported.name}`, 'u'))).toBeVisible();
  expect(within(row).getByText(`책임 ${responsible.name}`)).toBeVisible();
});

it('F003-DETAIL-11 처리 현황은 대화와 분리되고 문의자가 처리할 문제를 먼저 표시한다', async () => {
  const waiting: Problem = {
    ...problem,
    id: crypto.randomUUID(),
    summary: '가상 공유 폴더 접근 불가',
    state: 'WAITING_USER',
    questionCount: 1,
    creationResult: null,
    ticket: null,
  };
  vi.mocked(useSystemChat).mockReturnValue(chatState(0, false, [problem, waiting]));
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  await userEvent.click(await screen.findByRole('button', { name: '닫기' }));
  const rail = screen.getByRole('complementary', { name: '처리 현황' });
  const conversation = screen.getByRole('region', { name: '대화' });
  expect(within(conversation).queryByText('TK-TEST')).not.toBeInTheDocument();
  const [first, second] = within(rail).getAllByRole('listitem');
  if (!first || !second) throw new Error('문제 항목 없음');
  expect(first).toHaveAccessibleName(waiting.summary);
  expect(second).toHaveAccessibleName(problem.summary);

  // 패널이 들어가지 않는 좁은 화면의 요약 줄은 같은 내용을 모달로 연다.
  await userEvent.click(
    within(conversation).getByRole('button', {
      name: /처리 현황 · 문제 2건.*Hops 질문에 답해 주세요/u,
    }),
  );
  const dialog = await screen.findByRole('dialog', { name: '처리 현황' });
  expect(within(dialog).getByText('TK-TEST')).toBeVisible();
  expect(within(dialog).getByText('답변 필요')).toBeVisible();
  expect(within(dialog).queryByText('질문 1/5')).not.toBeInTheDocument();
});

it('F003-DETAIL-11 문제가 나뉘기 전에는 처리 현황에 빈 상태를 안내하고 요약 줄을 표시하지 않는다', () => {
  vi.mocked(useSystemChat).mockReturnValue(chatState(0, true, []));
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  expect(
    within(screen.getByRole('complementary', { name: '처리 현황' })).getByText(
      '문제를 확인하면 진행 상태가 여기에 표시돼요.',
    ),
  ).toBeVisible();
  expect(screen.queryByRole('button', { name: /처리 현황/u })).not.toBeInTheDocument();
});

it('Hops 바로 아래에서 완료 기록을 중복 없이 펼쳐 볼 수 있다', async () => {
  vi.mocked(useSystemChat).mockReturnValue({
    ...chatState(1, false, []),
    trails: {
      [answer.id]: [
        { stepNo: 1, text: '승인된 가이드와 해결 사례를 찾고 있어요' },
        { stepNo: 2, text: '승인된 가이드와 해결 사례를 찾고 있어요' },
      ],
    },
  });
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  const article = screen.getByRole('article', { name: 'Hops 답변' });
  const disclosure = within(article).getByText('확인 과정 보기');
  expect(disclosure.closest('details')).not.toHaveAttribute('open');
  await userEvent.click(disclosure);
  const steps = within(article).getByRole('list', { name: '완료된 진행 단계' });
  expect(within(steps).getAllByRole('listitem')).toHaveLength(1);
  expect(steps).toHaveTextContent('승인된 가이드와 해결 사례를 찾고 있어요');
  expect(
    disclosure.compareDocumentPosition(within(article).getByText(answer.content)) &
      Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  expect(screen.queryByRole('status')).not.toBeInTheDocument();
});

it('문제 해결 뒤 남은 질문이 있으면 입력을 유지하고 문의가 종료되면 새 문의를 안내한다', () => {
  const guided: Problem = {
    ...problem,
    state: 'WAITING_CONFIRMATION',
    creationResult: null,
    ticket: null,
    guide: { messageId: answer.id, evidence: [] },
    activeResolutionRequest: {
      id: crypto.randomUUID(),
      inquiryId,
      problemId,
      ticketId: null,
      source: 'GUIDE',
      sourceId: answer.id,
      sourceVersion: 1,
      requestRevision: 1,
      state: 'PENDING',
      resultSummary: answer.content,
      confirmationOrigin: 'HOPS_USER',
      createdAt: answer.createdAt,
      respondedAt: null,
    },
  };
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false, [guided]));
  const view = render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });

  const response = within(screen.getByRole('article', { name: 'Hops 답변' }));
  expect(response.getByRole('button', { name: '해결됐어요' })).toBeVisible();
  const rail = within(screen.getByRole('complementary', { name: '처리 현황' }));
  expect(rail.getByText('해결 확인 필요')).toBeVisible();
  expect(rail.queryByRole('button', { name: '해결됐어요' })).not.toBeInTheDocument();

  const request = guided.activeResolutionRequest;
  if (!request) throw new Error('해결 확인 요청 필요');
  const solved = {
    ...guided,
    state: 'RESOLVED',
    activeResolutionRequest: { ...request, state: 'RESOLVED', requestRevision: 2 },
  };
  const waiting = {
    ...guided,
    id: crypto.randomUUID(),
    summary: '일괄 선택 기능 추가 요청',
    state: 'WAITING_USER',
    guide: null,
    activeResolutionRequest: null,
  };
  vi.mocked(useSystemChat).mockReturnValue(chatState(2, false, [solved, waiting]));
  view.rerender(<SystemChatView inquiryId={inquiryId} />);
  const result = screen.getByRole('region', { name: '문제 해결 결과' });
  expect(within(result).getByText('문제가 해결됐어요')).toBeVisible();
  expect(within(result).queryByText('안내 다시 보기')).not.toBeInTheDocument();
  expect(screen.getByRole('textbox', { name: '메시지 입력' })).toBeEnabled();
  expect(screen.getByText('답변이 필요한 문제 1건')).toBeVisible();
  expect(screen.queryByText('이 문의는 종료됐어요')).not.toBeInTheDocument();

  vi.mocked(useSystemChat).mockReturnValue(chatState(3, false, [solved], 'RESOLVED'));
  view.rerender(<SystemChatView inquiryId={inquiryId} />);
  expect(screen.queryByRole('textbox', { name: '메시지 입력' })).not.toBeInTheDocument();
  expect(screen.getByText('이 문의는 종료됐어요')).toBeVisible();
  expect(screen.getByRole('link', { name: '새 문의 시작하기' })).toHaveAttribute('href', '/');
});

it('범위 밖 항목은 남은 IT 문의의 제목과 처리 현황에 포함하지 않는다', () => {
  const outside: Problem = {
    ...problem,
    id: crypto.randomUUID(),
    state: 'OUT_OF_SCOPE',
    summary: '오늘 날씨',
    ticket: null,
    creationResult: null,
  };
  const waiting: Problem = {
    ...problem,
    state: 'WAITING_USER',
    ticket: null,
    creationResult: null,
  };
  vi.mocked(useSystemChat).mockReturnValue(chatState(1, false, [outside, waiting]));
  render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  expect(screen.getByRole('heading', { name: waiting.summary, level: 1 })).toBeVisible();
  const rail = within(screen.getByRole('complementary', { name: '처리 현황' }));
  expect(rail.queryByText(outside.summary)).not.toBeInTheDocument();
  expect(rail.getByText('문제 1건')).toBeVisible();
});

it('F003-DETAIL-12 새 메시지와 분석 진행·답변 조각이 표시되면 과거 위치에서도 최신으로 이동한다', () => {
  let state = chatState(0, false, []);
  vi.mocked(useSystemChat).mockReturnValue(state);
  const view = render(<SystemChatView inquiryId={inquiryId} />, { wrapper: Providers });
  const log = screen.getByLabelText('대화 내역');
  Object.defineProperty(log, 'scrollHeight', { configurable: true, value: 1500 });
  function update(changes: Partial<typeof state>) {
    log.scrollTop = 200;
    fireEvent.scroll(log);
    state = { ...state, ...changes };
    vi.mocked(useSystemChat).mockReturnValue(state);
    view.rerender(<SystemChatView inquiryId={inquiryId} />);
    expect(log.scrollTop).toBe(1500);
  }
  update({
    items: [answer, { ...answer, id: crypto.randomUUID(), sender: 'USER', sequenceNo: 3 }],
  });
  update({ active: true, live: { runId: 'run', text: '' } });
  update({ trails: { [answer.id]: [{ stepNo: 1, text: '가상 진행 단계' }] } });
  update({ live: { runId: 'run', text: '가상 답변 조각' } });
  update({
    active: false,
    live: null,
    items: [answer, { ...answer, id: crypto.randomUUID(), sequenceNo: 4 }],
  });
});
