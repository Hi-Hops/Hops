"""저장 관찰 출처·검색 힌트·후속 역할과 이미지 유래 텍스트의 비공개 전송을 검사한다."""

import json
from contextlib import contextmanager

import pytest
from pydantic import ValidationError

from hops_ai.agents.curator.drafting import ImageSourceQuote
from hops_ai.agents.inquiry.extraction import InquiryExtraction
from hops_ai.agents.knowledge.agent import candidate_queries
from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.roles import ImageKeyword
from hops_ai.contracts.wire import AiRunRequest, EvidenceStatement
from hops_ai.harness.errors import OutputRejected
from hops_ai.rules.analysis import validate_analysis
from hops_ai.rules.image_evidence import observation_facts
from hops_ai.rules.proposals import validate_statements
from hops_ai.services.llm.client import LLMMessage, LLMRequest
from hops_ai.services.runs.supervisor import SupervisorPipeline
from hops_ai.services.tracing import RunTracing, TracedLLMClient
from hops_ai.supervisor.merge import merge_curator_result, merge_inquiry_result
from hops_ai.supervisor.runtime import SupervisorRuntime
from tests.supervisor_fixtures import MESSAGE, PROBLEM, make_request, reserve, running_state, uid
from tests.unit.test_curator_agent import case_request, draft, run_agent
from tests.unit.test_inquiry_agent import extracted
from tests.unit.test_inquiry_images import SECOND_IMAGE, image_request, invoke, observation
from tests.unit.test_openai_client import Reply, Server, completed, json_response
from tests.unit.test_supervisor_graph import ScriptedLLM, services_for

OBSERVATION = uid(701)
ATTACHMENT = uid(702)
SCREEN_TEXT = "오류 403 표시"


def context(*, state="CONFIRMED", **changes):
    return {
        "observationId": OBSERVATION,
        "observationRevision": 2,
        "attachmentId": ATTACHMENT,
        "messageId": MESSAGE,
        "messageRevision": 1,
        "problemId": PROBLEM,
        "text": SCREEN_TEXT,
        "state": state,
        **changes,
    }


def with_context(request=None, **changes):
    payload = (request or make_request()).model_dump(mode="json")
    payload["imageObservationContext"] = [context(**changes)]
    return AiRunRequest.model_validate(payload)


@pytest.mark.parametrize(
    "changes",
    [
        {"problemId": uid(999)},
        {"messageId": uid(999)},
        {"messageRevision": 2},
        {"observationRevision": 0},
        {"text": ""},
        {"text": " "},
        {"text": "x" * 401},
    ],
)
def test_invalid_stored_observation_context_is_rejected(changes):
    with pytest.raises(ValidationError):
        with_context(**changes)


def test_context_duplicates_null_and_stale_standard_request_sources_are_rejected():
    request = with_context()
    payload = request.model_dump(mode="json")
    payload["imageObservationContext"] *= 2
    with pytest.raises(ValidationError):
        AiRunRequest.model_validate(payload)
    payload["imageObservationContext"] = None
    with pytest.raises(ValidationError):
        AiRunRequest.model_validate(payload)


def test_other_problem_image_context_preserves_sources_without_granting_user_text_scope():
    from hops_ai.rules.progress import get_problem_message_ids

    payload = with_context().model_dump(mode="json")
    other = uid(999)
    payload["problems"].append({**payload["problems"][0], "id": other})
    payload["problemIds"] = [other]
    payload["messages"][0]["problemIds"] = [other]
    request = AiRunRequest.model_validate(payload)
    assert request.imageObservationContext[0].problemId == PROBLEM
    assert MESSAGE not in get_problem_message_ids(running_state(request), PROBLEM)


@pytest.mark.parametrize("state", ["UNCONFIRMED", "INCORRECT", "UNKNOWN"])
def test_unconfirmed_or_denied_observation_cannot_be_promoted_to_fact(state):
    request = with_context(state=state)
    assert observation_facts(request, PROBLEM) == []
    fact = EvidenceStatement(
        text=SCREEN_TEXT,
        sourceMessageIds=[],
        knowledgeEvidenceIds=[],
        sourceImageObservationIds=[OBSERVATION],
    )
    with pytest.raises(OutputRejected):
        validate_statements(running_state(request), [fact], confirmed=True, problem_ref=PROBLEM)


@pytest.mark.parametrize(
    "changes",
    [
        {"text": "실제 장애와 원인 확정"},
        {"sourceImageObservationIds": [uid(999)]},
        {"sourceImageObservationIds": [OBSERVATION, OBSERVATION]},
    ],
)
def test_image_fact_requires_exact_confirmed_observation(changes):
    request = with_context()
    fact = observation_facts(request, PROBLEM)[0].model_copy(update=changes)
    with pytest.raises(OutputRejected):
        validate_statements(running_state(request), [fact], confirmed=True, problem_ref=PROBLEM)


async def test_current_image_keyword_is_separate_and_reaches_search_without_becoming_fact():
    request = image_request("", existing=True)
    result, _ = await invoke(
        request,
        InquiryExtraction(
            problems=[
                extracted(
                    problemRef=PROBLEM, actualBehavior=None, keywords=["403", "오류", "가짜원인"]
                )
            ],
            imageObservations=[observation()],
        ),
    )
    assert result.analysis[0].keywords == []
    assert [item.keyword for item in result.analysis[0].imageKeywords] == ["403", "오류"]
    assert result.problems[0].facts == []
    merged = merge_inquiry_result(
        reserve(running_state(request), AgentRole.INQUIRY, "image-inv"), result
    )
    queries = candidate_queries(merged, merged["problems"][PROBLEM])
    assert any("403" in query.text for query in queries)
    invalid = result.analysis[0].model_copy(
        update={
            "imageKeywords": [
                ImageKeyword(
                    keyword="가짜원인", observationRef=result.imageObservations[0].observationRef
                )
            ]
        }
    )
    with pytest.raises(OutputRejected):
        validate_analysis(merged, invalid, merged["problems"][PROBLEM])


async def test_confirmed_context_reaches_inquiry_as_sourced_fact_without_forging_quote():
    request = with_context()
    result, _ = await invoke(
        request,
        InquiryExtraction(problems=[extracted(problemRef=PROBLEM, actualBehavior=None)]),
        images={},
    )
    fact = next(item for item in result.problems[0].facts if item.sourceImageObservationIds)
    assert fact.text == SCREEN_TEXT and fact.sourceMessageIds == []
    assert fact.sourceImageObservationIds == [OBSERVATION]
    merged = merge_inquiry_result(
        reserve(running_state(request), AgentRole.INQUIRY, "image-inv"), result
    )
    assert any(
        SCREEN_TEXT in query.text
        for query in candidate_queries(merged, merged["problems"][PROBLEM])
    )


@pytest.mark.parametrize("state", ["CONFIRMED", "UNCONFIRMED", "INCORRECT", "UNKNOWN"])
@pytest.mark.parametrize("text", ["화면에 오류 403 표시", "화면의 오류 코드는 403입니다"])
async def test_repeat_of_saved_observation_does_not_create_another_confirmation(state, text):
    request = image_request("", existing=True)
    payload = request.model_dump(mode="json")
    image_id = request.messages[0].imageAttachments[0].attachmentId
    payload["imageObservationContext"] = [
        context(attachmentId=image_id, text="화면에 오류 403 표시", state=state)
    ]
    request = AiRunRequest.model_validate(payload)
    result, _ = await invoke(
        request,
        InquiryExtraction(
            problems=[extracted(problemRef=PROBLEM, actualBehavior=None)],
            imageObservations=[observation().model_copy(update={"text": text})],
        ),
    )
    assert result.imageObservations == []
    assert bool([fact for fact in result.problems[0].facts if fact.sourceImageObservationIds]) == (
        state == "CONFIRMED"
    )
    assert all(
        fact.text == "화면에 오류 403 표시"
        for fact in result.problems[0].facts
        if fact.sourceImageObservationIds
    )
    assert all(not item.bundleRef.startswith("image-confirm-") for item in result.questions)


async def test_saved_observation_does_not_suppress_another_attachment_for_the_same_problem():
    payload = image_request("", existing=True, count=2).model_dump(mode="json")
    payload["problems"][0]["questionCount"] = 2
    payload["problems"][0]["askedFields"] = [
        "taskOrScreen",
        "currentWorkflow",
        "expectedBehavior",
        "actualBehavior",
        "occurredAt",
    ]
    image_id = payload["messages"][0]["imageAttachments"][0]["attachmentId"]
    payload["imageObservationContext"] = [context(attachmentId=image_id)]
    result, _ = await invoke(
        AiRunRequest.model_validate(payload),
        InquiryExtraction(
            problems=[extracted(problemRef=PROBLEM, actualBehavior=None)],
            imageObservations=[observation(image=SECOND_IMAGE)],
        ),
    )
    assert len(result.imageObservations) == 1
    assert result.imageObservations[0].attachmentId == SECOND_IMAGE
    assert result.imageObservations[0].problemRef == PROBLEM
    assert result.questions[0].bundleRef == f"image-confirm-{PROBLEM}-3"


async def test_ticket_preserves_image_fact_source_and_keeps_unconfirmed_context_separate():
    from tests.unit.test_ticket_model import run, setup_call

    request = with_context()
    state, services, llm = setup_call(request=request)
    state["problems"][PROBLEM] = state["problems"][PROBLEM].model_copy(
        update={"facts": observation_facts(request, PROBLEM)}
    )
    result = await run(state, services)
    fact = result.proposals[0].standardRequestSnapshot.confirmedFacts[0]
    assert fact.sourceMessageIds == [] and fact.sourceImageObservationIds == [OBSERVATION]
    payload = json.loads(llm.requests[0].messages[-1].content)["problems"][0]
    assert "imageObservations" not in payload
    assert payload["imageObservationContext"][0]["state"] == "CONFIRMED"


def test_knowledge_assessment_keeps_unconfirmed_observations_out_of_confirmed_details():
    from hops_ai.agents.knowledge.assessment import build_user_payload
    from tests.supervisor_fixtures import make_problem
    from tests.unit.test_joint_image_state import observation as proposal

    request = make_request()
    problem = make_problem().model_copy(
        update={"facts": observation_facts(with_context(), PROBLEM)}
    )
    raw = build_user_payload(problem, [], image_observations=[proposal(request, ATTACHMENT)])
    payload = json.loads(raw)
    assert payload["confirmedImageFacts"][0]["sourceImageObservationIds"] == [OBSERVATION]
    assert payload["unconfirmedImageObservations"][0]["attachmentId"] == ATTACHMENT
    assert "image" not in payload["problem"]["confirmed"]


async def test_image_only_case_uses_confirmed_observation_and_keeps_record_values():
    payload = with_context(case_request()).model_dump(mode="json")
    payload["messages"] = []  # 이미지 원문을 가짜 텍스트로 만들지 않고 저장 관찰만 제공한다.
    request = AiRunRequest.model_validate(payload)
    response, llm = await run_agent(
        request,
        draft(
            sources=[],
            problemStatement=SCREEN_TEXT,
            imageSources=[ImageSourceQuote(observationId=OBSERVATION, quote=SCREEN_TEXT)],
        ),
    )
    proposal = response.result.proposal
    assert proposal.sourceMessageIds == [] and proposal.sourceImageObservationIds == [OBSERVATION]
    assert (
        proposal.action == request.workRecord.action
        and proposal.verification == request.workRecord.verification
    )
    assert proposal.accessScope == "SYSTEM_STAFF"
    state = reserve(running_state(request), AgentRole.CURATOR, "c1")
    merged = merge_curator_result(
        state, response.result, allowed_entity_ids=response.allowed_entity_ids
    )
    assert merged["caseProposal"] == proposal
    assert not any(message.images for message in llm.requests[0].messages)
    assert (
        json.loads(llm.requests[0].messages[1].content)["confirmedImageObservations"][0][
            "observationId"
        ]
        == OBSERVATION
    )


@pytest.mark.parametrize("state", ["UNCONFIRMED", "INCORRECT", "UNKNOWN"])
async def test_curator_rejects_unconfirmed_observation_source(state):
    request = with_context(case_request(), state=state)
    with pytest.raises(OutputRejected):
        await run_agent(
            request,
            draft(imageSources=[ImageSourceQuote(observationId=OBSERVATION, quote=SCREEN_TEXT)]),
        )


async def test_derived_text_request_disables_supplier_storage_and_trace_even_without_image():
    class Trace:
        events = []

        @contextmanager
        def start_as_current_observation(self, **values):
            self.events.append(values)
            yield self

        def update(self, **values):
            self.events.append(values)

    request = with_context()
    trace = Trace()
    server = Server(
        responses=json_response(completed()),
        responses_input_tokens=json_response({"input_tokens": 50}),
    )
    client = TracedLLMClient(server.client(), RunTracing(trace, capture_content=True))
    runtime = SupervisorRuntime(request, services_for(request, client))
    await runtime.services.llm.generate(
        LLMRequest([LLMMessage("user", SCREEN_TEXT)], Reply, 300, "test.derived.v1")
    )
    assert json.loads(server.requests[-1].content)["store"] is False
    assert SCREEN_TEXT not in repr(trace.events) and "기간을 확인" not in repr(trace.events)
    assert (
        not SupervisorPipeline(ScriptedLLM(), tracing=RunTracing(object(), capture_content=True))
        ._tracing_for(request)
        .capture_content
    )


async def test_direct_supervisor_never_captures_context_only_inquiry_role_output():
    from dataclasses import replace

    from hops_ai.agents.inquiry.agent import ExtractionInquiryAgent
    from hops_ai.supervisor.graph import Supervisor
    from tests.unit.test_supervisor_graph import decision

    class Trace:
        def __init__(self):
            self.events = []

        @contextmanager
        def start_as_current_observation(self, **values):
            self.events.append(values)
            yield self

        def update(self, **values):
            self.events.append(values)

    request = with_context()
    model = ScriptedLLM(
        decision("CALL_ROLE", AgentRole.INQUIRY),
        InquiryExtraction(problems=[extracted(problemRef=PROBLEM, actualBehavior=None)]),
        decision("ASK_USER"),
    )
    trace = Trace()
    services = replace(
        services_for(request, model), tracing=RunTracing(trace, capture_content=True)
    )
    result = await Supervisor({AgentRole.INQUIRY: ExtractionInquiryAgent()}).analyze(
        request, services
    )
    assert result.status == "SUCCEEDED" and trace.events
    assert SCREEN_TEXT not in repr(trace.events)
    assert all(call.sensitive for call in model.requests)
    assert services.tracing.capture_content is True
