import { expect, it } from 'vitest';
import {
  readCase,
  readMessages,
  readRelated,
  readTicket,
  readTickets,
  readLogin,
} from './systemWire';
import { SystemMockBackend } from './systemMockBackend';
import { TEST_LOGINS } from '@/test/mockCredentials';

const id = () => crypto.randomUUID();
const time = '2026-11-18T00:00:00Z';
const image = { id: id(), mediaType: 'image/png', byteSize: 100 };
const message = {
  id: id(),
  inquiryId: id(),
  requestId: null,
  revision: 2,
  sequenceNo: 1,
  sender: 'USER',
  content: '',
  problemIds: [],
  attachments: [image],
  revisions: [{ revisionNo: 1, content: '', createdAt: time }],
  createdAt: time,
};
const page = (item: unknown) => ({ items: [item], nextBeforeSequenceNo: null });

it('F003-CONTRACT 이미지 단독 USER 원문·빈 정정 이력을 허용하고 첨부 없는 원문·AI·업무 원문에는 확대하지 않는다', () => {
  expect(readMessages(page(message)).items[0]?.content).toBe('');
  for (const invalid of [
    { ...message, attachments: [] },
    { ...message, attachments: undefined },
    { ...message, attachments: [image, image] },
    { ...message, attachments: null },
    { ...message, sender: 'AI' },
    { ...message, content: '  ' },
    { ...message, content: 'a\u0000b' },
    { ...message, content: '\ud800' },
    { ...message, revisions: [{ revisionNo: 1, content: ' ', createdAt: time }] },
  ])
    expect(() => readMessages(page(invalid))).toThrow();
  expect(() => readRelated({ items: [message], nextCursor: null })).toThrow();
});

it('F009-CONTRACT 이미지 관찰 출처를 선택 필드로 읽고 잘못된 식별자·중복·null을 거부한다', () => {
  const backend = new SystemMockBackend();
  try {
    const token = readLogin(
      backend.request('/api/v2/auth/login', 'POST', TEST_LOGINS.network, null),
    ).accessToken;
    const ticketId = readTickets(
      backend.request('/api/v2/tickets?scope=ASSIGNED_SYSTEMS', 'GET', undefined, token),
    ).items[0]?.id;
    if (!ticketId) throw new Error('합성 티켓 필요');
    const detail = readTicket(
      backend.request(`/api/v2/tickets/${ticketId}`, 'GET', undefined, token),
    );
    const fact = {
      text: '오류 창 표시',
      sourceMessageIds: [],
      knowledgeEvidenceIds: [],
      sourceImageObservationIds: [id()],
    };
    detail.standardRequest.confirmedFacts = [fact];
    expect(readTicket(detail).standardRequest.confirmedFacts[0]).toEqual(fact);
    for (const invalid of [
      null,
      ['bad'],
      [fact.sourceImageObservationIds[0], fact.sourceImageObservationIds[0]],
    ])
      expect(() =>
        readTicket({
          ...detail,
          standardRequest: {
            ...detail.standardRequest,
            confirmedFacts: [{ ...fact, sourceImageObservationIds: invalid }],
          },
        }),
      ).toThrow();
  } finally {
    backend.reset();
  }
});

it('F011-CONTRACT 텍스트 원문 없는 사례의 확인 이미지 출처를 보존하며 누락된 필드는 이전 응답과 호환한다', () => {
  const version = {
    id: id(),
    caseVersion: 1,
    state: 'DRAFT',
    ticketId: id(),
    problemId: id(),
    workRecordId: id(),
    resolutionRequestId: id(),
    systemId: id(),
    caseType: 'RECOVERY',
    problemStatement: '오류 창 표시',
    confirmedCause: null,
    title: '가상 사례',
    action: '복구',
    verification: '확인',
    applicability: '합성 환경',
    limitations: [],
    appliesToSystemVersion: null,
    accessScope: 'SYSTEM_STAFF',
    origin: 'SYNTHETIC',
    confirmationOrigin: 'HOPS_USER',
    sourceMessageIds: [],
    createdAt: time,
  };
  const detail = {
    version,
    approval: null,
    indexes: [],
    publication: { caseId: id(), caseVersion: 1, state: 'DRAFT', canSearch: false },
  };
  expect(readCase(detail).version.sourceImageObservationIds).toBeUndefined();
  const sources = [id()];
  expect(
    readCase({ ...detail, version: { ...version, sourceImageObservationIds: sources } }).version
      .sourceImageObservationIds,
  ).toEqual(sources);
  for (const invalid of [null, ['bad'], [sources[0], sources[0]]])
    expect(() =>
      readCase({ ...detail, version: { ...version, sourceImageObservationIds: invalid } }),
    ).toThrow();
});
