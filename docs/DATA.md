# 데이터 저장 계약 — PRD 1.44

상태: hops-system-1 목표 설계 · 외부 ID/필드와 저장 매핑·거래 경계 정의. Entity/DDL 작성·DB 적용·실행 검증은 별도다. [PRD](PRD.md)·[공통 계약](../specs/contracts/README.md)·[타입](../specs/contracts/DATA_TYPES.md#신규-계약-hops-system-1)을 따른다. 적용된 V1과 기존 계정/부서 데이터는 변경하지 않는다. [사례 복구·공개 중단 변경안](../specs/F011-case-lifecycle/RECOVERY_PROPOSAL.md)은 추가 저장 설계가 필요하다.

## 1. 데이터 정본

Spring의 PostgreSQL 업무 DB가 사용자·시스템 PRIMARY·문의·티켓·처리·확인·사례 승인·공개의 정본이다. Vector/Neo4j는 검색 파생 저장소이며 담당자/권한/해결 확정의 정본이 아니다. AI는 업무 원본에 직접 쓰지 않으며 같은 DB의 hops_knowledge 검색 schema와 별도 hops_ai_runtime RunLedger DB에 서비스 전용 권한으로 접근한다.

Ticket 내부 REST의 `agent_ticket_request`(V23)는 실행별 임시 문제 참조·서버 문제 UUID·최초 전체 요청·시도 횟수를 보존하는 전달 journal이다. WorkItem 정본은 기존 inquiry_problem의 creation_* 필드이며 별도 WorkItem Entity를 만들지 않는다. API로 업무 적용한 표준 요청은 AI 실행 실패/취소 후에도 다음 입력에서 읽는다. 상세는 [Ticket 도구 계약](../contracts/agents/TICKET_TOOLS.md)을 따른다.

## 2. 고정 카탈로그

세 시스템·기능10개·가상 사용자·현재 PRIMARY3개는 아래 catalogVersion=hops-demo-v1의 seed 작성 코드를 기준으로 한다. 가상 회사의 정본은 [가상 기업·시스템 정본](knowledge/VIRTUAL_COMPANY.md)이다. 아래 시스템 3개·기능 10개의 ID는 그대로 유효하지만, 부서·사용자(DEMO-001~004)·현재 PRIMARY 구성은 구 프론트 Mock 시연용이며 정본의 조직·직원·담당(한 사람이 한 시스템)을 따르지 않는다. 부서는 소속이다. 시스템 UUID는 `uuid5(NAMESPACE_URL,"hops-system-1.example/"+SystemCode)`, 기능은 `uuid5(NAMESPACE_URL,"hops-system-1.feature/"+SystemCode+"/"+기능코드)`다. 데이터는 모두 가상이며 로그인 비밀값을 포함하지 않는다. 아래 코드는 계약 호출 예시용 seed의 식별·관계를 설명하며 실제 DB 적재나 공통 지식·평가 데이터 선정을 뜻하지 않는다. 데이터 제작 범위는 [데이터 구축 계획](knowledge/DATASETS.md)을 따른다. 직원용 API에는 담당 관계 전체를 노출하지 않고 해당 DTO로 투영한다.

```javascript
const catalogVersion = "hops-demo-v1";
const department = {
  id: "2e3f4c5d-5c26-5026-94bd-1efac7067ff1",
  code: "DEMO_STAFF",
  name: "가상 IT서비스팀",
};
const systems = [
  {
    id: "3320ce84-c47c-592c-b599-6e968e12b0a3",
    code: "ELECTRONIC_APPROVAL", name: "전자결재",
    features: [
      { id: "8c3ade64-251a-5b46-ba24-7bacb5384900", name: "문서 작성" },
      { id: "5b540d0d-ef38-58b3-bfe6-9cfb5b20109e", name: "문서 조회" },
      { id: "74c8f41e-e3a1-5828-a317-2ccca15895c7", name: "결재 상태" },
      { id: "1da6defb-2244-5cc5-ae70-bc75d8c5d4d4", name: "첨부 열람" },
    ],
  },
  {
    id: "8ae35be5-1857-58c0-a478-e05b4217ff95",
    code: "COMMON_LOGIN", name: "공통 로그인",
    features: [
      { id: "213718e2-a478-56c0-a8ad-456b3607516c", name: "로그인·SSO" },
      { id: "0da3984c-7a69-5337-ba51-7b282f5f2659", name: "계정 접근" },
      { id: "7a361da4-7df4-592d-845f-75829318cd7c", name: "권한 신청" },
    ],
  },
  {
    id: "22d935d0-2ed8-58a7-a9b8-d73f717ed3c4",
    code: "FILE_SHARING", name: "파일 공유",
    features: [
      { id: "152e8439-1e01-5e26-9749-f77df1cb65fc", name: "파일 열람" },
      { id: "06bb5aba-b278-5cc1-9e5b-41c38e674991", name: "파일 공유" },
      { id: "b7b05865-02c9-5e39-a22e-d103b2a00057", name: "접근 권한" },
    ],
  },
];
const users = [
  {
    id: "f5b994d0-b857-5aba-bd46-2c49c7e8d1f0", employeeNo: "DEMO-001",
    name: "가상 문의자", department, roles: [], primarySystemIds: [],
  },
  {
    id: "291f55b2-1546-58d8-81a4-bfa73a8d072e", employeeNo: "DEMO-002",
    name: "가상 담당자", department, roles: [],
    primarySystemIds: [systems[0].id, systems[1].id],
  },
  {
    id: "d521afcc-4b74-52db-ac36-aabe9fb59707", employeeNo: "DEMO-003",
    name: "가상 업무 관리자", department, roles: ["BIZ_ADMIN"], primarySystemIds: [],
  },
  {
    id: "ca1fd3bb-10f4-5504-94da-704b8a5f394b", employeeNo: "DEMO-004",
    name: "가상 파일 담당자", department, roles: [], primarySystemIds: [systems[2].id],
  },
];
const primaryAssignments = systems.map((system) => {
  const owner = users.find((user) => user.primarySystemIds.includes(system.id));
  return {
    systemId: system.id,
    primaryUser: { id: owner.id, name: owner.name, department: owner.department },
  };
});
```

## 3. 버전과 원문

| 값 | 증가·불변 규칙 |
|---|---|
| inquiryVersion | 최초1, 사용자 메시지·정정·시스템 선택·보완 대상 확정 저장 시 증가. AI 메시지/처리/해결 응답은 증가시키지 않음 |
| message.revision | 같은 messageId·표시 순서를 유지하며 정정마다 증가, 원문 이력 보존 |
| ticketRevision | ticket.version+1, 최초1(DB version=0). 처리/정정 등 해당 업무 변경의 낙관 버전. 요청의 expected 값 불일치409 |
| requestRevision | 기존 message.payload 또는 ticket_event의 확인 메타데이터에서 투영. 최초1·응답 시2이며 원 처리 기록·가이드 출처를 유지 |
| caseVersion | 현재 DRAFT 편집 시 version_no 증가. 승인 뒤 읽기 전용이며 복수 승인 버전 병행은 후순위 |
| resultRevision | 문제별 티켓 생성 결과가 바뀔 때 증가. 접수 안내 모달 표시용 |

문제와 원 메시지는 원 문의에 속한다. 관련 원문 구간은 revision과 Unicode [start,end)를 보존하고 담당자 투영에서 다른 문제의 구간을 제외한다. 안전한 분리가 불가능하면 해당 표준 요청만 제공한다. 전체 원문은 문의에 남긴다.

## 4. 문제·표준 요청

한 문의의 독립 완료 조건을 문제로 나누고 같은 문제 ID를 재분석에도 유지한다. 한 증상의 원인 후보만으로 문제를 추가하지 않는다. 의도/처리 유형·사실/추정/미확인·보고/책임 시스템 후보와 출처를 별도로 둔다. 표준 요청 스냅샷은 원문·입력 버전·실행에 연결해 보존한다.

질문은 저장된 (problemId,bundleRef) 하나당 한 번만 세며 최대5다. 5회·시스템 미확인은 WAITING_SYSTEM을 보존하고 닫기/재접속으로 초기화하지 않는다. 명시적 보완 대상 선택은 원 메시지의 문제 연결 조작이며 추가 자유 질문 횟수를 늘리지 않는다.

## 5. 담당 관계와 티켓

현재 유효 PRIMARY는 `it_system.primary_owner_member_id`로 관리한다. 당시 확정 배정은 ticket의 assignee와 `ticket_assignment`에 남기며 PRIMARY 변경이 기존 티켓 assignee를 자동 수정하지 않는다. 현재 처리/조회 권한은 서버의 현재 PRIMARY다. 담당 변경 시 권한 세대 증가·구독 무효화와 저장을 연결한다.

## 6. 처리·확인

티켓의 PROGRESS는 실제 시도 기록이다. VERIFIED_RESOLUTION 또는 기능 요청의 IMPLEMENTED_VERIFIED에 실제 조치·검증을 기록해야 확인 요청을 생성한다. 기존 ticket/ticket_event와 inquiry_problem/message.payload에서 현재 확인 요청과 응답을 투영하고 별도 확인 테이블은 만들지 않는다. 문제별 현재 확인 요청은 하나로 관리하며 미해결이면 같은 티켓에서 처리를 계속하고 무응답은 대기를 유지한다.

## 7. 사례·공개

검증 기록 commit 뒤 Curator를 호출한다. 실행 실패·재사용할 내용 없음이 업무 기록을 취소하지 않는다. 현재 resolved_case는 원 처리 기록과 확인 응답·공개 범위·적용 버전에 연결한다. 승인 시 현재 PRIMARY·원 기록의 해결 확인·기능 구현/검증을 재검사한다. MVP는 현재 초안만 편집하고 승인 후에는 읽기 전용으로 두며, 복수 승인 버전 병행은 후순위다.

승인과 두 저장소 반영 성공은 별개다. 현재 resolved_case.version_no와 vector_status/graph_status의 양쪽 성공을 확인한 뒤 공개한다. 승인과 같은 거래에서 기존 knowledge_document/knowledge_document_version의 현재 CASE 스냅샷과 source_metadata.indexRequests의 VECTOR/NEO4J 요청을 보존한다. commit 뒤 전달 전 종료돼도 담당자가 현재 요청의 같은 jobId/attempt/digest/본문으로 멱등 재접수할 수 있다. [에이전트 I1.1](../contracts/agents/README.md#i11-승인-후-미전달-요청의-수동-복구)의 유효한 NOT_FOUND·권한·버전 조건을 적용한다. journal은 공개 명령 결과를 관리하며 요청 복구 정보는 상세 만료와 무관하게 보존한다. 새 테이블·추가 컬럼·반영 전체 이력은 만들지 않으며 미확인·실패·다른 버전 결과로 공개하지 않는다.

## 8. 보존·전환

업무 이력은 이번 MVP에서 삭제하지 않는다. journal/AI ledger 상세 재확인은24시간, 사용한 키/digest 표식과 업무 유일성은 이후에도 유지한다. 업무 DB와 AI runtime DB에 별도 계정을 사용한다. 새 프로필은 별도 가상 데이터로 검증 후 선택하며 기존 v0/Mock에 필드명 일괄 치환이나 자동 이관을 수행하지 않는다.

<a id="62-문제생성-작업티켓"></a>

## 9. hops-system-1 저장 제약안

초기 저장 설계는 [병합된 ERD PR #69](https://github.com/Hi-Hops/Hops/pull/69)의 22개 테이블을 바탕으로 아래 매핑과 [ERD6절](ERD.md#6-hops-system-1-공통-계약-보완)의 기존 컬럼·DTO 대응을 정리했다. 이후 V23의 에이전트 티켓 요청 테이블과 V25의 관계 데이터 테이블 8개가 추가됐다. 현재 물리 스키마는 [Flyway 마이그레이션](../backend/spring/hops/src/main/resources/db/migration/)에서 확인한다. 테이블·컬럼 변경 시 이 매핑과 ERD를 함께 갱신하며, 실제 DB 적용 여부는 환경별로 확인한다.

| 외부 개념 | 채택한 저장·거래 방식 |
|---|---|
| SupportedSystem / PRIMARY | it_system·system_feature. PRIMARY FK1명·ownership_version 증가, 영향 회원 policy_revision 갱신과 기존 구독 차단. 별도 담당 관계 Entity 없음 |
| WorkItem / workItemId | 별도 작업 테이블을 두지 않음. workItemId=problemId=inquiry_problem.id, 생성 outcome/기준 입력 버전/오류를 문제 행에 보존 |
| Ticket | ticket.inquiry_problem_id UNIQUE. 논리 workItemId는 같은 문제 FK에서 투영. ticket·초기 ticket_assignment·문제 STORED를 한 거래로 저장하고 commit 뒤 상태 통지 |
| 메시지·질문 | message+revision 원문 보존, 질문 번들은 AI 메시지의 문제별 metadata와 agent_run 적용 키로 중복 방지. 문제 행 잠금 안에서 count≤5 |
| 표준 요청 | standard_request 불변 스냅샷, UNIQUE(inquiry_problem_id,inquiry_version,agent_run_id)로 출처 보존. 현재 포인터는 최신 유효 결과에만 연결 |
| 처리·확인 | ticket/ticket_event·ticket_work_log와 inquiry_problem/message.payload로 현재 확인 상태·원 기록·가이드 revision 투영. 별도 확인 테이블 없음 |
| Curator / CASE | 원 검증 기록의 agent_run.task=CURATION과 resolved_case.source_work_log_id로 연결. 현재 초안의 version_no를 관리하고 승인 뒤 읽기 전용 |
| 반영·공개 | 현재 승인 버전의 결과는 resolved_case의 두 상태 컬럼, 요청 정본은 knowledge_document_version.source_metadata.indexRequests. 승인/요청 보존을 같은 거래로 저장하고 같은 키 재접수로 미전달 복구 |
| journal | idempotency_key에서 (actor_member_id,contract_version,idempotency_key) 유일·메서드/경로/본문 digest 고정, 결과 재확인 먼저 후 업무 버전 비교 |
| 후속 호출 | 업무 commit 뒤 Spring이 AI·색인·SSE 호출. 영속 이벤트 큐·재시작 자동 복구는 후순위이며 외부 호출 실패로 업무 저장을 취소하지 않음 |

PostgreSQL 격리는 READ COMMITTED, 잠금 순서는 Inquiry → problemId 정렬 → Ticket → CASE 버전이다. 같은 요청/작업 재전달은 먼저 기존 결과를 찾는다. 저장 후 HTTP 유실은 기존 결과를 반환하고, 조회 실패나404만으로 NOT_CREATED를 만들지 않는다. 현재 소유권 변경·버전 충돌은 재조회 후409이며 자동 덮어쓰지 않는다.

질문/AI 결과 적용·티켓·검증 기록/확인 상태·사례 승인·공개 상태 갱신은 각각 업무 거래로 저장한다. 외부 모델/Vector/Neo4j 호출은 commit 뒤 수행하고 현재 승인·버전·반영 결과를 서버가 검증한다. 업무 저장과 외부 호출 사이의 영속 전달 보장은 MVP 완료 조건에 넣지 않는다.

## 10. 물리 ERD 적용 기준

기준은 develop의 [PR #69](https://github.com/Hi-Hops/Hops/pull/69), merge commit `d896faeb2a0b132da2c3212cba408bf880d797cf`다. 이 초기 대조에서는 원본 22개 테이블의 기존 컬럼 보완과 DTO 투영을 [ERD6절](ERD.md#6-hops-system-1-공통-계약-보완)에 정리했다. 이후 추가된 V23·V25 테이블은 이 대조의 대상이 아니며 현재 스키마와 적용 확인 방법은 9절을 따른다. 원본 ERD 대조와 DDL/Entity/실제 DB 적용을 구분한다.

<a id="11-완성-erd-대조와-문서-pr-병합-기준"></a>

## 11. 완성 ERD 대조 결과와 병합 기준

### 11.1 대조 기준과 결과

기준 문서: [docs/ERD.md 원본](https://github.com/Hi-Hops/Hops/blob/d896faeb2a0b132da2c3212cba408bf880d797cf/docs/ERD.md), PR #69로 develop에 병합. E01~E10의 대조를 수행했고 값 변환과 저장 보완 방식을 아래처럼 결정했다. 이 결과는 실제 FK·트랜잭션·E2E를 실행한 결과가 아니다.

| 항목 | 대조 결과·채택 방식 | 반영 명세 |
|---|---|---|
| E01 시스템/PRIMARY | it_system.primary_owner_member_id·system_feature.it_system_id를 정본으로 사용. 별도 assignment Entity 없음. PrimaryAssignment는 systemId/primaryUser만 반환. 당시 배정은 ticket_assignment | F001/F007/F009 |
| E02 문제/작업/티켓 | inquiry_problem.id=problemId=workItemId, ticket.inquiry_problem_id UNIQUE. ticket_error_code만으로 미저장 확정 불가: creation_outcome/creation_input_version 추가 | F003/F005/F008/F010 |
| E03 원문/보완 | message.revision 초기1, message_revision은 과거 원문만 보존. message.payload의 문제/구간/번들 메타데이터로 연결하며 원문 수정과 보완 대상 변경을 구분 | F003/F004/F009 |
| E04 표준 요청 | confirmed_facts/assumptions/missing_items/type_detail/related_knowledge에 공통 타입 저장. 같은 입력 버전의 다른 run도 불변 스냅샷이므로 유일 키에 agent_run_id 포함 | F003/F008/F009 |
| E05 상태/버전 | 아래 변환표 사용. ticketRevision=ticket.version+1, expectedTicketRevision-1을 DB 비교에 사용. 문의 버전은 inquiry.version 그대로 | F002/F004/F005/F007/F009 |
| E06 처리/확인 | 기존 ticket/ticket_event·inquiry_problem/message.payload에 현재 확인 상태·출처·응답을 저장하고 ResolutionRequest DTO로 투영 | F006/F009/F011 |
| E07 CASE 버전 | resolved_case의 현재 초안과 version_no를 사용. 승인 뒤 내용은 읽기 전용이며 과거 승인 버전과 새 초안의 병행 관리는 후순위 | F009/F011 |
| E08 반영/공개 | 현재 resolved_case의 vector_status/graph_status와 승인 버전을 검증. 반영 시도 전체 이력 테이블은 후순위 | F011 |
| E09 AI 실행 | runId=agent_run.id, CASE_DRAFT↔task CURATION, INQUIRY↔agent_type INQUERY 변환. input_snapshot/validation_result로 입력/정책/최종 적용을 추적 | F002/F003/F004/F010/F011 |
| E10 journal/후속 호출 | 기존 idempotency_key의 현재 결과와 업무 유일성을 사용. commit 뒤 AI·색인·SSE 호출하며 영속 전달 큐는 추가하지 않음 | F002/F005/F010/F011 |

### 11.2 DB 값과 외부 값의 변환

| DB 값/원천 | hops-system-1 외부 값·규칙 |
|---|---|
| ticket.ticket_status OPEN / IN_PROGRESS / WAITING_CONFIRM / RESOLVED | TicketState WAITING / IN_PROGRESS / WAITING_CONFIRMATION / RESOLVED. DB 코드를 브라우저 필터로 직접 보내지 않음 |
| ticket.version 0부터 | ticketRevision=version+1. DB 허용 범위0~2,147,483,646, 외부1~2,147,483,647. expectedTicketRevision-1과 DB 버전을 비교해409 처리 |
| inquiry.inquiry_status | IN_PROGRESS / WAITING_USER / RESOLVED / CLOSED. CLOSED는 모든 문제가 OUT_OF_SCOPE이고 범위 안내가 저장된 문의에만 사용. 원본3종 CHECK는 ERD6.1절에서4종으로 보완하며 무응답 자동 종료는 없음 |
| problem CLARIFYING | 질문 응답 대기이면 WAITING_USER, 그 외 ANALYZING. 활성 실행 여부는 currentRun으로 별도 표시 |
| problem SYSTEM_PENDING / GUIDED / RESOLVED_WITHOUT_TICKET | WAITING_SYSTEM / WAITING_CONFIRMATION / RESOLVED. GUIDED는 원 가이드 확인 요청의 현재 상태와 함께 조회 |
| problem TICKET_CREATED | 연결 ticket의 WAITING/IN_PROGRESS이면 IN_SERVICE, 확인 대기면 WAITING_CONFIRMATION, 최종 완료면 RESOLVED |
| problem TICKET_FAILED 또는 생성 중 | creation_outcome이 PENDING/NOT_CREATED/UNKNOWN이면 TICKET_PENDING. 실패 코드·404·timeout만으로 NOT_CREATED를 만들지 않음. OUT_OF_SCOPE는 그대로 |
| work log PROGRESS / FAILED_ATTEMPT / RESOLVED / IMPLEMENTED | WorkRecordKind PROGRESS / FAILED_ATTEMPT / VERIFIED_RESOLUTION / IMPLEMENTED_VERIFIED. 완료 두 종류는 verification_result 필수 |
| access_level EMPLOYEE / STAFF | AccessScope EMPLOYEE / SYSTEM_STAFF |
| document_type EMPLOYEE_GUIDE / POLICY / STAFF_RUNBOOK / CASE | KnowledgeEvidence.kind GUIDE / POLICY / RUNBOOK / CASE. CASE는 현재 승인 resolved_case의 검색용 문서 스냅샷. 외부 documentId/documentVersion은 caseId/caseVersion이며 내부 문서 PK와 구분해 source_metadata로 연결·검증 |
| origin_type PRODUCTION / SYNTHETIC / DEMO_VERIFIED | KnowledgeOrigin OPERATIONAL / SYNTHETIC / DEMO_VERIFIED. is_synthetic=false만으로 OPERATIONAL을 추정하지 않음 |
| agent_run.task CURATION / agent_step.agent_type INQUERY | 외부 CASE_DRAFT / INQUIRY. 다른 실행/역할은 기존 외부 명칭 그대로. route GUIDE/REQUEST/SYMPTOM은 조회 내부 값 |
| agent_run CANCELLED | 외부 SUPERSEDED. QUEUED는 DB CHECK에 추가하고 started_at은 실제 시작 전 null |

변환표 밖 값은 안전한 INVALID_RESPONSE/프로토콜 오류이며 성공 상태로 치환하지 않는다. 업무 enum 변경이 필요한 경우 ERD와 DATA_TYPES/TARGET/WIRE·영향 spec을 함께 갱신한다.

### 11.3 JSONB와 조회 투영

| 저장 위치 | 결정한 내용·조회 규칙 |
|---|---|
| message.payload | 서버 관리 contractVersion, requestId:Uuid?(USER 최초 생성 명령·AI는null), answerRunId:Uuid?(AI 실행·USER는null), problemLinks[{problemId,revision,spans:[{start,end}]}](USER 메시지는 사용자가 고른 문제, 서버가 확인한 답변 대상 또는 분석 뒤 사실이 인용한 문제에 연결. 직전 AI 질문·안내의 대상이 하나면 다음 USER 메시지와 그 실행을 그 문제에 연결한다. 보완 후보가 여럿이고 대상을 정할 수 없으면 pendingTarget으로 저장한다), questionBundles[{problemId,bundleRef,requestedFields:string[]?}](requestedFields는 그 묶음이 물은 항목으로 AI 결과 QuestionProposal.requestedFields를 그대로 저장한다. 예전 메시지에는 없을 수 있다), guide:{problemId,text,evidenceIds}?, pendingTarget:boolean, reportedSystemId:Uuid?(첫 USER 메시지에서 사용자가 고른 시스템·그 밖에는 null 또는 키 없음, AI 전달 방식 미정), revisionRequestIds:{"차수":Uuid}(USER 메시지를 정정한 차수별 정정 요청 ID. 정정으로 시작한 Run 오류의 requestId. 처음 원문은 requestId), runRequestIds:{"runId":Uuid}(USER 메시지를 시작점으로 접수한 Run마다 그 Run을 접수한 공개 명령 ID. 전송·정정·보완 대상 확정과 대체된 분석 잇기 모두 기록하며 Run 오류의 requestId. 기록 없는 예전 Run은 revisionRequestIds·requestId), pendingTarget 메시지는 대상 확정 전까지 AI 입력 messages에서 제외, resolutionRequest:ResolutionRequest?(guide가 있는 AI 메시지의 GUIDE 해결 확인 요청 확인 메타데이터. source=GUIDE·sourceId=이 메시지·ticketId=null이며 형식은 ticket_event.after_data.resolutionRequest와 같다. 티켓 없는 문제의 Problem.activeResolutionRequest). guide.text는 GuideProposal.messageText이며 같은 AI 본문의 부분 문자열이고 인용 근거 승인 본문의 문단(빈 줄 기준, 문단 전체 일치)으로만 구성. 문의자 조회 때 guide.evidenceIds 근거 중 하나라도 지금 볼 수 없으면(삭제·승인 취소·담당자 전용 전환 등) 메시지 본문의 guide.text 부분(찾지 못하면 본문 전체)과 resolutionRequest.resultSummary를 숨김 문구로 바꿔 응답하고 저장값은 바꾸지 않음. 질문 번들 유일성/횟수 갱신은 문제 행 잠금 안에서 적용. 범위는 Unicode 코드 포인트 [start,end) |
| message_revision | revision_no는 보존한 과거 원문의 번호. 현재 content/revision은 message에서 읽고 둘을 합쳐 정정 이력 구성. 미수정 메시지는 revision1·이력[] |
| standard_request.system_candidates | [{systemId,evidenceIds}]와 현재 responsible_system_id 후보. confirmed_facts/assumptions는 EvidenceStatement[], missing_items는 string[], type_detail은 RequestDetails, related_knowledge는 KnowledgeEvidence[] |
| standard_request.publication_snapshot | V32의 nullable JSONB. 이미지 영향 문의에서 Spring이 검증한 업무 공개용 StandardRequestBody를 별도로 저장. 기존 분석 정본을 덮어쓰지 않는다. 담당자 공개는 현재 원문 구간·관찰 확인 상태로 재투영하며 유효하지 않은 관찰의 제목/본문을 제거한다. NULL인 이전 이미지 분석은 정본으로 fallback하지 않고 고정 문구로 가린다 |
| ticket_event.before_data/after_data | WORK_TYPE_CHANGED이면 {processingType,evidence:{messageIds:Uuid[],note:string?}}. 현재 담당자의 근거/사유와 실제 값 변경을 ticket.version 증가와 같은 거래로 기록 |
| ticket_assignment.evidence | 추가 JSONB {messageIds:Uuid[],note:string?}. 이전 시스템/담당자는 assigned_at/id 순서의 직전 이력에서 투영. AUTO의 actorId=null |
| agent_run.input_snapshot | 검증한 AiRunRequest 원본. 상담 answerMessageId는 run 접수 시 발급·고정하고 RunSummary로 투영. CURATION은 null. 모델/사용자 비밀값과 내부 사고 과정 제외. inquiry.current_run_id는 상담만 가리키며 CURATION은 trigger_work_log_id로 분리 |
| agent_run.validation_result | {policyRevision,inputDigest,resultDigest?,applied:boolean,appliedAt:time?,resources:ResourceRef[],caseGenerationState:GenerationState?}. resultDigest는 최종 AiResult의 canonical JSON SHA-256. 같은 run/digest는 재적용하지 않음 |
| resolved_case의 현재 행·기존 JSONB | CaseVersion은 현재 사례 컬럼과 confirmed_facts/relation_candidates 등 기존 JSONB의 출처·적용 조건에서 투영. Curator 초안 confirmed_facts는 {facts:EvidenceStatement[],limitations:string[],sourceMessageIds:Uuid[],sourceImageObservationIds?:Uuid[],imageObservationContext?:InputImageObservation[],knowledge:KnowledgeEvidence[]}로 출처를 보존하고 원문 revision·허용 구간은 curator_run의 불변 input_snapshot에서 확인한다. imageObservationContext는 모델 입력에 영향을 준 전체 확인 관찰의 불변 출처다. 현재 출처가 달라진 사례는 검토·승인·색인 원본·검색에서 숨긴다. relation_candidates의 evidenceIds는 검증된 USER 원문 또는 현재 버전·권한·시스템 범위를 재검증한 knowledge의 ID를 참조하며 이미지 관찰은 APPLIES_TO 근거만 허용한다. 승인 필드는 기존 approved_by_member_id/approved_at 사용. 승인 후 내용은 읽기 전용 |
| knowledge_document.source_data | {origin:KnowledgeOrigin,sourceRef,reviewPr,contentDigest,appliesToSystemVersion:string?,applicability:string}. 승인 manifest는 이 메타데이터의 버전 고정 반입 자료이며 문서와 버전의 review_status/현재 ACL/data_split=RAG를 매 검색 검사. origin/출처/조건은 knowledge_document_version.source_metadata에 버전별 고정 |
| knowledge_document_version.source_metadata의 CASE 기술 메타데이터 | caseId/caseVersion과 indexRequests:{VECTOR:IndexApplyRequest,NEO4J:IndexApplyRequest}. 승인 시 현재 문서 버전과 함께 원자 저장. 승인 본문·출처는 불변이고 indexRequests[store]만 FAILED 재시도 때 현재 attempt로 교체. CASE 행 잠금과 원 승인 버전·이전 attempt 대조. 본문 digest·공개 DTO·모델 입력에서 제외하며 journal 만료로 삭제하지 않음 |

상담의 answerMessageId는 예약된 UUID이며 최종 검증 전에는 message 행을 만들지 않는다. 성공 적용 시 그 ID의 AI message.content=AiResult.answer를 한 번 저장하고, 질문 번들·문제별 count·가이드 확인 메타데이터·agent_run 적용 표식/성공을 같은 거래로 갱신한다. 기존 message PK와 문의 잠금·동일 run/digest 적용 검사로 중복을 막는다. 공개 메시지 조회에는 COMPLETED 행만 포함하고 ChatMessage.requestId는 payload에서 투영한다. GUIDE의 sourceId는 이 AI message.id, resultSummary는 payload.guide.text다. 기존 테이블/JSONB를 사용하며 추가 채팅 테이블은 만들지 않는다. 전송·최종 병합은 [WIRE12.8절](../specs/contracts/WIRE_CONTRACT.md#128-채팅-송수신-완료-규칙)을 따른다.

knowledge_document_version.id는 내부 FK이고, 외부 documentId는 knowledge_document.id·documentVersion은 version_no다. CASE의 documentId는 resolved_case.id다. 공통 POLICY만 systemId=null을 허용하고 특정 시스템을 임의 배정하지 않는다. 시스템 없는 STAFF 공통 정책은 현재 PRIMARY가 있는 담당자 문맥에서만 허용한다. DEV/EVAL 자료는 검색에서 제외한다.

### 11.4 문서 병합과 실제 구현

원본 ERD 대조 결과를 바탕으로 추가 테이블 없이 기존 컬럼과 DTO를 변환한다. [ERD6절](ERD.md#6-hops-system-1-공통-계약-보완)의 컬럼·제약 보완은 ERD 3절 표와 Flyway V2~V21에 반영했다(#23). MVP 범위의 업무 동작은 구현 PR에서 적용한다.

Entity·Flyway의 저장·재조회·유일성·CHECK는 #23 Repository 테스트로 확인했다. DB 경합·서비스 권한·실제 모델/검색·브라우저 E2E는 구현 PR에서 검증한다. Spring이 중계하는 임시 답변 조각은 message의 저장 완료 행과 별개이며 ERD의 message_status만으로 실시간 연결이 구현됐다고 볼 수 없다. 현재 프론트/Mock은 `hops-system-1`으로 전환됐고 DB 상태·버전 변환은 Spring에서 연결해야 한다. 화면·어댑터의 실제 범위는 [프론트 기준](frontend/README.md#erd-대조-후-프론트-구현-범위)을 따른다.

GUIDE의 UNRESOLVED 응답은 기존 메시지의 확인 메타데이터와 원 안내를 보존한 채 문제를 CLARIFYING으로 돌리고 commit 뒤 새 상담 run을 호출한다. input.problems[].resolutionContext에 원 요청/안내 revision·UNRESOLVED를 넣고 activeRunId를 갱신한다. 질문 횟수는 유지한다. WORK_RECORD의 UNRESOLVED는 기존 ticket_event에 남기고 같은 티켓 IN_PROGRESS로 돌아가며 새 사람 처리 기록 전 CASE_DRAFT를 다시 실행하지 않는다.

### 11.5 관계 데이터 (증상·원인·확인 항목·질문 문구)

`RelationSource`([에이전트 설계 8절](ai/AGENT_ARCHITECTURE.md))의 1차 구현은 Spring이 관리하는 SQL 테이블이다. 이 절의 테이블은 11.4절의 "추가 테이블 없음" 기준에 대한 의도된 예외이며, 컬럼은 [ERD 3절 관계 데이터](ERD.md#관계-데이터)가 정하고 마이그레이션은 V25다(#191).

| 항목 | 규칙 |
|---|---|
| 테이블 | `relation_symptom`, `relation_cause`, `relation_check_item`, `relation_question_template`와 연결 `relation_symptom_cause`(MAY_HAVE_CAUSE), `relation_cause_check`(CHECKED_BY), `relation_case_symptom`(ADDRESSES), `relation_case_check`(USES_CHECK). `HAS_FEATURE`·`DEPENDS_ON`·`APPLIES_TO`는 `system_feature`·`it_system`·`resolved_case.it_system_id`가 이미 가진다. |
| 식별 | 노드의 `catalog_key`는 [정본 6.1절](knowledge/VIRTUAL_COMPANY.md#61-관계-카탈로그-증상원인확인-항목)의 ID(`sym-`·`cause-`·`check-`·`q-`)이며 유일하다. 행 ID는 `uuid5(NAMESPACE_URL, "hops-relation.example/" + 종류 + "/" + 키)`다. |
| 공개 범위 | 모든 행이 `access_level`(EMPLOYEE/STAFF)과 `review_status`(PENDING/APPROVED)를 가진다. 증상은 `EMPLOYEE`, 원인·확인 항목·연결은 `STAFF`, 질문 문구는 직원 공개일 때 `EMPLOYEE`다. |
| 직원 공개 | `relation_check_item.employee_disclosable`과 `relation_question_template.employee_disclosable`을 별도로 둔다. 직원 상담은 둘 다 true이고 승인된 문구만 쓴다. 문구가 true이면 `access_level`은 `EMPLOYEE`여야 한다(CHECK). 확인 항목이 직원 공개일 때만 문구를 두는 규칙은 시드 검사와 테스트가 확인한다. |
| 근거 | 모든 행이 `source_document_version_id`(문서 버전 FK)를 가진다. 근거 없는 연결은 만들 수 없다. 사례 연결의 근거는 그 사례의 CASE 문서 버전이다(문서 ID = `resolved_case.id`). |
| 원본 | 증상·원인·확인 항목과 그 연결은 코퍼스 런북·정책 front matter, 질문 문구는 `docs/knowledge/relations/questions.yml`, 사례 연결은 사례 카드의 `relation`이다. `scripts/knowledge/build_relation_seed.py`가 `R__seed_dev_relations.sql`을 만든다. |
| 한계 | 연결은 후보다. 연결만으로 현재 문의의 원인을 확정하지 않는다. 승인되지 않은 행은 상담에 공개하지 않는다. 검색·탐색 API는 이 절의 범위가 아니다(#194). |
