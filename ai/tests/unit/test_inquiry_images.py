"""공동 추출의 같은 호출·출처·미확인 상태를 검사한다. 모델의 실제 판독 품질 검사는 아니다."""

import json
from dataclasses import replace
from types import MappingProxyType

import pytest
from pydantic import ValidationError

from hops_ai.agents.inquiry.agent import ExtractionInquiryAgent
from hops_ai.agents.inquiry.extraction import ExtractedImageObservation, InquiryExtraction
from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.state import RoleRequest
from hops_ai.contracts.wire import AiRunRequest
from hops_ai.harness.errors import InputRejected, OutputRejected
from hops_ai.services.llm.client import LLMImage
from tests.supervisor_fixtures import (
    MESSAGE,
    PROBLEM,
    SYSTEM,
    make_request,
    reserve,
    running_state,
    uid,
)
from tests.unit.test_inquiry_agent import extracted, first_message_request, services_for

IMAGE = uid(201)
SECOND_IMAGE = uid(202)
PNG = b"\x89PNG\r\n\x1a\nredacted-synthetic"


def image_request(text="", *, existing=False, count=1):
    request = make_request() if existing else first_message_request("placeholder")
    payload = request.model_dump(mode="json")
    payload["messages"][0]["content"] = text
    payload["messages"][0]["imageAttachments"] = [
        {"attachmentId": image, "digest": "a" * 64} for image in (IMAGE, SECOND_IMAGE)[:count]
    ]
    return AiRunRequest.model_validate(payload)


def observation(*, image=IMAGE, index=0):
    return ExtractedImageObservation(
        problemIndex=index, attachmentId=image, text="화면에 오류 403 표시"
    )


async def invoke(request, extraction, *, images=None):
    services, llm = services_for(request, extraction)
    if images is None:
        images = {
            ref.attachmentId: LLMImage("image/png", PNG, True)
            for message in request.messages
            for ref in message.imageAttachments
        }
    services = replace(services, image_inputs=MappingProxyType(images))
    state = reserve(running_state(request), AgentRole.INQUIRY, "image-inv")
    result = await ExtractionInquiryAgent().run(RoleRequest("image-inv", state), services)
    return result, llm


async def test_selected_system_is_kept_for_an_image_only_first_message():
    payload = image_request().model_dump(mode="json")
    payload["messages"][0]["reportedSystemId"] = SYSTEM
    result, llm = await invoke(
        AiRunRequest.model_validate(payload),
        InquiryExtraction(
            problems=[extracted(problemRef=None, systemCode=None, actualBehavior=None)],
            imageObservations=[observation()],
        ),
    )
    assert result.problems[0].reportedSystemCandidateId == SYSTEM
    assert all("system" not in question.requestedFields for question in result.questions)
    assert (
        json.loads(llm.requests[0].messages[1].content)["messages"][0]["selectedSystemCode"]
        == "ELECTRONIC_APPROVAL"
    )


def test_selected_system_outside_the_server_access_scope_is_rejected():
    from hops_ai.supervisor.validation import validate_request

    payload = image_request().model_dump(mode="json")
    payload["messages"][0]["reportedSystemId"] = uid(999)
    with pytest.raises(InputRejected, match="접근 범위"):
        validate_request(AiRunRequest.model_validate(payload))


@pytest.mark.parametrize("text", ["", "전자결재 화면에서 문제가 생겼어요"])
async def test_image_and_text_are_analyzed_in_one_extraction_call(text):
    result, llm = await invoke(
        image_request(text, count=2),
        InquiryExtraction(
            problems=[extracted(problemRef=None, actualBehavior=None)],
            imageObservations=[observation(), observation(image=SECOND_IMAGE)],
        ),
    )
    assert len(llm.requests) == 1
    call = llm.requests[0]
    assert call.prompt_version == "inquiry-extraction-v14"
    assert json.loads(call.messages[1].content)["messages"][0]["text"] == text
    assert [json.loads(message.content)["attachmentId"] for message in call.messages[2:]] == [
        IMAGE,
        SECOND_IMAGE,
    ]
    assert all(message.images[0].privacy_guarded for message in call.messages[2:])
    assert all(message.images[0].data == PNG for message in call.messages[2:])
    assert result.problems[0].facts == []
    assert result.problems[0].details.actualBehavior is None
    assert len(result.imageObservations) == 2
    assert all(
        item.problemRef == "new:1" and item.messageId == MESSAGE and item.messageRevision == 1
        for item in result.imageObservations
    )
    assert "미확인" in result.problems[0].summary
    if not text:
        assert result.problems[0].reportedSystemCandidateId is None


async def test_image_text_cannot_be_forged_as_a_user_quote():
    result, _ = await invoke(
        image_request(),
        InquiryExtraction(
            problems=[extracted(problemRef=None)],
            imageObservations=[observation()],
        ),
    )
    assert result.problems[0].facts == []
    assert result.problems[0].details.actualBehavior is None


async def test_mixed_input_keeps_actual_user_quotes_separate_from_image_observations():
    request = image_request("전자결재에서 결재 문서가 안 보여요")
    result, _ = await invoke(
        request,
        InquiryExtraction(problems=[extracted(problemRef=None)], imageObservations=[observation()]),
    )
    assert result.problems[0].details.actualBehavior == "결재 문서가 안 보여요"
    assert result.problems[0].facts[0].sourceMessageIds == [MESSAGE]
    assert "403" not in result.problems[0].facts[0].text
    assert result.imageObservations[0].text == "화면에 오류 403 표시"


async def test_two_image_problems_have_distinct_refs_and_sources():
    result, _ = await invoke(
        image_request(count=2),
        InquiryExtraction(
            problems=[
                extracted(problemRef=None, actualBehavior=None),
                extracted(problemRef=None, actualBehavior=None),
            ],
            imageObservations=[observation(), observation(image=SECOND_IMAGE, index=1)],
        ),
    )
    assert [problem.problemRef for problem in result.problems] == ["new:1", "new:2"]
    assert [(item.attachmentId, item.problemRef) for item in result.imageObservations] == [
        (IMAGE, "new:1"),
        (SECOND_IMAGE, "new:2"),
    ]


async def test_explicit_image_target_works_without_claiming_the_message_text():
    payload = image_request(existing=True).model_dump(mode="json")
    payload["messages"][0]["problemIds"] = []
    payload["messages"][0]["imageAttachments"][0]["analysisProblemIds"] = [PROBLEM]
    result, _ = await invoke(
        AiRunRequest.model_validate(payload),
        InquiryExtraction(
            problems=[extracted(problemRef=PROBLEM, actualBehavior=None)],
            imageObservations=[observation()],
        ),
    )
    assert result.imageObservations[0].problemRef == PROBLEM
    assert result.problems[0].facts == []


@pytest.mark.parametrize("kind", ["missing", "extra", "unguarded"])
async def test_invalid_run_image_resources_fail_before_model_call(kind):
    request = image_request()
    assets = {IMAGE: LLMImage("image/png", PNG, True)}
    if kind == "missing":
        assets.clear()
    if kind == "extra":
        assets[SECOND_IMAGE] = LLMImage("image/png", PNG, True)
    if kind == "unguarded":
        assets[IMAGE] = LLMImage("image/png", PNG)
    services, llm = services_for(request, InquiryExtraction(problems=[]))
    services = replace(services, image_inputs=assets)
    call = RoleRequest("image-inv", reserve(running_state(request), AgentRole.INQUIRY, "image-inv"))
    with pytest.raises(InputRejected):
        await ExtractionInquiryAgent().run(call, services)
    assert llm.requests == []


@pytest.mark.parametrize("change", ["foreign-image", "foreign-problem", "duplicate", "too-many"])
async def test_invalid_model_observation_references_are_rejected(change):
    claims = [observation()]
    if change == "foreign-image":
        claims = [observation(image=uid(999))]
    if change == "foreign-problem":
        claims = [observation(index=1)]
    if change == "duplicate":
        claims = claims * 2
    if change == "too-many":
        claims = [observation().model_copy(update={"text": f"관찰 {i}"}) for i in range(4)]
    with pytest.raises(OutputRejected):
        await invoke(
            image_request(),
            InquiryExtraction(
                problems=[extracted(problemRef=None, actualBehavior=None)], imageObservations=claims
            ),
        )


async def test_explicit_analysis_scope_does_not_authorize_a_new_problem():
    payload = image_request(existing=True).model_dump(mode="json")
    payload["messages"][0]["imageAttachments"][0]["analysisProblemIds"] = [PROBLEM]
    with pytest.raises(OutputRejected):
        await invoke(
            AiRunRequest.model_validate(payload),
            InquiryExtraction(
                problems=[extracted(problemRef=None, actualBehavior=None)],
                imageObservations=[observation()],
            ),
        )


async def test_image_alone_does_not_create_an_access_request():
    result, _ = await invoke(
        image_request(),
        InquiryExtraction(
            problems=[extracted(problemRef=None, actualBehavior=None, intent="ACCESS_REQUEST")],
            imageObservations=[observation()],
        ),
    )
    assert result.problems[0].intent == "UNKNOWN"
    assert result.problems[0].reportedSystemCandidateId is None


async def test_unclear_image_without_observations_returns_no_invented_problem():
    result, llm = await invoke(image_request(), InquiryExtraction(problems=[]))
    assert len(llm.requests) == 1
    assert result.problems == result.imageObservations == []


@pytest.mark.parametrize("text", [" ", "a\x00b", "\ud800", "가" * 401])
def test_bad_observation_text_is_rejected(text):
    with pytest.raises(ValidationError):
        ExtractedImageObservation(problemIndex=0, attachmentId=IMAGE, text=text)
