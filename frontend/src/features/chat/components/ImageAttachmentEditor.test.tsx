import { cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { maskImage } from '../lib/maskImage';
import { ImageAttachmentEditor } from './ImageAttachmentEditor';

vi.mock('../lib/maskImage', () => ({ maskImage: vi.fn() }));
const revokeObjectURL = vi.fn();
beforeEach(() => {
  vi.mocked(maskImage).mockReset();
  let id = 0;
  class TestURL extends URL {
    static override createObjectURL = vi.fn(() => `blob:test-${String(id++)}`);
    static override revokeObjectURL = revokeObjectURL;
  }
  vi.stubGlobal('URL', TestURL);
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

it('파일 선택만으로 PNG를 준비하고 추가 확인 없이 첨부한다', async () => {
  const blobs = [
    new Blob(['a'], { type: 'image/png' }),
    new Blob(['b'], { type: 'image/png' }),
  ] as const;
  vi.mocked(maskImage).mockResolvedValueOnce(blobs[0]).mockResolvedValueOnce(blobs[1]);
  const ready = vi.fn();
  const user = userEvent.setup();
  render(<ImageAttachmentEditor onReady={ready} onInvalidate={vi.fn()} />);
  await user.upload(screen.getByLabelText(/이미지 선택/), [
    new File(['a'], 'first.png', { type: 'image/png' }),
    new File(['b'], 'second.jpg', { type: 'image/jpeg' }),
  ]);
  await waitFor(() => {
    expect(ready).toHaveBeenCalledWith(blobs);
  });
  expect(maskImage).toHaveBeenNthCalledWith(1, expect.any(File), []);
  expect(maskImage).toHaveBeenNthCalledWith(2, expect.any(File), []);
  expect(screen.getAllByRole('img')).toHaveLength(2);
  expect(screen.queryByRole('button', { name: '가린 이미지 첨부' })).not.toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '가린 이미지 미리보기' })).not.toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '이미지 1 제거' }));
  expect(ready).toHaveBeenLastCalledWith([blobs[1]]);
  expect(revokeObjectURL).toHaveBeenCalled();
});

it('이미지 준비가 끝나기 전에는 준비 완료로 전달하지 않는다', async () => {
  let finish: (blob: Blob) => void = () => {
    throw new Error('not initialized');
  };
  vi.mocked(maskImage).mockImplementation(
    () =>
      new Promise((resolve) => {
        finish = resolve;
      }),
  );
  const ready = vi.fn();
  const user = userEvent.setup();
  render(<ImageAttachmentEditor onReady={ready} onInvalidate={vi.fn()} />);
  await user.upload(
    screen.getByLabelText(/이미지 선택/),
    new File(['a'], 'a.png', { type: 'image/png' }),
  );
  expect(screen.getByRole('status')).toHaveTextContent('이미지 준비 중');
  expect(ready).not.toHaveBeenCalled();
  finish(new Blob(['png'], { type: 'image/png' }));
  await waitFor(() => {
    expect(ready).toHaveBeenCalledOnce();
  });
});

it('읽지 못한 이미지는 오류를 표시하고 제거하면 텍스트 전송을 다시 허용한다', async () => {
  vi.mocked(maskImage).mockRejectedValueOnce(new Error('decode'));
  const ready = vi.fn();
  const selected = vi.fn();
  const user = userEvent.setup();
  render(
    <ImageAttachmentEditor onReady={ready} onInvalidate={vi.fn()} onSelectionChange={selected} />,
  );
  await user.upload(
    screen.getByLabelText(/이미지 선택/),
    new File(['x'], 'a.png', { type: 'image/png' }),
  );
  expect(await screen.findByRole('alert')).toHaveTextContent('이미지를 읽지 못했어요');
  expect(ready).not.toHaveBeenCalled();
  await user.click(screen.getByRole('button', { name: '이미지 1 제거' }));
  expect(ready).toHaveBeenLastCalledWith([]);
  expect(selected).toHaveBeenLastCalledWith(0);
});

it('초안의 이미지를 복원하고 화면 이탈 시 임시 URL을 해제한다', () => {
  const view = render(
    <ImageAttachmentEditor
      initialImages={[new Blob(['ready'])]}
      onReady={vi.fn()}
      onInvalidate={vi.fn()}
    />,
  );
  expect(screen.getByRole('img')).toHaveAttribute('src', 'blob:test-0');
  view.unmount();
  expect(revokeObjectURL).toHaveBeenCalledWith('blob:test-0');
});

it.each([5, 2])('문의에 남은 %s장 한도를 넘으면 새 선택 전체를 거부한다', async (maxImages) => {
  const ready = vi.fn();
  const user = userEvent.setup();
  render(<ImageAttachmentEditor onReady={ready} onInvalidate={vi.fn()} maxImages={maxImages} />);
  await user.upload(
    screen.getByLabelText(/이미지 선택/),
    Array.from(
      { length: maxImages + 1 },
      (_, i) => new File(['x'], `${String(i)}.png`, { type: 'image/png' }),
    ),
  );
  expect(screen.getByRole('alert')).toHaveTextContent(`최대 ${String(maxImages)}장`);
  expect(ready).not.toHaveBeenCalled();
  expect(maskImage).not.toHaveBeenCalled();
});
