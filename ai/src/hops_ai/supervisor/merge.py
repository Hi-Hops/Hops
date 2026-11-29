"""역할별 결과를 검증한 뒤 새 State로 반영한다. 입력과 누적 사용량은 변경하지 않는다."""

from collections.abc import Sequence

from pydantic import ValidationError

from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.execution import RunKind
from hops_ai.contracts.roles import (
    AuthorizedKnowledgeRef,
    CuratorResult,
    InquiryResult,
    KnowledgeResult,
    ProblemAnalysis,
    RoleResult,
    TicketResult,
)
from hops_ai.contracts.wire import (
    KnowledgeEvidence,
    ProblemProposal,
    RequestDetails,
    TicketExecution,
)
from hops_ai.harness.errors import OutputRejected, RetrievalUnavailable
from hops_ai.rules.analysis import validate_analysis
from hops_ai.rules.assessment import check_item_ids, validate_assessment
from hops_ai.rules.progress import (
    get_problem_message_ids,
    validate_evidence_scope,
)
from hops_ai.rules.proposals import (
    validate_details,
    validate_guide,
    validate_problem_ref,
    validate_statements,
    validate_ticket,
)
from hops_ai.supervisor.policy import validate_role_for_run
from hops_ai.supervisor.state import SupervisorState
from hops_ai.supervisor.validation import ensure_active, validate_questions


def _prepare_merge(state: SupervisorState, role: AgentRole, result: RoleResult) -> bool:
    """예약한 역할 호출인지 확인한다. 같은 호출의 동일 결과 재전달은 False를 반환한다."""
    if state["phase"] != "RUNNING" or state["finalResult"] is not None:
        raise OutputRejected("실행 중인 상태에서만 역할 결과를 반영할 수 있다")
    ensure_active(state)
    validate_role_for_run(RunKind(state["input"].kind), role)
    previous = state["roleResults"].get(result.invocationId)
    if previous is not None:
        if previous != result:
            raise OutputRejected("같은 호출 ID의 결과가 달라졌다")
        return False
    if result.invocationId not in state["pendingCalls"] or state["activeRole"] != role:
        raise OutputRejected("실행기가 예약하지 않은 역할 호출 결과다")
    return True


def _complete_merge(state: SupervisorState, result: RoleResult) -> SupervisorState:
    """검증 완료 결과를 보존하고 해당 호출의 예약을 해제한다."""
    return {
        **state,
        "activeRole": None,
        "pendingCalls": state["pendingCalls"] - {result.invocationId},
        "roleResults": {**state["roleResults"], result.invocationId: result.model_copy(deep=True)},
    }


def _preserve_inquiry_problem(
    previous: ProblemProposal, proposal: ProblemProposal
) -> ProblemProposal:
    """Inquiry의 단순 누락을 보완하고 모호한 확인 사실 교체는 거부한다.

    확인 사실을 줄이기만 한 결과는 기존 목록을 유지한다. 새 사실을 추가하려면
    기존 사실도 함께 전달해야 한다. 기존 일부를 빼면서 다른 사실을 넣으면 단순
    누락인지 정정인지 구분할 계약이 없으므로 임의로 합치거나 삭제하지 않고 거부한다.
    사실 철회는 별도 정정 계약 또는 서버가 정정한 다음 입력 스냅샷이 필요하다.

    상세 필드의 None은 삭제 명령이 아니라 누락으로 취급한다. 명시한 non-null 값은
    갱신할 수 있지만 서버가 확인한 수용 조건은 누락해도 보존하고 임의 강등은 막는다.
    추정·미확인 목록은 Inquiry가 현재 분석으로 갱신하며 이 함수가 과거 값을 덧붙이지 않는다.

    Returns:
        기존 State·입력과 가변 목록을 공유하지 않는 보완된 문제 제안.
    """
    missing_facts = [fact for fact in previous.facts if fact not in proposal.facts]
    new_facts = [fact for fact in proposal.facts if fact not in previous.facts]
    if missing_facts and new_facts:
        raise OutputRejected("확인 사실을 누락하면서 새 사실로 교체할 수 없다")
    facts = proposal.facts if new_facts else previous.facts

    fields = {}
    for name in RequestDetails.model_fields:
        if name == "acceptanceCriteria":
            continue
        value = getattr(proposal.details, name)
        fields[name] = value if value is not None else getattr(previous.details, name)

    criteria = list(proposal.details.acceptanceCriteria)
    for criterion in previous.details.acceptanceCriteria:
        if criterion.confirmation != "CONFIRMED":
            continue
        if any(item.text == criterion.text and item != criterion for item in criteria):
            raise OutputRejected("서버가 확인한 수용 조건을 임의로 변경할 수 없다")
        if criterion not in criteria:
            criteria.append(criterion)
    details = RequestDetails(**fields, acceptanceCriteria=criteria)
    candidate = proposal.model_copy(update={"facts": facts, "details": details})
    return candidate.model_copy(deep=True)


def merge_inquiry_result(state: SupervisorState, result: InquiryResult) -> SupervisorState:
    """문의 분석 결과의 문제·질문을 검증하고 새 State로 반환한다.

    기존 UUID는 입력의 문제와 대조하고 신규 문제는 new: 참조만 허용한다.
    질문은 문제당 하나만 허용하며 동일 bundleRef·동일 내용의 재전달은 추가하지 않는다.
    기존 확인 사실·상세 값의 단순 누락은 보존하며 모호한 사실 교체는 거부한다.
    서버가 확인한 보고 시스템은 모델이 바꾸지 못한다. null 제안은 누락으로 보고
    서버 값을 유지하며, 서버 입력부터 미확인인 경우에는 최초 식별을 허용한다.
    검증 실패 시 전달받은 State와 Spring의 questionCount는 그대로 유지한다.

    Args:
        state: Inquiry 호출이 예약된 RUNNING State.
        result: 해당 invocationId의 문제·질문 제안. 입력·권한·사용량 필드는 받지 않는다.

    Returns:
        문제와 질문을 반영하고 해당 호출 예약을 해제한 새 State.

    Raises:
        OutputRejected: 잘못된 참조·출처·질문 한도·중복 결과 또는 역할 경계 위반.
    """
    try:
        result = InquiryResult.model_validate(result.model_dump(mode="json"))
    except ValidationError:
        raise OutputRejected("역할 결과의 형식이 계약과 다르다") from None
    if not _prepare_merge(state, AgentRole.INQUIRY, result):
        return state
    problems = dict(state["problems"])
    seen: set[str] = set()
    systems = {system.id for system in state["input"].systems}
    for proposal in result.problems:
        if proposal.problemRef in seen:
            raise OutputRejected("한 역할 결과에 같은 문제 참조가 중복됐다")
        seen.add(proposal.problemRef)
        if not proposal.problemRef.startswith("new:"):
            validate_problem_ref(state, proposal.problemRef)
        if (
            proposal.reportedSystemCandidateId is not None
            and proposal.reportedSystemCandidateId not in systems
        ):
            raise OutputRejected("제안한 보고 시스템이 지원 목록에 없다")
        original = next(
            (item for item in state["input"].problems if item.id == proposal.problemRef), None
        )
        if original is not None and original.reportedSystemId is not None:
            if proposal.reportedSystemCandidateId not in (None, original.reportedSystemId):
                raise OutputRejected("서버가 확인한 보고 시스템을 모델이 변경할 수 없다")
            proposal = proposal.model_copy(
                update={"reportedSystemCandidateId": original.reportedSystemId}
            )
        if proposal.processingType == "INCIDENT" and (
            original is None or original.processingType != "INCIDENT"
        ):
            raise OutputRejected("모델이 새 장애를 확정할 수 없다")
        if proposal.problemRef in problems:
            proposal = _preserve_inquiry_problem(problems[proposal.problemRef], proposal)
        if (
            proposal.problemRef in state["ticketProposals"]
            and problems[proposal.problemRef] != proposal
        ):
            raise OutputRejected("티켓 제안 후 원 문제를 변경할 수 없다")
        validate_statements(state, proposal.facts, problem_ref=proposal.problemRef, confirmed=True)
        validate_statements(
            state, proposal.assumptions, problem_ref=proposal.problemRef, confirmed=False
        )
        validate_details(state, proposal.problemRef, proposal.details)
        problems[proposal.problemRef] = proposal
    questions = dict(state["questions"])
    for question in result.questions:
        key = (question.problemRef, question.bundleRef)
        if key in questions and questions[key] != question:
            raise OutputRejected("같은 질문 묶음의 내용이 달라졌다")
        questions[key] = question
    observations = dict(state["imageObservations"])
    sources = {
        image.attachmentId: (message, image)
        for message in state["input"].messages
        for image in message.imageAttachments
    }
    for item in result.imageObservations:
        source = sources.get(item.attachmentId)
        if source is None or (item.messageId, item.messageRevision) != (
            source[0].id,
            source[0].revision,
        ):
            raise OutputRejected("이미지 관찰의 출처가 실행 입력과 다릅니다")
        if item.problemRef not in seen:
            raise OutputRejected("이미지 관찰이 이번 Inquiry의 문제를 참조하지 않습니다")
        if source[1].analysisProblemIds:
            if item.problemRef not in source[1].analysisProblemIds:
                raise OutputRejected("이미지 관찰이 선택한 분석 범위를 벗어났습니다")
        elif item.messageId not in get_problem_message_ids(state, item.problemRef):
            raise OutputRejected("이미지 관찰의 메시지가 해당 문제의 허용 출처가 아닙니다")
        if item.questionRef is not None and (item.problemRef, item.questionRef) not in questions:
            raise OutputRejected("이미지 관찰의 질문 참조가 올바르지 않습니다")
        if item.observationRef in observations and observations[item.observationRef] != item:
            raise OutputRejected("같은 이미지 관찰 참조의 내용이 변경됐습니다")
        observations[item.observationRef] = item.model_copy(deep=True)
    if len(observations) > 15 or any(
        sum(item.attachmentId == other.attachmentId for other in observations.values()) > 3
        for item in observations.values()
    ):
        raise OutputRejected("이미지 관찰이 실행 한도를 넘었습니다")
    analysis = dict(state["analysis"])
    analyzed: set[str] = set()
    for item in result.analysis:
        if item.problemRef not in seen or item.problemRef in analyzed:
            raise OutputRejected("분석이 이번 결과의 문제와 다르거나 같은 문제가 중복됐다")
        analyzed.add(item.problemRef)
        validate_analysis(
            {**state, "imageObservations": observations}, item, problems[item.problemRef]
        )
        analysis[item.problemRef] = _preserve_analysis(analysis.get(item.problemRef), item)
    candidate = {
        **state,
        "problems": problems,
        "questions": questions,
        "analysis": analysis,
        "imageObservations": observations,
    }
    validate_questions(candidate)
    return _complete_merge(candidate, result)


def _preserve_analysis(
    previous: ProblemAnalysis | None, latest: ProblemAnalysis
) -> ProblemAnalysis:
    """최신 분석으로 대체하되, 빈 목록은 삭제가 아니라 누락으로 보고 이전 값을 유지한다.

    모델은 호출마다 다시 추출하므로 한 번의 빈 응답이 앞서 얻은 검색 힌트를 지우면 안 된다.
    """
    if previous is None:
        return latest.model_copy(deep=True)
    return latest.model_copy(
        update={
            "keywords": latest.keywords
            if latest.keywords or latest.imageKeywords
            else previous.keywords,
            "imageKeywords": latest.imageKeywords
            if latest.keywords or latest.imageKeywords
            else previous.imageKeywords,
            "featureCandidates": latest.featureCandidates or previous.featureCandidates,
            # 입력 스냅샷은 실행 중 불변이다. 같은 실행의 재추출이 빠뜨린 판독 정보를 잃지 않되,
            # 같은 첨부·항목의 새 판독(null 포함)이 있으면 최신 값으로 교체한다.
            "imageFields": list(
                {
                    (hint.attachmentId, hint.field): hint
                    for hint in (*previous.imageFields, *latest.imageFields)
                }.values()
            ),
        },
        deep=True,
    )


def merge_knowledge_result(
    state: SupervisorState,
    result: KnowledgeResult,
    *,
    authorized_refs: list[AuthorizedKnowledgeRef],
    verified_evidence: Sequence[KnowledgeEvidence] = (),
) -> SupervisorState:
    """권한 확인된 검색 근거와 안내를 병합한 새 State를 반환한다.

    authorized_refs와 verified_evidence는 신뢰된 검색 어댑터가 Spring의 현재 권한과
    원문·청크 digest를 검증한 뒤 전달한다. 모델 출력이나 검색 점수로 만들지 않는다.
    문서 전체 digest를 발췌문 해시와 직접 비교하지 않고, 역할이 돌려준 각 근거가
    검증된 근거 객체와 모든 필드에서 일치하는지 확인한다. 문서 참조만으로는 부족하다.
    같은 근거 ID의 다른 내용은 거부하고 검색 오류를 EMPTY로 바꾸지 않는다.

    Args:
        state: Knowledge 호출이 예약된 RUNNING State.
        result: 검색 상태·근거와 선택적인 안내 제안.
        authorized_refs: 어댑터가 현재 권한과 본문 digest를 확인한 문서 버전 목록.
        verified_evidence: 같은 어댑터가 검증한 원본 근거 객체. 결과와 따로 전달하며
            FOUND에는 해당 근거가 반드시 있어야 한다. EMPTY에는 빈 목록을 허용한다.

    Returns:
        기존 근거를 보존하고 검증된 새 근거·안내를 반영한 State.

    Raises:
        OutputRejected: 문서 버전·접근 범위·근거 ID 충돌·안내 구성 오류.
        RetrievalUnavailable: 검색 시스템 오류. 기존 근거와 State는 보존한다.
    """
    try:
        result = KnowledgeResult.model_validate(result.model_dump(mode="json"))
    except ValidationError:
        raise OutputRejected("역할 결과의 형식이 계약과 다르다") from None
    if not _prepare_merge(state, AgentRole.KNOWLEDGE, result):
        return state
    if result.search.state == "ERROR":
        raise RetrievalUnavailable
    if result.problemRef is not None:
        validate_problem_ref(state, result.problemRef)
        if result.guide is not None and result.guide.problemRef != result.problemRef:
            raise OutputRejected("안내가 검색한 문제와 다른 문제를 가리킨다")
    if result.search.state == "EMPTY" and result.guide is not None:
        raise OutputRejected("검색 0건을 근거 있는 안내로 바꿀 수 없다")
    if len(result.search.evidence) > 5:
        raise OutputRejected("검색 근거는 채택된 상위 5건 한도 이내여야 한다")
    allowed = {}
    for reference in authorized_refs:
        reference = AuthorizedKnowledgeRef.model_validate(reference.model_dump(mode="json"))
        key = (
            reference.documentId,
            reference.documentVersion,
            reference.kind,
            reference.accessScope,
        )
        if key in allowed and allowed[key] != reference:
            raise OutputRejected("같은 허용 문서 버전의 digest가 다르다")
        allowed[key] = reference
    verified_by_id: dict[str, KnowledgeEvidence] = {}
    for item in verified_evidence:
        if not isinstance(item, KnowledgeEvidence):
            raise OutputRejected("어댑터가 검증한 근거의 형식이 잘못됐다")
        try:
            checked = KnowledgeEvidence.model_validate(item.model_dump(mode="json"))
        except ValidationError:
            raise OutputRejected("어댑터가 검증한 근거의 형식이 잘못됐다") from None
        if checked.id in verified_by_id and verified_by_id[checked.id] != checked:
            raise OutputRejected("같은 검증 근거 ID의 내용이 다르다")
        verified_by_id[checked.id] = checked
    evidence = dict(state["evidence"])
    for item in result.search.evidence:
        key = (item.documentId, item.documentVersion, item.kind, item.accessScope)
        if key not in allowed:
            raise OutputRejected("현재 권한 확인에서 허용되지 않은 문서 버전이다")
        validate_evidence_scope(state["input"], item)
        if verified_by_id.get(item.id) != item:
            raise OutputRejected("검색 결과가 어댑터에서 검증한 원본 근거와 다르다")
        if item.id in evidence and evidence[item.id] != item:
            raise OutputRejected("같은 근거 ID의 내용 또는 버전이 달라졌다")
        # 모델이 재작성한 객체 대신 별도로 전달받은 검증 객체의 독립 복사본을 보존한다.
        evidence[item.id] = verified_by_id[item.id].model_copy(deep=True)
    guide = result.guide if result.guide is not None else state["guide"]
    assessments = dict(state["assessments"])
    if result.assessment is not None:
        problem = state["problems"].get(result.problemRef or "")
        if problem is None or result.assessment.problemRef != result.problemRef:
            raise OutputRejected("판정이 검색한 문제와 다른 문제를 가리킨다")
        # 판정은 이번 검색의 검증된 근거와 닫힌 어휘 규칙에 맞아야 한다. 에이전트가 이미 걸렀으므로
        # 어긋나면 에이전트의 결함이라 거부한다. 문제당 가장 최근의 유효한 판정만 보존한다.
        validate_assessment(
            result.assessment,
            intent=problem.intent,
            search_state=result.search.state,
            evidence=result.search.evidence,
            allowed_check_items=check_item_ids(result.relations),
        )
        assessments[result.problemRef] = result.assessment.model_copy(deep=True)
    relations = dict(state["relations"])
    if result.relations is not None:
        if result.problemRef is None or result.problemRef not in state["problems"]:
            raise OutputRejected("관계 조회 결과가 검색한 문제를 가리키지 않는다")
        relations[result.problemRef] = result.relations.model_copy(deep=True)
    candidate = {
        **state,
        "evidence": evidence,
        "guide": guide,
        "assessments": assessments,
        "relations": relations,
    }
    if guide is not None:
        if state["input"].kind == RunKind.CASE_DRAFT:
            raise OutputRejected("사례 초안 실행은 상담 안내를 반환하지 않는다")
        validate_guide(candidate, guide)
    validate_questions(candidate)
    return _complete_merge(candidate, result)


def merge_ticket_result(
    state: SupervisorState,
    result: TicketResult,
    *,
    verified_results: tuple[TicketExecution, ...] = (),
) -> SupervisorState:
    """문제별 티켓 제안을 검증하고 같은 문제의 최종 유효 제안을 보존한다.

    실제 저장·배정은 하지 않는다. STORED·PENDING·UNKNOWN 작업에는 새 제안을 금지하고
    서버가 NOT_CREATED로 확인한 작업만 다시 제안할 수 있다.
    어느 한 제안이 잘못돼도 이 함수가 받은 State의 기존 제안은 바뀌지 않는다.

    Args:
        state: Ticket 호출이 예약된 RUNNING State.
        result: 같은 실행에서 검증할 문제별 티켓 제안 목록.

    Returns:
        기존 티켓 제안에 새 유효 제안을 반영한 State. 실제 업무 저장은 수행하지 않는다.

    Raises:
        OutputRejected: 문제·책임 시스템·출처·기존 작업 또는 다른 제안과 충돌하는 경우.
    """
    try:
        result = TicketResult.model_validate(result.model_dump(mode="json"))
    except ValidationError:
        raise OutputRejected("역할 결과의 형식이 계약과 다르다") from None
    if not _prepare_merge(state, AgentRole.TICKET, result):
        return state
    proposals = dict(state["ticketProposals"])
    if (
        not isinstance(verified_results, tuple)
        or any(not isinstance(item, TicketExecution) for item in verified_results)
        or list(verified_results) != result.creationResults
    ):
        raise OutputRejected("Spring 도구에서 검증하지 않은 티켓 생성 결과다")
    creations = dict(state["ticketCreationResults"])
    problems = dict(state["problems"])
    seen: set[str] = set()
    for proposal in result.proposals:
        if proposal.problemRef in seen:
            raise OutputRejected("한 결과에 같은 문제의 티켓이 중복됐다")
        seen.add(proposal.problemRef)
        validate_ticket(state, proposal)
        proposals[proposal.problemRef] = proposal
        problem = state["problems"][proposal.problemRef]
        if proposal.processingType != problem.processingType:
            # 담당자 검토로 넘기기로 한 문제는 최종 결과에서도 같은 처리 유형으로 보인다.
            problems[proposal.problemRef] = problem.model_copy(
                update={"processingType": proposal.processingType}
            )
    if len({item.problemRef for item in verified_results}) != len(verified_results):
        raise OutputRejected("티켓 생성 결과의 문제 참조가 중복됐다")
    for outcome in verified_results:
        if outcome.problemRef not in seen:
            raise OutputRejected("제안하지 않은 문제의 티켓 생성 결과다")
        remote = outcome.result
        if remote is not None and (
            remote.runId != state["input"].runId
            or remote.inquiryVersion != state["input"].inquiryVersion
            or remote.problemRef != outcome.problemRef
        ):
            raise OutputRejected("티켓 생성 결과가 실행과 다르다")
        if outcome.problemRef in creations and creations[outcome.problemRef] != outcome:
            raise OutputRejected("이미 확인한 티켓 생성 결과를 바꿀 수 없다")
        creations[outcome.problemRef] = outcome.model_copy(deep=True)
    candidate = {
        **state,
        "problems": problems,
        "ticketProposals": proposals,
        "ticketCreationResults": creations,
    }
    validate_questions(candidate)
    return _complete_merge(candidate, result)


def merge_curator_result(
    state: SupervisorState,
    result: CuratorResult,
    *,
    allowed_entity_ids: dict[str, set[str]],
) -> SupervisorState:
    """원 처리 기록 하나에 대한 사례 초안을 검증하고 새 State에 보존한다.

    allowed_entity_ids는 실행기가 제공하는 관계 종류별 기존 엔티티 ID 목록이다.
    새 엔티티나 관계를 생성하지 않으며, 적용 시스템 버전도 원 처리 기록과 일치해야 한다.
    reusable=false는 오류가 아닌 정상 결과다. 초안의 승인·검색 공개는 Spring이 결정한다.

    Args:
        state: Curator 호출이 예약된 CASE_DRAFT의 RUNNING State.
        result: 원 처리 기록에 대응하는 사례 초안 또는 재사용 없음 결과.
        allowed_entity_ids: 실행기가 검증한 관계 종류별 기존 엔티티 ID 집합.

    Returns:
        caseProposal을 보존하고 해당 호출 예약을 해제한 새 State.

    Raises:
        OutputRejected: 원 기록·버전·출처·엔티티·역할 범위를 벗어나는 경우.
    """
    try:
        result = CuratorResult.model_validate(result.model_dump(mode="json"))
    except ValidationError:
        raise OutputRejected("역할 결과의 형식이 계약과 다르다") from None
    if not _prepare_merge(state, AgentRole.CURATOR, result):
        return state
    proposal = result.proposal
    record = state["input"].workRecord
    if record is None:
        raise OutputRejected("사례 원 처리 기록이 없다")
    if proposal.reusable:
        if proposal.appliesToSystemVersion != record.appliesToSystemVersion:
            raise OutputRejected("적용 시스템 버전을 원 기록과 다르게 추정할 수 없다")
        if proposal.accessScope not in state["input"].accessContext.allowedDocumentScopes:
            raise OutputRejected("허용되지 않은 사례 공개 범위다")
        message_ids = {message.id for message in state["input"].messages}
        user_message_ids = {
            message.id for message in state["input"].messages if message.sender == "USER"
        }
        if len(proposal.sourceMessageIds) != len(set(proposal.sourceMessageIds)):
            raise OutputRejected("사례 원문 출처 ID가 중복됐다")
        if not set(proposal.sourceMessageIds) <= message_ids:
            raise OutputRejected("원 처리 기록과 관련 없는 원문 출처다")
        if not set(proposal.sourceMessageIds) <= user_message_ids:
            # 입력에는 과정을 이해하도록 AI 질문·답변도 담긴다.
            # 사례의 출처는 사용자 원문만 허용한다.
            raise OutputRejected("사례 원문 출처는 사용자 메시지여야 한다")
        from hops_ai.rules.image_evidence import confirmed_observations

        image_sources = {
            item.observationId: item
            for item in confirmed_observations(state["input"], record.problemId)
        }
        source_ids = proposal.sourceImageObservationIds
        if not proposal.sourceMessageIds and not source_ids:
            raise OutputRejected("재사용 사례에는 원문 또는 확인 관찰 출처가 필요합니다")
        if len(source_ids) != len(set(source_ids)) or not set(source_ids) <= image_sources.keys():
            raise OutputRejected("사례 이미지 관찰 출처가 확인된 해당 문제의 관찰이 아닙니다")
        if (
            source_ids
            and not proposal.sourceMessageIds
            and proposal.problemStatement
            not in {image_sources[source].text for source in source_ids}
        ):
            raise OutputRejected("이미지 단독 사례의 문제 설명이 확인 관찰과 다릅니다")
        ai_message_ids = message_ids - user_message_ids
        # 관계 근거로 쓸 수 있는 처리 기록: 원 기록과 같은 티켓의 이전 기록
        record_ids = {record.id} | {item.id for item in record.relatedRecords}
        for link in proposal.entityLinks:
            if link.targetId not in allowed_entity_ids.get(link.relation, set()):
                raise OutputRejected("허용된 기존 엔티티가 아니다")
            if link.relation == "APPLIES_TO" and link.targetId != record.systemId:
                raise OutputRejected("사례의 적용 시스템이 원 처리 기록과 다르다")
            if not link.evidenceIds or len(link.evidenceIds) != len(set(link.evidenceIds)):
                raise OutputRejected("사례 관계의 근거가 없거나 중복됐다")
            if not set(link.evidenceIds) <= (
                set(state["evidence"]) | message_ids | record_ids | set(image_sources)
            ):
                raise OutputRejected("사례 관계에 실제로 없는 근거를 사용했다")
            if link.relation == "USES_CHECK" and set(link.evidenceIds) & (
                ai_message_ids | set(image_sources)
            ):
                # 확인했다는 연결은 AI가 물은 구절로 인정하지 않는다. 처리 기록·사용자 메시지만
                # 근거다.
                raise OutputRejected("USES_CHECK의 근거는 AI 메시지가 될 수 없다")
        keys = [(link.relation, link.targetId) for link in proposal.entityLinks]
        if len(keys) != len(set(keys)):
            raise OutputRejected("같은 사례 관계가 중복됐다")
    return _complete_merge({**state, "caseProposal": proposal}, result)
