import { useEffect, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useSession } from '@/features/auth';
import { editableInquiryStatus } from '@/features/inquiry';
import { ApiError } from '@/shared/api/client';
import { apiErrorMessage } from '@/shared/api/errorMessage';
import { savedResource, sendSystemCommand } from '@/shared/api/systemCommands';
import { contentError, codePointLength } from '@/shared/lib/content';
import { useRetryAfter } from '@/shared/lib/useRetryAfter';
import { Button } from '@/shared/ui/Button';
import type { ChatMessage, InquiryResult } from '@/shared/api/types/hopsSystem1';
import {
  createInquiryCommand,
  getChatSystems,
  reviseMessageCommand,
  sendMessageCommand,
} from '../api/systemChatApi';
import { useSystemDrafts } from '../model/systemDraftStore';
import { uploadDraftImage } from '../api/imageUpload';
import { ImageAttachmentEditor } from './ImageAttachmentEditor';
import styles from './MessageComposer.module.css';

type SystemMessageComposerProps = {
  inquiry?: InquiryResult;
  revise?: ChatMessage;
  onStored: (inquiryId: string) => void;
  disabled?: boolean;
  focusKey?: string;
  /** 이 문의에 이미 첨부된 이미지 수. 서버가 문의 단위 한도를 최종 검사한다. */
  usedImages?: number;
  /** 입력을 시작할 때 화면에 보인 마지막 AI 답변. 전송·재확인 중에는 다른 답변으로 바꾸지 않는다. */
  replyToMessageId?: string;
};
const maxImagesPerInquiry = 5;
export function SystemMessageComposer({
  inquiry,
  revise,
  onStored,
  disabled = false,
  focusKey,
  usedImages = 0,
  replyToMessageId,
}: SystemMessageComposerProps) {
  const actor = useSession((s) => s.user?.id);
  const key = `${actor ?? ''}:${revise ? `revision:${revise.id}` : (inquiry?.id ?? 'new')}`;
  const draft = useSystemDrafts((s) => s.drafts[key]);
  const images = useSystemDrafts((s) => s.images[key]);
  const draftImages = images ?? [];
  const content = draft?.content ?? revise?.content ?? '';
  const systemId = draft?.systemId ?? null;
  const pending = draft?.pending ?? null;
  const locked = useRef(false);
  const input = useRef<HTMLTextAreaElement>(null);
  const imageInput = useRef<HTMLInputElement>(null);
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const busy = busyKey === key;
  const [notice, setNotice] = useState('');
  const [selection, setSelection] = useState<{ key: string; count: number } | null>(null);
  const [editorVersion, setEditorVersion] = useState(0);
  const selectedImages = selection?.key === key ? selection.count : 0;
  const activeKey = useRef(key);
  const alive = useRef(false);
  useEffect(() => {
    activeKey.current = key;
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, [key]);
  const { remaining, wait } = useRetryAfter();
  const client = useQueryClient();
  const catalog = useQuery({
    queryKey: ['hops-system-1', 'systems', actor],
    queryFn: ({ signal }) => getChatSystems(signal),
    enabled: !inquiry && Boolean(actor),
  });
  useEffect(() => {
    if (!inquiry || revise) input.current?.focus();
  }, [focusKey, inquiry, revise]);
  const blocked = disabled || Boolean(inquiry && !editableInquiryStatus(inquiry.status));
  const imageFeature = import.meta.env.VITE_CHAT_IMAGE_ATTACHMENTS === 'true' && !revise;
  const hasImages = revise
    ? Boolean(revise.attachments?.length)
    : Boolean(imageFeature && draftImages.length);
  const invalid = contentError(content, hasImages);
  const unfinishedUpload = draftImages.some((image) => image.attempted && !image.attachmentId);
  // 업로드가 끝나고 메시지가 거부되면(예: 문의 한도 초과) 이미지를 다시 고를 수 있어야 한다.
  const imageEditingLocked = unfinishedUpload;
  const imageSlots = Math.max(0, maxImagesPerInquiry - usedImages);
  const imagesNotReady = selectedImages > 0 && draftImages.length !== selectedImages;
  async function submit(confirm = false) {
    if (
      locked.current ||
      blocked ||
      remaining > 0 ||
      (!confirm && (invalid || pending || imagesNotReady || unfinishedUpload)) ||
      (!pending && (Boolean(invalid) || imagesNotReady))
    )
      return;
    locked.current = true;
    setBusyKey(key);
    setNotice('');
    let messageAttempted = Boolean(pending);
    try {
      const attachmentIds: string[] = [];
      if (!pending && imageFeature) {
        const currentImages = [...(useSystemDrafts.getState().images[key] ?? [])];
        for (let index = 0; index < currentImages.length; index++) {
          const image = currentImages[index];
          if (!image) continue;
          if (!image.attachmentId) {
            useSystemDrafts.getState().setImages(
              key,
              currentImages.map((item, i) => (i === index ? { ...item, attempted: true } : item)),
            );
            const attachmentId = await uploadDraftImage(image, (requestId) => {
              if (useSession.getState().user?.id !== actor)
                throw new DOMException('계정이 변경됐습니다.', 'AbortError');
              currentImages[index] = { ...image, requestId, attempted: true };
              useSystemDrafts.getState().setImages(key, [...currentImages]);
            });
            if (useSession.getState().user?.id !== actor) return;
            currentImages[index] = {
              ...(currentImages[index] ?? image),
              attempted: true,
              attachmentId,
            };
            useSystemDrafts.getState().setImages(key, [...currentImages]);
            if (!alive.current || activeKey.current !== key) return;
          }
          const id = currentImages[index]?.attachmentId;
          if (id) attachmentIds.push(id);
        }
      }
      const request =
        pending ??
        (!inquiry
          ? createInquiryCommand({
              requestId: crypto.randomUUID(),
              content,
              reportedSystemId: systemId,
              ...(attachmentIds.length ? { attachmentIds } : {}),
            })
          : revise
            ? reviseMessageCommand(inquiry.id, revise.id, {
                requestId: crypto.randomUUID(),
                expectedInquiryVersion: inquiry.inquiryVersion,
                expectedMessageRevision: revise.revision,
                content,
              })
            : sendMessageCommand(inquiry.id, {
                requestId: crypto.randomUUID(),
                expectedInquiryVersion: inquiry.inquiryVersion,
                content,
                problemIds: [],
                ...(attachmentIds.length ? { attachmentIds } : {}),
                ...(imageFeature && !attachmentIds.length && draft?.replyToMessageId
                  ? { replyToMessageId: draft.replyToMessageId }
                  : {}),
              }));
      useSystemDrafts.getState().set(key, { content, systemId, pending: request });
      messageAttempted = true;
      const resource = savedResource(await sendSystemCommand(request, confirm), 'INQUIRY');
      if (useSession.getState().user?.id !== actor) return;
      if (revise) useSystemDrafts.getState().remove(key);
      else {
        useSystemDrafts.getState().set(key, { content: '', systemId: null, pending: null });
        useSystemDrafts.getState().setImages(key, []);
      }
      if (!alive.current || activeKey.current !== key) return;
      setSelection({ key, count: 0 });
      setEditorVersion((version) => version + 1);
      void client.invalidateQueries({ queryKey: ['inquiries'] });
      void client.invalidateQueries({ queryKey: ['hops-system-1'] });
      onStored(resource.id);
    } catch (error) {
      if (useSession.getState().user?.id !== actor) return;
      if (error instanceof ApiError) {
        wait(error.retryAfterSeconds);
        if (messageAttempted && (error.status === 409 || error.status === 400)) {
          useSystemDrafts.getState().set(key, { content, systemId, pending: null });
          void client.invalidateQueries({ queryKey: ['hops-system-1'] });
        }
      }
      if (alive.current && activeKey.current === key)
        setNotice(apiErrorMessage(error, '저장 결과를 확인하지 못했어요.'));
    } finally {
      locked.current = false;
      if (alive.current) setBusyKey((current) => (current === key ? null : current));
    }
  }
  return (
    <div className={`${styles.container} ${!inquiry ? styles.home : ''}`}>
      <form
        className={styles.composer}
        onSubmit={(e) => {
          e.preventDefault();
          void submit();
        }}
      >
        <label className={styles.label} htmlFor={`system-message-${key}`}>
          {revise ? '정정 내용' : !inquiry ? '문의 내용' : '메시지 입력'}
        </label>
        {revise && <p>서버의 현재 원문: {revise.content}</p>}
        <textarea
          id={`system-message-${key}`}
          ref={input}
          value={content}
          disabled={blocked || busy || Boolean(pending) || unfinishedUpload}
          placeholder={
            !inquiry ? '예: 전자결재에서 문서를 열 수 없어요' : '추가 정보나 새 질문을 입력하세요'
          }
          onChange={(e) => {
            useSystemDrafts.getState().set(key, {
              content: e.target.value,
              systemId,
              pending: null,
              replyToMessageId: content
                ? (draft?.replyToMessageId ?? null)
                : (replyToMessageId ?? null),
            });
          }}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
              e.preventDefault();
              void submit();
            }
          }}
          aria-invalid={Boolean(invalid && content)}
        />
        {imageFeature && imageSlots === 0 && draftImages.length === 0 && (
          <p className={styles.helper}>
            이 문의에는 이미지를 최대 {maxImagesPerInquiry}장까지 첨부할 수 있어요.
          </p>
        )}
        {imageFeature && (imageSlots > 0 || draftImages.length > 0) && (
          <>
            <ImageAttachmentEditor
              inputRef={imageInput}
              initialImages={draftImages.map((image) => image.blob)}
              maxImages={imageSlots}
              key={`${key}:${String(editorVersion)}`}
              disabled={blocked || busy || Boolean(pending) || imageEditingLocked}
              onSelectionChange={(count) => {
                setSelection({ key, count });
              }}
              onInvalidate={() => {
                useSystemDrafts.getState().setImages(key, []);
              }}
              onReady={(blobs) => {
                useSystemDrafts.getState().setImages(
                  key,
                  blobs.map((blob) => ({
                    blob,
                    requestId: crypto.randomUUID(),
                    attachmentId: null,
                    attempted: false,
                  })),
                );
              }}
            />
          </>
        )}
        <div className={styles.bar}>
          <div className={styles.toolbarLeft}>
            {imageFeature && (
              <button
                type="button"
                className={styles.attachButton}
                aria-label="이미지 첨부"
                title={
                  imageSlots === 0
                    ? '이미지는 문의당 최대 5장까지 첨부할 수 있어요'
                    : '이미지 첨부 (PNG·JPG, 장당 5MB)'
                }
                disabled={
                  blocked || busy || Boolean(pending) || imageEditingLocked || imageSlots === 0
                }
                onClick={() => imageInput.current?.click()}
              >
                <svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true">
                  <rect
                    x="3"
                    y="3"
                    width="18"
                    height="18"
                    rx="3"
                    stroke="currentColor"
                    strokeWidth="1.7"
                  />
                  <circle cx="8.5" cy="8.5" r="1.5" fill="currentColor" />
                  <path
                    d="m21 15-5-5L5 21"
                    stroke="currentColor"
                    strokeWidth="1.7"
                    strokeLinecap="round"
                    strokeLinejoin="round"
                  />
                </svg>
              </button>
            )}
            {!inquiry && (
              <>
                <label className={styles.label} htmlFor="reported-system">
                  보고 시스템
                </label>
                <select
                  id="reported-system"
                  value={systemId ?? ''}
                  disabled={busy || Boolean(pending) || unfinishedUpload}
                  onChange={(e) => {
                    useSystemDrafts.getState().set(key, {
                      content,
                      systemId: e.target.value || null,
                      pending: null,
                    });
                  }}
                >
                  <option value="">시스템 선택</option>
                  {catalog.data?.map((s) => (
                    <option key={s.id} value={s.id}>
                      {s.name}
                    </option>
                  ))}
                </select>
              </>
            )}
          </div>
          <span className={styles.keyboardHint}>Enter 전송 · Shift+Enter 줄바꿈</span>
          <span className={styles.count}>{codePointLength(content).toLocaleString()} / 4,000</span>
          <Button
            type="submit"
            isLoading={busy}
            disabled={
              blocked ||
              busy ||
              remaining > 0 ||
              Boolean(invalid) ||
              Boolean(pending) ||
              unfinishedUpload ||
              imagesNotReady
            }
          >
            {revise ? '정정 저장' : !inquiry ? '질문하기 ↑' : '보내기 ↑'}
          </Button>
        </div>
      </form>
      {catalog.isError && !inquiry && (
        <p role="alert">
          시스템 목록을 불러오지 못했어요. 시스템을 선택하지 않고 문의할 수 있어요.
        </p>
      )}
      {invalid && content && <p role="alert">{invalid}</p>}
      {notice && <p role="status">{notice}</p>}
      {pending && (
        <Button
          variant="secondary"
          disabled={busy || remaining > 0 || blocked}
          onClick={() => {
            void submit(true);
          }}
        >
          같은 요청 결과 확인
        </Button>
      )}
      {!pending && unfinishedUpload && (
        <Button
          variant="secondary"
          disabled={busy || remaining > 0 || blocked}
          onClick={() => {
            void submit(true);
          }}
        >
          이미지 업로드 다시 시도
        </Button>
      )}
      {remaining > 0 && <p role="status">{remaining}초 후 다시 요청할 수 있어요.</p>}
    </div>
  );
}
