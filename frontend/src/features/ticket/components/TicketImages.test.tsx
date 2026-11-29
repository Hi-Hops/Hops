import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useSession } from '@/features/auth';
import * as api from '../api/systemTicketApi';
import { TicketImages } from './TicketImages';

const actor = crypto.randomUUID();
const ticket = crypto.randomUUID();
const image = crypto.randomUUID();
const revoke = vi.fn();

beforeEach(() => {
  useSession.setState({
    user: {
      id: actor,
      name: '담당자',
      employeeNo: 'TEST',
      roles: [],
      primarySystemIds: [],
      department: { id: crypto.randomUUID(), code: 'TEST', name: '테스트' },
    },
  });
  vi.stubGlobal(
    'URL',
    class extends URL {
      static override createObjectURL = vi.fn(() => 'blob:ticket-image');
      static override revokeObjectURL = revoke;
    },
  );
  vi.spyOn(api, 'getTicketImage').mockResolvedValue(new Blob(['fixture'], { type: 'image/png' }));
});
afterEach(() => {
  cleanup();
  revoke.mockClear();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('F003-IMAGE-STAFF-01 현재 권한으로 조회한 가림 이미지를 표시하고 화면을 벗어나면 임시 URL을 폐기한다', async () => {
  vi.spyOn(api, 'getTicketImages').mockResolvedValue([
    { id: image, mediaType: 'image/png', byteSize: 4 },
  ]);
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const view = render(
    <QueryClientProvider client={client}>
      <TicketImages ticketId={ticket} />
    </QueryClientProvider>,
  );
  expect(await screen.findByRole('img', { name: '개인정보 가림 이미지 1' })).toHaveAttribute(
    'src',
    'blob:ticket-image',
  );
  view.unmount();
  expect(revoke).toHaveBeenCalledWith('blob:ticket-image');
});

it('F003-IMAGE-STAFF-02 접근 권한 재확인에 실패하면 이전 이미지를 숨기고 임시 URL을 폐기한다', async () => {
  vi.spyOn(api, 'getTicketImages')
    .mockResolvedValueOnce([{ id: image, mediaType: 'image/png', byteSize: 4 }])
    .mockRejectedValue(new Error('권한 회수'));
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <QueryClientProvider client={client}>
      <TicketImages ticketId={ticket} />
    </QueryClientProvider>,
  );
  expect(await screen.findByRole('img', { name: '개인정보 가림 이미지 1' })).toBeVisible();
  await client.invalidateQueries({
    queryKey: ['hops-system-1', 'tickets', 'images', actor, ticket],
  });
  expect(await screen.findByRole('alert')).toHaveTextContent('접근 권한을 확인하지 못했어요');
  expect(screen.queryByRole('img')).not.toBeInTheDocument();
  await waitFor(() => {
    expect(revoke).toHaveBeenCalledWith('blob:ticket-image');
  });
});

it('F003-IMAGE-STAFF-02 내용 조회 실패 후 현재 권한으로 다시 불러올 수 있다', async () => {
  vi.spyOn(api, 'getTicketImages').mockResolvedValue([
    { id: image, mediaType: 'image/png', byteSize: 4 },
  ]);
  vi.mocked(api.getTicketImage)
    .mockRejectedValueOnce(new Error('일시적인 조회 오류'))
    .mockResolvedValue(new Blob(['fixture'], { type: 'image/png' }));
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const user = userEvent.setup();
  render(
    <QueryClientProvider client={client}>
      <TicketImages ticketId={ticket} />
    </QueryClientProvider>,
  );
  await user.click(await screen.findByRole('button', { name: '이미지 다시 불러오기' }));
  expect(await screen.findByRole('img', { name: '개인정보 가림 이미지 1' })).toBeVisible();
});
