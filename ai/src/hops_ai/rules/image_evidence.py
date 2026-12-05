"""이미지 유래 사실과 검색 힌트의 저장 출처를 검사한다. 권한은 Spring이 확정한다."""

from hops_ai.contracts.state import SupervisorState
from hops_ai.contracts.wire import AiRunRequest, EvidenceStatement, InputImageObservation
from hops_ai.harness.errors import OutputRejected


def confirmed_observations(request: AiRunRequest, problem_ref: str) -> list[InputImageObservation]:
    return [
        item
        for item in request.imageObservationContext
        if item.problemId == problem_ref and item.state == "CONFIRMED"
    ]


def observation_facts(request: AiRunRequest, problem_ref: str) -> list[EvidenceStatement]:
    return [
        EvidenceStatement(
            text=item.text,
            sourceMessageIds=[],
            knowledgeEvidenceIds=[],
            sourceImageObservationIds=[item.observationId],
        )
        for item in confirmed_observations(request, problem_ref)
    ]


def validate_image_statement(
    state: SupervisorState, fact: EvidenceStatement, problem_ref: str
) -> None:
    ids = fact.sourceImageObservationIds
    if len(ids) != len(set(ids)):
        raise OutputRejected("이미지 관찰 출처가 중복됐습니다")
    allowed = {
        item.observationId: item for item in confirmed_observations(state["input"], problem_ref)
    }
    if any(source not in allowed or allowed[source].text != fact.text for source in ids):
        raise OutputRejected("확인된 이미지 관찰과 사실의 문제·문구가 다릅니다")
