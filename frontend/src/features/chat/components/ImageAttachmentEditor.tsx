import { useCallback, useEffect, useRef, useState } from 'react';
import type { Ref } from 'react';
import { Button } from '@/shared/ui/Button';
import { maskImage } from '../lib/maskImage';
import styles from './ImageAttachmentEditor.module.css';

type ImageItem =
  { id: string; status: 'ready'; blob: Blob } | { id: string; status: 'preparing' | 'error' };
type Props = {
  inputRef?: Ref<HTMLInputElement>;
  onReady: (images: Blob[]) => void;
  onInvalidate: () => void;
  onSelectionChange?: (count: number) => void;
  initialImages?: readonly Blob[];
  disabled?: boolean;
  maxImages?: number;
};

function Preview({ blob, index }: { blob: Blob; index: number }) {
  const preview = useCallback(
    (element: HTMLImageElement | null) => {
      if (!element) return;
      const url = URL.createObjectURL(blob);
      element.src = url;
      return () => {
        URL.revokeObjectURL(url);
      };
    },
    [blob],
  );
  return <img ref={preview} alt={`첨부 이미지 ${String(index + 1)} 미리보기`} />;
}

/** 파일 선택만으로 전송용 PNG를 준비한다. 서버 업로드와 OCR 가림은 보내기 시 실행한다. */
export function ImageAttachmentEditor({
  inputRef,
  onReady,
  onInvalidate,
  onSelectionChange,
  initialImages = [],
  disabled = false,
  maxImages = 5,
}: Props) {
  const [items, setItems] = useState<ImageItem[]>(() =>
    initialImages.map((blob) => ({
      id: crypto.randomUUID(),
      status: 'ready',
      blob,
    })),
  );
  const [notice, setNotice] = useState('');
  const alive = useRef(false);
  const processing = useRef(false);
  const busy = items.some((image) => image.status === 'preparing');
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);

  function publish(next: ImageItem[]) {
    setItems(next);
    onSelectionChange?.(next.length);
    if (next.some((image) => image.status !== 'ready')) onInvalidate();
    else onReady(next.flatMap((image) => (image.status === 'ready' ? [image.blob] : [])));
  }

  async function select(files: File[]) {
    if (disabled || processing.current || !files.length) return;
    if (
      items.length + files.length > maxImages ||
      files.some(
        (file) =>
          !['image/png', 'image/jpeg'].includes(file.type) ||
          !file.size ||
          file.size > 5 * 1024 * 1024,
      )
    ) {
      setNotice(
        `PNG 또는 JPEG 이미지를 장당 5MB 이하, 최대 ${String(maxImages)}장까지 선택해 주세요.`,
      );
      return;
    }
    processing.current = true;
    const added: ImageItem[] = files.map(() => ({ id: crypto.randomUUID(), status: 'preparing' }));
    const previous = items;
    setNotice('');
    onInvalidate();
    onSelectionChange?.(previous.length + added.length);
    setItems([...previous, ...added]);
    const converted: ImageItem[] = [];
    for (let index = 0; index < files.length; index++) {
      const file = files[index];
      const item = added[index];
      if (!file || !item) continue;
      try {
        const blob = await maskImage(file, []);
        converted.push({ id: item.id, status: 'ready', blob });
      } catch {
        converted.push({ id: item.id, status: 'error' });
      }
    }
    if (!alive.current) return;
    processing.current = false;
    publish([...previous, ...converted]);
  }

  return (
    <>
      <input
        ref={inputRef}
        type="file"
        aria-label={`이미지 선택 (최대 ${maxImages}장, 장당 5MB)`}
        accept="image/png,image/jpeg"
        multiple
        hidden
        disabled={disabled || busy}
        onChange={(event) => {
          void select(Array.from(event.target.files ?? []));
          event.target.value = '';
        }}
      />
      {(items.length > 0 || notice) && (
        <section aria-label="이미지 첨부" className={styles.editor}>
          {items.length > 0 && <strong>첨부 이미지 {items.length}장</strong>}
          <div className={styles.images}>
            {items.map((image, index) => (
              <div key={image.id} className={styles.item}>
                {image.status === 'ready' && <Preview blob={image.blob} index={index} />}
                {image.status === 'preparing' && <p role="status">이미지 준비 중…</p>}
                {image.status === 'error' && (
                  <p role="alert">이미지를 읽지 못했어요. 제거하고 다시 선택해 주세요.</p>
                )}
                <Button
                  variant="ghost"
                  disabled={disabled || busy}
                  onClick={() => {
                    setNotice('');
                    publish(items.filter((item) => item.id !== image.id));
                  }}
                >
                  이미지 {index + 1} 제거
                </Button>
              </div>
            ))}
          </div>
          {notice && <p role="alert">{notice}</p>}
        </section>
      )}
    </>
  );
}
