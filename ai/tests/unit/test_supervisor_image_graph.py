"""실제 외부 호출 없이 이미지 실행과 최종화를 함께 검증한다."""

import hashlib
from dataclasses import replace
from uuid import uuid4

import httpx
import pytest

from hops_ai.agents.inquiry.agent import ExtractionInquiryAgent
from hops_ai.agents.inquiry.extraction import ExtractedImageObservation, InquiryExtraction
from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.wire import AiRunRequest
from hops_ai.harness.errors import InputRejected
from hops_ai.services.attachments import SpringImageReader
from hops_ai.services.llm.client import LLMImage
from hops_ai.services.runs.supervisor import SupervisorPipeline
from hops_ai.services.tracing import RunTracing
from hops_ai.settings import Settings
from hops_ai.supervisor.graph import Supervisor
from tests.supervisor_fixtures import make_request
from tests.unit.test_inquiry_agent import extracted
from tests.unit.test_supervisor_graph import InquiryStub, ScriptedLLM, decision, services_for

PNG = b"\x89PNG\r\n\x1a\nfixture"


class Guard:
    async def protect(self, image, *, timeout):
        return LLMImage("image/png", PNG, True)


def extraction(request, ids):
    return InquiryExtraction(
        problems=[
            extracted(
                problemRef=request.problems[0].id if request.problems else None, actualBehavior=None
            )
        ],
        imageObservations=[
            ExtractedImageObservation(problemIndex=0, attachmentId=image_id, text="오류 안내")
            for image_id in ids
        ],
    )


def image_fixture(*, problem_ids=None):
    payload = make_request(question_count=4).model_dump(mode="json")
    ids = [str(uuid4()), str(uuid4())]
    message = payload["messages"][0]
    if problem_ids is not None:
        message["problemIds"] = problem_ids
    message["imageAttachments"] = [
        {"attachmentId": image_id, "digest": hashlib.sha256(PNG).hexdigest()} for image_id in ids
    ]
    return AiRunRequest.model_validate(payload), ids


def reader(handler):
    settings = Settings(
        _env_file=None,
        spring_base_url="https://spring.example.test",
        spring_service_token="A" * 43,
    )
    return SpringImageReader(settings, transport=httpx.MockTransport(handler))


def ok(_: httpx.Request) -> httpx.Response:
    return httpx.Response(200, content=PNG, headers={"content-type": "image/png"})


async def test_image_observations_flow_through_graph_and_question_finalization() -> None:
    request, ids = image_fixture()
    model = ScriptedLLM(
        extraction(request, ids),
        decision("ASK_USER", summary="추가 확인이 필요합니다."),
    )
    services = services_for(request, model)
    result = await Supervisor(
        {AgentRole.INQUIRY: ExtractionInquiryAgent()}, image_reader=reader(ok), image_guard=Guard()
    ).analyze(request, services)

    assert result.status == "SUCCEEDED"
    assert len(result.imageObservations) == 2
    assert len(result.questions) == 1
    assert model.requests[0].response_schema["title"] == "InquiryExtraction"
    assert sum(len(message.images) for message in model.requests[0].messages) == 2
    assert services.image_inputs == {}
    assert result.answer is not None and result.questions[0].text in result.answer
    assert all(item.text in result.questions[0].text for item in result.imageObservations)
    assert all(
        item.questionRef == result.questions[0].bundleRef for item in result.imageObservations
    )
    assert all(item.problemRef == request.problems[0].id for item in result.imageObservations)
    assert all("오류 안내" not in item.text for item in result.problemProposals[0].facts)
    result.validate_image_observations_for(request)
    assert (services.runtime.budget.llm_calls_used, services.runtime.budget.tool_calls_used) == (
        2,
        2,
    )


async def test_missing_image_fails_before_any_model_or_inquiry_call() -> None:
    request, ids = image_fixture()
    model = ScriptedLLM()
    inquiry = InquiryStub(ask=True)

    def fail_second(http_request: httpx.Request) -> httpx.Response:
        return httpx.Response(503) if http_request.url.path.endswith(ids[1]) else ok(http_request)

    services = services_for(request, model)
    result = await Supervisor(
        {AgentRole.INQUIRY: inquiry}, image_reader=reader(fail_second), image_guard=Guard()
    ).analyze(request, services)
    assert result.status == "FAILED"
    assert result.error is not None and result.error.code == "SEARCH_UNAVAILABLE"
    assert result.answer is None and not result.imageObservations
    assert not model.requests and inquiry.calls == 0


async def test_guard_failure_does_not_fall_back_to_text_only_or_raw_images() -> None:
    class FailingGuard:
        async def protect(self, image, *, timeout):
            raise InputRejected("가드레일 실패")

    request, _ = image_fixture()
    model = ScriptedLLM()
    result = await Supervisor(
        {AgentRole.INQUIRY: ExtractionInquiryAgent()},
        image_reader=reader(ok),
        image_guard=FailingGuard(),
    ).analyze(request, services_for(request, model))
    assert result.status == "FAILED" and result.answer is None
    assert not model.requests and not result.imageObservations


async def test_judgment_path_interprets_image_only_once_then_asks_without_second_extraction():
    from tests.unit.test_knowledge_wiring import services_for as judgment_services
    from tests.unit.test_problem_graph import judgment_supervisor

    request, ids = image_fixture(problem_ids=[])
    payload = request.model_dump(mode="json")
    payload.update(problemIds=[], problems=[])
    payload["messages"][0]["content"] = ""
    request = AiRunRequest.model_validate(payload)
    model = ScriptedLLM(extraction(request, ids[:1]))
    result = await judgment_supervisor(
        fast_intake_questions=True,
        image_reader=reader(ok),
        image_guard=Guard(),
    ).analyze(request, judgment_services(request, model))
    assert result.status == "SUCCEEDED" and len(result.questions) == 1
    assert len(result.imageObservations) == 1
    assert [call.prompt_version for call in model.requests] == ["inquiry-extraction-v14"]


async def test_unreadable_image_clarifies_without_inventing_problem_or_second_extraction():
    from tests.unit.test_knowledge_wiring import services_for as judgment_services
    from tests.unit.test_problem_graph import judgment_supervisor

    request, _ = image_fixture(problem_ids=[])
    payload = request.model_dump(mode="json")
    payload.update(problemIds=[], problems=[])
    payload["messages"][0]["content"] = ""
    request = AiRunRequest.model_validate(payload)
    model = ScriptedLLM(InquiryExtraction(problems=[], imageObservations=[]))
    result = await judgment_supervisor(image_reader=reader(ok), image_guard=Guard()).analyze(
        request,
        judgment_services(request, model),
    )
    assert result.status == "SUCCEEDED" and result.requiresFollowUp
    assert not result.problemProposals and not result.imageObservations
    assert len(model.requests) == 1


@pytest.mark.parametrize("text", ["안녕하세요", "감사합니다"])
@pytest.mark.parametrize("judgment", [False, True])
async def test_unreadable_image_with_courtesy_requires_clarification(text, judgment):
    from hops_ai.supervisor.decision import SupervisorDecision
    from tests.unit.test_knowledge_wiring import services_for as judgment_services
    from tests.unit.test_problem_graph import judgment_supervisor

    request, _ = image_fixture(problem_ids=[])
    payload = request.model_dump(mode="json")
    payload.update(problemIds=[], problems=[])
    payload["messages"][0]["content"] = text
    request = AiRunRequest.model_validate(payload)
    outcomes = [InquiryExtraction(problems=[], imageObservations=[])]
    if not judgment:
        outcomes.append(
            SupervisorDecision(
                nextAction="REPLY", role=None, publicSummary="추가 확인", replyKind="GREETING"
            )
        )
    model = ScriptedLLM(*outcomes)
    graph = (
        judgment_supervisor(image_reader=reader(ok), image_guard=Guard())
        if judgment
        else Supervisor(
            {AgentRole.INQUIRY: ExtractionInquiryAgent()},
            image_reader=reader(ok),
            image_guard=Guard(),
        )
    )
    result = await graph.analyze(request, judgment_services(request, model))
    assert result.status == "SUCCEEDED" and result.requiresFollowUp
    assert "채팅으로 적어" in result.answer
    assert "개인정보는 제외" in result.answer
    assert "재첨부" not in result.answer
    assert not result.problemProposals and not result.imageObservations
    assert sum(call.prompt_version == "inquiry-extraction-v14" for call in model.requests) == 1


async def test_injected_pipeline_reads_all_images_and_preserves_unconfirmed_observations() -> None:
    request, ids = image_fixture()
    model = ScriptedLLM(
        extraction(request, ids[:1]),
        decision("ASK_USER"),
    )
    context = services_for(request, model).runtime
    pipeline = SupervisorPipeline(
        model,
        {AgentRole.INQUIRY: ExtractionInquiryAgent()},
        image_reader=reader(ok),
        image_guard=Guard(),
    )
    result = await pipeline.run(request, context)
    assert result.status == "SUCCEEDED"
    assert len(result.imageObservations) == 1
    assert result.imageObservations[0].attachmentId == ids[0]
    assert result.imageObservations[0].questionRef is not None
    assert (context.budget.tool_calls_used, context.budget.llm_calls_used) == (2, 2)
    result.validate_image_observations_for(request)


async def test_injected_pipeline_fails_whole_run_when_second_image_is_unavailable() -> None:
    request, ids = image_fixture()
    model = ScriptedLLM()
    inquiry = InquiryStub(ask=True)

    def fail_second(http_request: httpx.Request) -> httpx.Response:
        return httpx.Response(503) if http_request.url.path.endswith(ids[1]) else ok(http_request)

    pipeline = SupervisorPipeline(
        model, {AgentRole.INQUIRY: inquiry}, image_reader=reader(fail_second), image_guard=Guard()
    )
    result = await pipeline.run(request, services_for(request, model).runtime)
    assert result.status == "FAILED"
    assert result.error is not None and result.error.code == "SEARCH_UNAVAILABLE"
    assert result.answer is None and result.imageObservations == []
    assert not model.requests and inquiry.calls == 0


async def test_injected_pipeline_cancellation_during_read_does_not_call_model() -> None:
    request, _ = image_fixture()
    model = ScriptedLLM()
    context = services_for(request, model).runtime

    def cancel(http_request: httpx.Request) -> httpx.Response:
        context.cancel()
        return ok(http_request)

    result = await SupervisorPipeline(model, image_reader=reader(cancel), image_guard=Guard()).run(
        request, context
    )
    assert result.status == "SUPERSEDED"
    assert result.answer is None and result.imageObservations == []
    assert not model.requests


async def test_injected_reader_does_not_change_text_only_execution() -> None:
    request = make_request(question_count=4)
    model = ScriptedLLM(
        decision("CALL_ROLE", AgentRole.INQUIRY),
        decision("ASK_USER"),
    )

    def unexpected_read(_: httpx.Request) -> httpx.Response:
        raise AssertionError("텍스트 실행에서는 이미지를 조회하지 않는다")

    result = await SupervisorPipeline(
        model, {AgentRole.INQUIRY: InquiryStub(ask=True)}, image_reader=reader(unexpected_read)
    ).run(request, services_for(request, model).runtime)
    assert result.status == "SUCCEEDED"
    assert result.imageObservations == []
    assert len(result.questions) == 1


async def test_injected_pipeline_allows_guarded_image_run_with_ticket_client() -> None:
    request, _ = image_fixture()
    model = ScriptedLLM(extraction(request, []), decision("ASK_USER"))

    class Client:
        def bind(self, request, context):
            return object()

    pipeline = SupervisorPipeline(
        model, ticket_client=Client(), image_reader=reader(ok), image_guard=Guard()
    )
    result = await pipeline.run(request, services_for(request, model).runtime)
    assert result.status == "SUCCEEDED" and result.questions


async def test_image_only_handoff_at_question_limit_uses_public_snapshot_and_verified_ticket():
    import json

    from hops_ai.agents.ticket.proposal import TicketDecision, TicketDecisions
    from hops_ai.rules.image_publication import EMPTY_SUMMARY
    from hops_ai.services.tickets import TicketHTTPClient
    from tests.unit.test_ticket_tools import result as stored_result

    request, ids = image_fixture()
    payload = request.model_dump(mode="json")
    payload["messages"][0]["content"] = ""
    payload["problems"][0]["questionCount"] = 5
    request = AiRunRequest.model_validate(payload)
    ref = request.problems[0].id
    system = request.problems[0].reportedSystemId
    private = "문의자만 볼 수 있는 화면 해석"
    parsed = extraction(request, ids)
    parsed = parsed.model_copy(
        update={"problems": [parsed.problems[0].model_copy(update={"summary": private})]}
    )
    model = ScriptedLLM(
        parsed,
        decision("CALL_ROLE", role="TICKET"),
        TicketDecisions(
            decisions=[
                TicketDecision(
                    problemRef=ref,
                    title=private,
                    responsibleSystemCandidateId=system,
                    supports=[],
                    knowledgeEvidenceIds=[],
                )
            ]
        ),
        decision("PROPOSE_TICKETS"),
    )
    commands = []

    def ticket_api(http):
        if http.method == "POST":
            commands.append(json.loads(http.content))
        return httpx.Response(
            200, json=stored_result(runId=request.runId, inquiryVersion=request.inquiryVersion)
        )

    client = TicketHTTPClient(
        Settings(
            _env_file=None,
            spring_base_url="https://spring.example.test",
            spring_service_token="A" * 43,
            ticket_poll_interval_seconds=0,
        ),
        transport=httpx.MockTransport(ticket_api),
    )
    result = await SupervisorPipeline(
        model, ticket_client=client, image_reader=reader(ok), image_guard=Guard()
    ).run(request, services_for(request, model).runtime)
    assert result.status == "SUCCEEDED", result.error
    assert len(commands) == 1 and not result.questions
    command = commands[0]
    assert private in command["problem"]["summary"]
    assert command["proposal"]["title"] == EMPTY_SUMMARY
    assert command["proposal"]["standardRequestSnapshot"]["summary"] == EMPTY_SUMMARY
    assert command["messageLinks"] == []
    assert all(image.questionRef is None for image in result.imageObservations)
    assert result.ticketProposals[0].title == EMPTY_SUMMARY
    assert "티켓 생성과 담당자 배정이 확인" in result.answer


async def test_injected_pipeline_never_traces_image_or_text_content() -> None:
    class Trace:
        def __init__(self):
            self.events = []

        def start_as_current_observation(self, **values):
            self.events.append(values)
            return self

        def __enter__(self):
            return self

        def __exit__(self, *_):
            return None

        def update(self, **values):
            self.events.append(values)

    request, ids = image_fixture()
    model = ScriptedLLM(
        extraction(request, ids[:1]),
        decision("ASK_USER"),
    )
    trace = Trace()
    pipeline = SupervisorPipeline(
        model,
        {AgentRole.INQUIRY: ExtractionInquiryAgent()},
        image_reader=reader(ok),
        image_guard=Guard(),
        tracing=RunTracing(trace, capture_content=True),
    )
    result = await pipeline.run(request, services_for(request, model).runtime)
    assert result.status == "SUCCEEDED"
    assert trace.events
    assert request.messages[0].content not in repr(trace.events)
    assert "오류 안내" not in repr(trace.events)
    assert repr(PNG) not in repr(trace.events)
    assert all(image_id not in repr(trace.events) for image_id in ids)


async def test_ambiguous_image_fails_instead_of_silently_discarding_observation() -> None:
    request, ids = image_fixture(problem_ids=[])
    model = ScriptedLLM(
        extraction(request, ids[:1]),
        decision("ASK_USER"),
    )
    result = await Supervisor(
        {AgentRole.INQUIRY: ExtractionInquiryAgent()}, image_reader=reader(ok), image_guard=Guard()
    ).analyze(request, services_for(request, model))
    assert result.status == "FAILED"
    assert result.error is not None and result.error.code == "INVALID_OUTPUT"
    assert result.answer is None and result.questions == result.imageObservations == []


async def test_first_inquiry_with_one_sourced_new_problem_produces_confirmation() -> None:
    request, ids = image_fixture(problem_ids=[])
    payload = request.model_dump(mode="json")
    payload["problemIds"] = []
    payload["problems"] = []
    payload["messages"][0]["content"] = ""
    request = AiRunRequest.model_validate(payload)

    model = ScriptedLLM(
        extraction(request, ids[:1]),
        decision("ASK_USER"),
    )
    result = await Supervisor(
        {AgentRole.INQUIRY: ExtractionInquiryAgent()}, image_reader=reader(ok), image_guard=Guard()
    ).analyze(request, services_for(request, model))
    assert result.status == "SUCCEEDED"
    assert result.imageObservations[0].problemRef == "new:1"
    assert result.imageObservations[0].questionRef is not None
    assert result.answer is not None and "오류 안내" in result.answer
    result.validate_image_observations_for(request)


async def test_image_model_call_shares_budget_with_supervisor() -> None:
    request, ids = image_fixture()
    payload = request.model_dump(mode="json")
    payload["limits"]["maxModelCalls"] = 1
    request = AiRunRequest.model_validate(payload)
    model = ScriptedLLM(extraction(request, ids[:1]))
    result = await Supervisor(
        {AgentRole.INQUIRY: ExtractionInquiryAgent()}, image_reader=reader(ok), image_guard=Guard()
    ).analyze(request, services_for(request, model))
    assert result.status == "FAILED"
    assert result.error is not None and result.error.code == "BUDGET_EXCEEDED"
    assert result.answer is None and result.imageObservations == []
    assert len(model.requests) == 1


async def test_cancellation_during_image_read_produces_superseded_result() -> None:
    request, _ = image_fixture()
    model = ScriptedLLM()
    services = services_for(request, model)

    def cancel(http_request: httpx.Request) -> httpx.Response:
        services.runtime.cancel()
        return ok(http_request)

    result = await Supervisor(image_reader=reader(cancel), image_guard=Guard()).analyze(
        request, services
    )
    assert result.status == "SUPERSEDED"
    assert result.error is not None and result.error.code == "SUPERSEDED"
    assert result.answer is None and not model.requests


async def test_no_available_question_keeps_observation_unconfirmed_and_informs_requester() -> None:
    request, ids = image_fixture()
    payload = make_request(question_count=5, outcome="STORED").model_dump(mode="json")
    payload["messages"][0]["imageAttachments"] = request.messages[0].model_dump(mode="json")[
        "imageAttachments"
    ]
    request = AiRunRequest.model_validate(payload)
    model = ScriptedLLM(
        extraction(request, ids[:1]),
        decision(),
    )
    result = await Supervisor(
        {AgentRole.INQUIRY: ExtractionInquiryAgent()}, image_reader=reader(ok), image_guard=Guard()
    ).analyze(request, services_for(request, model))
    assert result.status == "SUCCEEDED"
    assert len(result.imageObservations) == 1
    assert result.imageObservations[0].questionRef is None
    assert not result.questions
    assert result.answer is not None and "확인되지 않아" in result.answer
    assert "오류 안내" not in result.answer
    result.validate_image_observations_for(request)


@pytest.mark.parametrize("unsafe", ["missing-reader", "missing-guard", "content-tracing"])
async def test_image_run_rejects_unsafe_service_configuration(unsafe: str) -> None:
    request, _ = image_fixture()
    services = services_for(request, ScriptedLLM())
    image_reader = reader(ok)
    guard = Guard()
    if unsafe == "missing-guard":
        guard = None
    elif unsafe == "missing-reader":
        image_reader = None
    elif unsafe == "content-tracing":
        services = replace(services, tracing=RunTracing(capture_content=True))
    with pytest.raises(InputRejected):
        await Supervisor(image_reader=image_reader, image_guard=guard).analyze(request, services)
