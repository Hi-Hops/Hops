"""비공개 이미지 해석과 업무 전달 내용을 합성 모델로 구분해 검사한다."""

import json

import pytest

from hops_ai.agents.inquiry.extraction import InquiryExtraction
from hops_ai.agents.ticket.model import ModelTicketAgent
from hops_ai.agents.ticket.proposal import TicketDecision, TicketDecisions
from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.state import RoleRequest
from hops_ai.contracts.wire import (
    AiRunRequest,
    EvidenceStatement,
    InputImageObservation,
    InputProblemSpans,
    InputTextSpan,
)
from hops_ai.harness.errors import OutputRejected
from hops_ai.rules.image_publication import EMPTY_SUMMARY, publication_problem
from hops_ai.rules.proposals import validate_ticket
from hops_ai.supervisor.merge import merge_inquiry_result
from tests.supervisor_fixtures import (
    MESSAGE,
    PROBLEM,
    SYSTEM,
    make_problem,
    reserve,
    running_state,
    uid,
)
from tests.unit.test_inquiry_agent import extracted
from tests.unit.test_inquiry_images import image_request, invoke, observation
from tests.unit.test_supervisor_graph import ScriptedLLM, services_for


async def test_private_summary_is_excluded_from_ticket_input_and_public_snapshot():
    marker = "다른 문제의 비공개 화면 제목"
    payload = image_request("", existing=True).model_dump(mode="json")
    other = {**payload["problems"][0], "id": uid(800), "summary": marker}
    payload["problems"].append(other)
    payload["problems"][0]["questionCount"] = 5
    payload["problemIds"] = [PROBLEM]
    request = AiRunRequest.model_validate(payload)
    result, _ = await invoke(
        request,
        InquiryExtraction(
            problems=[extracted(problemRef=PROBLEM, summary=marker, actualBehavior=None)],
            imageObservations=[observation()],
        ),
    )
    merged = merge_inquiry_result(
        reserve(running_state(request), AgentRole.INQUIRY, "image-inv"), result
    )
    model = ScriptedLLM(
        TicketDecisions(
            decisions=[
                TicketDecision(
                    problemRef=PROBLEM,
                    title=marker,
                    responsibleSystemCandidateId=SYSTEM,
                    supports=[],
                    knowledgeEvidenceIds=[],
                )
            ]
        )
    )
    proposed = await ModelTicketAgent().run(
        RoleRequest("ticket-inv", reserve(merged, AgentRole.TICKET, "ticket-inv")),
        services_for(request, model),
    )
    assert marker not in model.requests[0].messages[1].content
    assert "화면에 오류 403 표시" not in model.requests[0].messages[1].content
    assert proposed.proposals[0].standardRequestSnapshot.summary == EMPTY_SUMMARY
    assert proposed.proposals[0].title == EMPTY_SUMMARY
    assert proposed.proposals[0].standardRequestSnapshot.confirmedFacts == []
    forged = proposed.proposals[0].model_copy(update={"title": marker})
    with pytest.raises(OutputRejected, match="비공개"):
        validate_ticket(merged, forged)


@pytest.mark.parametrize("status", ["UNCONFIRMED", "INCORRECT", "UNKNOWN", "CONFIRMED"])
def test_publication_uses_only_same_problem_confirmed_observations_and_literal_user_facts(status):
    request = image_request("사용자가 입력한 증상", existing=True)
    request = request.model_copy(
        update={
            "messages": [
                request.messages[0].model_copy(
                    update={
                        "problemSpans": [
                            InputProblemSpans(
                                problemId=PROBLEM,
                                spans=[
                                    InputTextSpan(start=0, end=len(request.messages[0].content))
                                ],
                            )
                        ]
                    }
                )
            ]
        }
    )
    context = InputImageObservation(
        observationId=uid(700),
        observationRevision=2,
        attachmentId=uid(201),
        messageId=MESSAGE,
        messageRevision=1,
        problemId=PROBLEM,
        text="화면에 오류 403 표시",
        state=status,
    )
    request = request.model_copy(update={"imageObservationContext": [context]})
    source = make_problem(PROBLEM).model_copy(
        update={
            "summary": "비공개 요약",
            "facts": [
                EvidenceStatement(
                    text="실제 동작: 사용자가 입력한 증상",
                    sourceMessageIds=[MESSAGE],
                    knowledgeEvidenceIds=[],
                ),
                EvidenceStatement(
                    text="비공개 화면의 다른 문제",
                    sourceMessageIds=[MESSAGE],
                    knowledgeEvidenceIds=[],
                ),
            ],
        }
    )
    state = {**running_state(request), "problems": {PROBLEM: source}}
    public = publication_problem(state, source)
    expected = ["실제 동작: 사용자가 입력한 증상"]
    if status == "CONFIRMED":
        expected.append(context.text)
    assert [fact.text for fact in public.facts] == expected
    assert public.summary == "\n".join(expected)
    assert public.assumptions == []
    assert all(value is None or value == [] for value in public.details.model_dump().values())
    assert "비공개" not in json.dumps(public.model_dump(), ensure_ascii=False)
    assert source.summary == "비공개 요약"


async def test_publication_keeps_duplicate_quote_offsets_inside_authorized_unicode_span():
    from hops_ai.rules.image_publication import source_ranges
    from hops_ai.services.tickets import creation_command
    from tests.unit.test_ticket_model import run, setup_call

    text = "🔒 다른 문제 동일 문구 / 현재 문제 동일 문구"
    quote = "동일 문구"
    begin = text.rindex(quote)
    payload = image_request(text, existing=True).model_dump(mode="json")
    payload["messages"][0]["problemSpans"] = [
        {"problemId": PROBLEM, "spans": [{"start": begin, "end": begin + len(quote)}]}
    ]
    request = AiRunRequest.model_validate(payload)
    state, services, llm = setup_call(request=request)
    state["problems"][PROBLEM] = state["problems"][PROBLEM].model_copy(
        update={
            "facts": [
                EvidenceStatement(text=quote, sourceMessageIds=[MESSAGE], knowledgeEvidenceIds=[])
            ]
        }
    )
    proposed = await run(state, services)
    assert json.loads(llm.requests[0].messages[1].content)["problems"][0]["messages"] == [
        {"id": MESSAGE, "content": quote}
    ]
    command = creation_command(request, state["problems"][PROBLEM], proposed.proposals[0], [])
    assert command["messageLinks"][0]["spans"] == [{"start": begin, "end": begin + len(quote)}]
    assert source_ranges(request, request.messages[0], "new:renamed") == []
    forged = proposed.proposals[0].model_copy(
        update={
            "standardRequestSnapshot": proposed.proposals[0].standardRequestSnapshot.model_copy(
                update={
                    "confirmedFacts": [
                        EvidenceStatement(
                            text="다른 문제", sourceMessageIds=[MESSAGE], knowledgeEvidenceIds=[]
                        )
                    ]
                }
            )
        }
    )
    with pytest.raises(OutputRejected, match="허용 구간"):
        creation_command(request, state["problems"][PROBLEM], forged, [])
