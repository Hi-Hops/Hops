"""이미지 공동 추출의 비공개 자유 문구를 업무 전달 입력과 분리한다."""

from hops_ai.contracts.state import SupervisorState
from hops_ai.contracts.wire import (
    AiRunRequest,
    EvidenceStatement,
    InputMessage,
    ProblemProposal,
    RequestDetails,
)
from hops_ai.rules.image_evidence import observation_facts
from hops_ai.rules.progress import get_problem_message_ids

PUBLICATION_UNKNOWN = "확인되지 않은 이미지 해석은 업무 전달 내용에서 제외했습니다."
EMPTY_SUMMARY = "이미지 문의 확인 요청"


def requires_image_publication(request: AiRunRequest) -> bool:
    return (
        request.publicationPolicy == "CONFIRMED_IMAGE_V1"
        or bool(request.imageObservationContext)
        or any(m.imageAttachments for m in request.messages)
    )


def public_summary(facts: list[EvidenceStatement]) -> str:
    return "\n".join(fact.text for fact in facts)[:4000] or EMPTY_SUMMARY


def source_ranges(
    request: AiRunRequest, message: InputMessage, problem_ref: str
) -> list[tuple[int, int]]:
    if message.sender != "USER":
        return []
    if problem_ref.startswith("new:") and not message.problemIds:
        return [(0, len(message.content))] if message.content else []
    ranges = []
    for group in message.problemSpans:
        if group.problemId == problem_ref:
            ranges.extend((span.start, span.end) for span in group.spans)
    merged = []
    for start, end in sorted(ranges):
        if merged and start <= merged[-1][1]:
            merged[-1] = (merged[-1][0], max(merged[-1][1], end))
        else:
            merged.append((start, end))
    return merged


def source_segments(request: AiRunRequest, message: InputMessage, problem_ref: str) -> list[str]:
    return [
        message.content[start:end] for start, end in source_ranges(request, message, problem_ref)
    ]


def publication_problem(state: SupervisorState, problem: ProblemProposal) -> ProblemProposal:
    """사용자 원문과 확인된 관찰만 복사한다. 원 Inquiry 요약을 재요약하지 않는다."""
    from hops_ai.agents.inquiry.forms import FIELD_LABELS

    request = state["input"]
    if not requires_image_publication(request):
        return problem.model_copy(deep=True)
    allowed = get_problem_message_ids(state, problem.problemRef)
    messages = {
        m.id: source_segments(request, m, problem.problemRef)
        for m in request.messages
        if m.id in allowed
    }
    facts = []
    for fact in problem.facts:
        if not fact.sourceMessageIds or fact.knowledgeEvidenceIds or fact.sourceImageObservationIds:
            continue
        quote = fact.text
        for label in FIELD_LABELS.values():
            if quote.startswith(label + ": "):
                quote = quote[len(label) + 2 :]
                break
        if quote.strip() and all(
            any(quote in segment for segment in messages.get(source, []))
            for source in fact.sourceMessageIds
        ):
            facts.append(fact.model_copy(deep=True))
    facts.extend(observation_facts(request, problem.problemRef))
    original = next((item for item in request.problems if item.id == problem.problemRef), None)
    confirmed_criteria = (
        [
            item
            for item in original.standardRequest.details.acceptanceCriteria
            if item.confirmation == "CONFIRMED"
        ]
        if original is not None and original.standardRequest is not None
        else []
    )
    fields = {
        field: (
            value
            if value is not None
            and any(
                fact.sourceMessageIds and fact.text == FIELD_LABELS[field] + ": " + value
                for fact in facts
            )
            else None
        )
        for field, value in problem.details.model_dump(exclude={"acceptanceCriteria"}).items()
    }
    return problem.model_copy(
        update={
            "summary": public_summary(facts),
            "facts": facts,
            "assumptions": [],
            "unknowns": [PUBLICATION_UNKNOWN],
            "details": RequestDetails(**fields, acceptanceCriteria=confirmed_criteria),
        },
        deep=True,
    )
