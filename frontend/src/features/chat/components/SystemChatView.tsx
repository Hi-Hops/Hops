import { useRef } from 'react';
import { Link } from 'react-router';
import { useSession } from '@/features/auth';
import { ConnectionIndicator } from '@/features/realtime';
import {
  PendingTargets,
  ResolutionControls,
  SystemCommandButton,
  systemStatus,
  editableInquiryStatus,
  inquiryTitle,
  isResolvedProblem,
  resultMetaParts,
  useResultNotice,
} from '@/features/inquiry';
import { ApiError } from '@/shared/api/client';
import { paths } from '@/shared/config/paths';
import { displayChatTime, isToday } from '@/shared/lib/date';
import { ErrorState } from '@/shared/ui/ErrorState';
import { LoadingState } from '@/shared/ui/LoadingState';
import { MarkdownText } from '@/shared/ui/MarkdownText';
import { Button } from '@/shared/ui/Button';
import { StatusBadge } from '@/shared/ui/StatusBadge';
import typography from '@/shared/styles/chatTypography.module.css';
import controls from '@/shared/ui/Controls.module.css';
import { useSystemChat } from '../hooks/useSystemChat';
import { retryRunCommand } from '../api/systemChatApi';
import { useChatScroll } from '../hooks/useChatScroll';
import { ProblemStatusBar } from './ProblemStatusBar';
import { ProblemStatusContent } from './ProblemStatusContent';
import { ProgressSteps } from './ProgressSteps';
import { SystemMessageComposer } from './SystemMessageComposer';
import { SystemMessageRevision } from './SystemMessageRevision';
import { MessageImage } from './MessageImage';
import styles from './ChatView.module.css';

export function SystemChatView({ inquiryId }: { inquiryId: string }) {
  const chat = useSystemChat(inquiryId);
  const userName = useSession((s) => s.user?.name) ?? '나';
  const actor = useSession((s) => s.user?.id) ?? '';
  const storedInquiry = chat.inquiry.data;
  const inquiry = storedInquiry && {
    ...storedInquiry,
    problems: storedInquiry.problems.filter((problem) => problem.state !== 'OUT_OF_SCOPE'),
  };
  const { noticeOpen, closeNotice } = useResultNotice(actor, inquiry);
  const resolutions = (inquiry?.problems ?? []).flatMap((problem) => {
    const request = problem.activeResolutionRequest;
    return request ? [{ problem, request }] : [];
  });
  const messagesSignature = chat.items.map((m) => `${m.id}:${m.revision}`).join(',');
  const resolutionSignature = resolutions
    .map(({ request }) => `${request.id}:${request.requestRevision}`)
    .join(',');
  const activity = JSON.stringify({
    resolutions: resolutionSignature,
    run: chat.run,
    active: chat.active,
    trails: chat.trails,
    text: chat.live?.text,
  });
  const { log, observe, remember, bottom, cancelPrepend } = useChatScroll(
    inquiryId,
    messagesSignature,
    activity,
  );
  const loading = useRef(false);
  async function older() {
    if (!chat.messages.hasNextPage || chat.messages.isFetching || loading.current) return;
    loading.current = true;
    remember();
    const result = await chat.messages.fetchNextPage();
    if (result.isFetchNextPageError) cancelPrepend();
    loading.current = false;
  }
  const run = chat.run;
  if (chat.inquiry.isPending) return <LoadingState />;
  const readDenied = [chat.messages.error, chat.runQuery.error].some(
    (error) => error instanceof ApiError && error.status === 403,
  );
  if (chat.inquiry.isError || chat.subscription.denied || readDenied)
    return (
      <ErrorState
        title={
          chat.subscription.denied ||
          readDenied ||
          (chat.inquiry.error instanceof ApiError && chat.inquiry.error.status === 403)
            ? '이 문의를 볼 수 없어요'
            : '문의를 불러오지 못했어요'
        }
        onRetry={() => {
          void chat.inquiry.refetch();
          if (chat.messages.isError) void chat.messages.refetch();
          if (chat.runQuery.isError) void chat.runQuery.refetch();
        }}
      />
    );
  if (!inquiry) return null;
  const resolved = inquiry.status === 'RESOLVED';
  const closed = resolved || inquiry.status === 'CLOSED';
  const pendingAnswers = inquiry.problems.filter((problem) => problem.state === 'WAITING_USER');
  const showRemainingAnswers =
    pendingAnswers.length > 0 && inquiry.problems.some(isResolvedProblem);
  const title = inquiryTitle(storedInquiry);
  // 연결 상태 점은 가장 최근 Hops 라벨 하나에만 둔다. 분석 중에는 진행 표시의 라벨에 둔다.
  const lastAiId = chat.items.filter((m) => m.sender === 'AI').at(-1)?.id;
  const lastMessage = chat.items.at(-1);
  const meta = [
    ...resultMetaParts(inquiry),
    `${isToday(inquiry.createdAt) ? '오늘 ' : ''}${displayChatTime(inquiry.createdAt)} 시작`,
  ];
  // 답변이 끝난 실행의 진행 단계는 사라지지 않고 해당 답변 위에 접힌 완료 기록으로 남는다.
  const trailOf = (message: (typeof chat.items)[number]) =>
    message.sender === 'AI' && !(chat.active && message.id === run?.answerMessageId)
      ? chat.trails[message.id]
      : undefined;
  const steps = chat.trails[run?.answerMessageId ?? ''] ?? [
    {
      stepNo: 0,
      text:
        run?.status === 'QUEUED'
          ? '분석을 시작할 준비를 하고 있어요'
          : '문의 내용을 확인하고 있어요',
    },
  ];
  const visibleMessageIds = new Set(chat.items.filter((m) => m.sender === 'AI').map((m) => m.id));
  const guideAnswerId = ({ problem, request }: (typeof resolutions)[number]) =>
    request.source === 'GUIDE' ? problem.guide?.messageId : undefined;
  const renderResolution = (item: (typeof resolutions)[number]) => (
    <ResolutionControls
      key={item.request.id}
      request={item.request}
      problemTitle={inquiry.problems.length > 1 ? item.problem.summary : undefined}
      guideInChat={visibleMessageIds.has(guideAnswerId(item) ?? '')}
    />
  );
  return (
    <main className={`${styles.chat} ${typography.enlarged}`}>
      <div className={styles.workspace}>
        <section className={styles.conversation} aria-label="대화">
          <header className={styles.head}>
            <h1 id="chat-title" tabIndex={-1} title={`${inquiry.inquiryNumber} · ${title}`}>
              {title}
            </h1>
            <StatusBadge {...systemStatus(inquiry.status)} />
            <span className={styles.metadata}>{meta.join(' · ')}</span>
          </header>
          <div
            ref={log}
            className={styles.log}
            aria-label="대화 내역"
            onScroll={() => {
              observe();
              if ((log.current?.scrollTop ?? Infinity) < 120 && !chat.messages.isFetchNextPageError)
                void older();
            }}
          >
            {chat.messages.hasNextPage && (
              <Button
                variant="ghost"
                disabled={chat.messages.isFetching}
                onClick={() => {
                  void older();
                }}
              >
                이전 대화 불러오기
              </Button>
            )}
            {chat.messages.isError && (
              <ErrorState
                title="대화를 동기화하지 못했어요"
                onRetry={() => {
                  void (chat.messages.isFetchNextPageError ? older() : chat.messages.refetch());
                }}
              />
            )}
            {chat.items.map((message) => {
              const trail = trailOf(message);
              return (
                <article
                  key={message.id}
                  data-message-id={message.id}
                  className={message.sender === 'USER' ? styles.userRow : styles.aiRow}
                  aria-label={message.sender === 'USER' ? '사용자 메시지' : 'Hops 답변'}
                >
                  <div className={styles.author}>
                    {message.sender === 'AI' && (
                      <img src="/assets/hops-mark.svg" width="20" height="20" alt="" />
                    )}
                    <strong>{message.sender === 'USER' ? userName : 'Hops'}</strong>
                    {!chat.active && message.id === lastAiId && <ConnectionIndicator />}
                    <time dateTime={message.createdAt}>{displayChatTime(message.createdAt)}</time>
                  </div>
                  {trail && <ProgressSteps steps={trail} done />}
                  <div className={message.sender === 'USER' ? styles.userBubble : styles.aiBubble}>
                    {message.sender === 'AI' ? (
                      <MarkdownText text={message.content} />
                    ) : (
                      <p>{message.content}</p>
                    )}
                    {message.attachments?.map((attachment, position) => (
                      <div key={`${actor}:${attachment.id}`}>
                        <MessageImage
                          actor={actor}
                          inquiryId={inquiryId}
                          attachmentId={attachment.id}
                          position={position}
                        />
                      </div>
                    ))}
                  </div>
                  {message.sender === 'AI' &&
                    resolutions
                      .filter((item) => guideAnswerId(item) === message.id)
                      .map(renderResolution)}
                  {message.sender === 'USER' && !closed && (
                    <SystemMessageRevision
                      message={message}
                      inquiry={inquiry}
                      disabled={!chat.ready}
                    />
                  )}
                </article>
              );
            })}
            {chat.active && (
              <div role="status" className={styles.aiRow}>
                <div className={styles.author}>
                  <img src="/assets/hops-mark.svg" width="20" height="20" alt="" />
                  <strong>Hops</strong>
                  <ConnectionIndicator />
                </div>
                <ProgressSteps key={chat.run?.id} steps={steps} />
                {chat.live?.text && (
                  <p className={styles.aiBubble}>
                    {chat.live.text}
                    <span className={styles.cursor} aria-hidden="true" />
                  </p>
                )}
              </div>
            )}
            {chat.active && chat.runQuery.isError && (
              <ErrorState
                title="분석 상태를 확인하지 못했어요"
                onRetry={() => {
                  void chat.runQuery.refetch();
                }}
              />
            )}
            {resolutions
              .filter((item) => !visibleMessageIds.has(guideAnswerId(item) ?? ''))
              .map(renderResolution)}
            {run?.error && (
              <div className={styles.runError} role="alert">
                <strong>{run.error.message}</strong>
                <p>이미 저장된 메시지와 티켓은 유지돼요.</p>
                {run.error.retryable && ['FAILED', 'TIMED_OUT'].includes(run.status) && (
                  <>
                    <p>같은 메시지와 첨부 이미지로 다시 요청할 수 있어요.</p>
                    <SystemCommandButton
                      key={run.id}
                      operationKey={`run:${run.id}`}
                      createCommand={(requestId) =>
                        retryRunCommand(run.id, {
                          requestId,
                          expectedInquiryVersion: inquiry.inquiryVersion,
                        })
                      }
                      label="다시 보내기"
                      disabled={!editableInquiryStatus(inquiry.status)}
                    />
                  </>
                )}
              </div>
            )}
          </div>
          <ProblemStatusBar inquiry={inquiry} analyzing={chat.active} />
          {resolved && (
            <div className={styles.dock}>
              <footer className={styles.resolvedFooter}>
                <strong>이 문의는 종료됐어요</strong>
                <Link to={paths.home} className={`${controls.button} ${controls.secondary}`}>
                  새 문의 시작하기
                </Link>
              </footer>
            </div>
          )}
          {!closed && (
            <div className={styles.dock}>
              {showRemainingAnswers && (
                <div className={styles.remainingAnswers}>
                  <strong>답변이 필요한 문제 {pendingAnswers.length}건</strong>
                  <span>
                    {pendingAnswers[0]?.summary}
                    {pendingAnswers.length > 1 && ` 외 ${pendingAnswers.length - 1}건`}
                  </span>
                </div>
              )}
              <PendingTargets inquiry={inquiry} />
              <SystemMessageComposer
                inquiry={inquiry}
                disabled={!chat.ready}
                {...(lastMessage?.sender === 'AI' ? { replyToMessageId: lastMessage.id } : {})}
                // 불러온 메시지 기준이라 이전 페이지가 남아 있으면 적게 셀 수 있다. 서버가 최종 거부한다.
                usedImages={chat.items.reduce(
                  (count, message) => count + (message.attachments?.length ?? 0),
                  0,
                )}
                onStored={() => {
                  bottom();
                }}
              />
            </div>
          )}
        </section>
        <aside className={styles.rail} id="problem-confirmations" aria-labelledby="status-title">
          <h2 id="status-title">처리 현황</h2>
          <ProblemStatusContent
            inquiry={inquiry}
            analyzing={chat.active}
            noticeOpen={noticeOpen}
            onNoticeClose={closeNotice}
          />
        </aside>
      </div>
    </main>
  );
}
