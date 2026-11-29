import { expect, it } from 'vitest';
import type { StandardRequest } from '@/shared/api/types/hopsSystem1';
import { requestOverview } from './requestOverview';

it('F009-CONTRACT 이미지 관찰은 요약·정형 필드와 같아도 텍스트 원문과 구분해 출처를 표시한다', () => {
  const text = '실제 현상: 오류 창';
  const request: StandardRequest = {
    id: crypto.randomUUID(),
    problemId: crypto.randomUUID(),
    inquiryVersion: 1,
    summary: text,
    confirmedFacts: [
      { text, sourceMessageIds: [crypto.randomUUID()], knowledgeEvidenceIds: [] },
      {
        text,
        sourceMessageIds: [],
        knowledgeEvidenceIds: [],
        sourceImageObservationIds: [crypto.randomUUID()],
      },
    ],
    assumptions: [],
    unknowns: [],
    responsibleSystemCandidateId: null,
    responsibilityEvidenceIds: [],
    knowledge: [],
    details: {
      taskOrScreen: null,
      requestedAccess: null,
      businessPurpose: null,
      expectedBehavior: null,
      actualBehavior: '오류 창',
      occurredAt: null,
      currentWorkflow: null,
      desiredChange: null,
      acceptanceCriteria: [],
    },
  };
  expect(requestOverview(request).factGroups).toEqual([
    { label: '확인한 이미지 관찰', facts: [text] },
  ]);
});
