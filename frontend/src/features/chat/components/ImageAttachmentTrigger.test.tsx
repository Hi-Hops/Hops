import { screen, fireEvent } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, expect, it, vi } from 'vitest';
import { renderWithProviders } from '@/test/renderWithProviders';
import { getChatSystems } from '../api/systemChatApi';
import { SystemMessageComposer } from './SystemMessageComposer';

vi.mock('../api/systemChatApi', async (original) => ({
  ...(await original<Record<string, unknown>>()),
  getChatSystems: vi.fn().mockResolvedValue([]),
}));
vi.mock('../lib/maskImage', () => ({
  maskImage: vi.fn(() => Promise.resolve(new Blob(['png'], { type: 'image/png' }))),
}));

afterEach(() => {
  vi.unstubAllEnvs();
  vi.restoreAllMocks();
});

it('F003-IMAGE-UI-01 이미지 버튼으로 파일 선택을 열고 선택 후에만 썸네일을 표시한다', async () => {
  vi.stubEnv('VITE_CHAT_IMAGE_ATTACHMENTS', 'true');
  vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:ui-fixture');
  vi.spyOn(URL, 'revokeObjectURL').mockReturnValue(undefined);
  vi.mocked(getChatSystems).mockResolvedValue([]);
  const user = userEvent.setup();
  renderWithProviders(<SystemMessageComposer onStored={vi.fn()} />);
  expect(screen.queryByRole('region', { name: '이미지 첨부' })).not.toBeInTheDocument();
  const input = screen.getByLabelText(/이미지 선택/);
  const select = vi.spyOn(input, 'click');
  await user.click(screen.getByRole('button', { name: '이미지 첨부' }));
  expect(select).toHaveBeenCalledOnce();
  expect(input).not.toBeVisible();
  fireEvent.change(input, {
    target: { files: [new File(['png'], 'test.png', { type: 'image/png' })] },
  });
  expect(screen.getByRole('region', { name: '이미지 첨부' })).toBeVisible();
  expect(await screen.findByAltText('첨부 이미지 1 미리보기')).toBeVisible();
  await user.click(screen.getByRole('button', { name: '이미지 1 제거' }));
  expect(screen.queryByRole('region', { name: '이미지 첨부' })).not.toBeInTheDocument();
});

it('F003-IMAGE-UI-01 입력이 잠겨 있으면 첨부 버튼도 비활성화한다', () => {
  vi.stubEnv('VITE_CHAT_IMAGE_ATTACHMENTS', 'true');
  renderWithProviders(<SystemMessageComposer onStored={vi.fn()} disabled />);
  expect(screen.getByRole('button', { name: '이미지 첨부' })).toBeDisabled();
});
