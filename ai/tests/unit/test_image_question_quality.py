"""합성 추출 결과로 질문 범위·출처·업무 사실 분리를 검사한다. 실모델 판독 평가는 아니다."""

from copy import deepcopy

import pytest
from pydantic import ValidationError

from hops_ai.agents.inquiry.agent import ExtractionInquiryAgent
from hops_ai.agents.inquiry.asking import form_question_plan, question_plan
from hops_ai.agents.inquiry.extraction import (
    ExtractedImageField,
    InquiryExtraction,
    QuotedValue,
    extraction_schema,
)
from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.roles import ImageFieldHint, InquiryResult, ProblemAnalysis
from hops_ai.contracts.state import RoleRequest
from hops_ai.contracts.wire import AiRunRequest
from hops_ai.harness.errors import OutputRejected
from hops_ai.supervisor.merge import merge_inquiry_result
from tests.supervisor_fixtures import MESSAGE, PROBLEM, make_problem, reserve, running_state, uid
from tests.unit.test_inquiry_agent import extracted, services_for
from tests.unit.test_inquiry_images import IMAGE, SECOND_IMAGE, image_request, invoke, observation

TEXT = "전자결재 문서 조회에서 목록이 보여야 하는데 오늘 문제가 생겼어요"


def field_hint(*, field="actualBehavior", index=None, **changes):
    return ExtractedImageField.model_validate(
        {
            "problemIndex": 0,
            "attachmentId": IMAGE,
            "field": field,
            "observationIndex": index,
            **changes,
        }
    )


def extraction(*, fields, observations=None, **changes):
    return InquiryExtraction(
        problems=[
            extracted(
                **{
                    "problemRef": PROBLEM,
                    "taskOrScreen": QuotedValue(messageId=MESSAGE, quote="문서 조회"),
                    "expectedBehavior": QuotedValue(messageId=MESSAGE, quote="목록이 보여야"),
                    "occurredAt": QuotedValue(messageId=MESSAGE, quote="오늘"),
                    "actualBehavior": None,
                    **changes,
                }
            )
        ],
        imageObservations=observations or [],
        imageFields=fields,
    )


async def merged_fixture(extracted_result, *, request=None):
    request = request or image_request(TEXT, existing=True)
    result, llm = await invoke(request, extracted_result)
    state = reserve(running_state(request), AgentRole.INQUIRY, "image-inv")
    return request, result, merge_inquiry_result(state, result), llm


async def test_unreadable_error_asks_only_for_missing_text_in_both_question_paths():
    request, result, state, llm = await merged_fixture(extraction(fields=[field_hint()]))
    for question in (result.questions[0], question_plan(state, PROBLEM, searched=False)):
        fields = (
            question.requestedFields if hasattr(question, "requestedFields") else question.fields
        )
        assert list(fields) == ["actualBehavior"]
        assert "읽기 어려운 오류·안내 문구만 채팅으로" in question.text
        assert "개인정보는 제외" in question.text
        assert "재첨부" not in question.text and "어떤 업무" not in question.text
    assert not result.imageObservations
    assert result.problems[0].details.actualBehavior is None
    assert len(llm.requests) == 1
    # 새로운 외부 State/API 필드나 이미지 바이트를 최종 계약에 추가하지 않는다.
    assert "imageFields" not in request.model_dump(mode="json")


async def test_readable_error_is_not_asked_as_missing_or_promoted_to_business_fact():
    _, result, state, _ = await merged_fixture(
        extraction(fields=[field_hint(index=0)], observations=[observation()])
    )
    assert result.questions[0].requestedFields == []
    assert "오류 문구가 있으면" not in result.questions[0].text
    assert question_plan(state, PROBLEM, searched=False).fields == ()
    # 질문 생략은 업무 필수 정보 확보나 관찰의 사용자 확인이 아니다.
    assert form_question_plan(state, PROBLEM, searched=False).fields == ("actualBehavior",)
    assert result.problems[0].details.actualBehavior is None
    assert not any(f.sourceImageObservationIds for f in result.problems[0].facts)


async def test_user_text_answer_supersedes_an_unreadable_image_hint():
    result, _ = await invoke(
        image_request(TEXT, existing=True),
        extraction(
            fields=[field_hint()],
            actualBehavior=QuotedValue(messageId=MESSAGE, quote="문제가 생겼어요"),
        ),
    )
    assert result.questions == []
    assert result.problems[0].details.actualBehavior == "문제가 생겼어요"


async def test_previously_asked_field_is_not_asked_again():
    payload = image_request(TEXT, existing=True).model_dump(mode="json")
    payload["problems"][0]["askedFields"] = ["actualBehavior"]
    _, result, state, _ = await merged_fixture(
        extraction(fields=[field_hint()]), request=AiRunRequest.model_validate(payload)
    )
    assert not result.questions
    assert question_plan(state, PROBLEM, searched=False).action != "ASK"


async def test_same_run_reextraction_keeps_readings_but_new_unreadable_hint_replaces_them():
    _, result, state, _ = await merged_fixture(
        extraction(fields=[field_hint(index=0)], observations=[observation()])
    )
    for hint in (None, result.analysis[0].imageFields[0].model_copy(update={"text": None})):
        invocation = "rerun-empty" if hint is None else "rerun-unreadable"
        state = reserve(state, AgentRole.INQUIRY, invocation)
        latest = result.model_copy(
            update={
                "invocationId": invocation,
                "questions": [],
                "imageObservations": [],
                "analysis": [
                    result.analysis[0].model_copy(update={"imageFields": [hint] if hint else []})
                ],
            }
        )
        state = merge_inquiry_result(state, latest)
        assert len(state["analysis"][PROBLEM].imageFields) == 1
        current = state["analysis"][PROBLEM].imageFields[0]
        assert current.text == (None if hint else observation().text)


async def test_user_unknown_reply_does_not_repeat_the_unreadable_field():
    from hops_ai.agents.inquiry.extraction import UnknownClaim

    text = TEXT + " 오류 문구는 모르겠어요"
    _, result, state, _ = await merged_fixture(
        extraction(
            fields=[field_hint()],
            unknownFields=[
                UnknownClaim(field="actualBehavior", messageId=MESSAGE, quote="모르겠어요")
            ],
        ),
        request=image_request(text, existing=True),
    )
    assert not result.questions
    assert question_plan(state, PROBLEM, searched=False).action != "ASK"
    assert "실제 동작" in result.problems[0].unknowns


async def test_image_text_gap_respects_the_existing_five_question_limit():
    payload = image_request(TEXT, existing=True).model_dump(mode="json")
    payload["problems"][0]["questionCount"] = 5
    _, result, state, _ = await merged_fixture(
        extraction(fields=[field_hint()]), request=AiRunRequest.model_validate(payload)
    )
    assert not result.questions
    assert question_plan(state, PROBLEM, searched=False).action != "ASK"


async def test_unreadable_prompt_is_fixed_without_an_extra_question_model_call():
    request, _, state, _ = await merged_fixture(extraction(fields=[field_hint()]))
    services, llm = services_for(request)
    result = await ExtractionInquiryAgent(generate_questions=True).run(
        RoleRequest("ask-image", state, targets=(PROBLEM,), action="ASK"), services
    )
    assert result.questionSource == "FIXED"
    assert "채팅으로" in result.questions[0].text
    assert not llm.requests


async def test_partially_readable_multi_image_field_still_asks_for_the_unreadable_text():
    request = image_request(TEXT, existing=True, count=2)
    _, result, state, _ = await merged_fixture(
        extraction(
            fields=[field_hint(index=0), field_hint(attachmentId=SECOND_IMAGE)],
            observations=[observation()],
        ),
        request=request,
    )
    assert result.questions[0].requestedFields == ["actualBehavior"]
    assert "읽기 어려운 오류·안내 문구만" in question_plan(state, PROBLEM, searched=False).text


@pytest.mark.parametrize("status", ["INCORRECT", "UNKNOWN"])
async def test_rejected_observation_cannot_suppress_the_missing_field(status):
    payload = image_request(TEXT, existing=True).model_dump(mode="json")
    payload["imageObservationContext"] = [
        {
            "observationId": uid(800),
            "observationRevision": 2,
            "attachmentId": IMAGE,
            "messageId": MESSAGE,
            "messageRevision": 1,
            "problemId": PROBLEM,
            "text": observation().text,
            "state": status,
        }
    ]
    _, result, state, _ = await merged_fixture(
        extraction(fields=[field_hint(index=0)], observations=[observation()]),
        request=AiRunRequest.model_validate(payload),
    )
    assert result.analysis[0].imageFields == []
    assert result.questions[0].requestedFields == ["actualBehavior"]
    assert "actualBehavior" in question_plan(state, PROBLEM, searched=False).fields


@pytest.mark.parametrize(
    "changes", [{"attachmentId": uid(999)}, {"problemIndex": 1}, {"observationIndex": 2}]
)
async def test_forged_or_missing_extraction_references_are_rejected(changes):
    with pytest.raises(OutputRejected):
        await invoke(image_request(TEXT, existing=True), extraction(fields=[field_hint(**changes)]))


async def test_cross_image_observation_and_duplicate_field_are_rejected():
    request = image_request(TEXT, existing=True, count=2)
    with pytest.raises(OutputRejected, match="출처가 다릅니다"):
        await invoke(
            request,
            extraction(
                fields=[field_hint(index=0, attachmentId=SECOND_IMAGE)],
                observations=[observation()],
            ),
        )
    with pytest.raises(OutputRejected, match="중복"):
        await invoke(request, extraction(fields=[field_hint(), field_hint()]))


@pytest.mark.parametrize("field", ["system", "intent", "occurredAt", "expectedBehavior"])
def test_image_fields_cannot_fill_system_intent_time_or_expectation(field):
    with pytest.raises(ValidationError):
        field_hint(field=field)


@pytest.mark.parametrize(
    "changes",
    [
        {"attachmentId": uid(999)},
        {"messageId": uid(999)},
        {"messageRevision": 2},
        {"text": "없는 관찰"},
    ],
)
def test_merge_revalidates_field_provenance_without_mutating_state(changes):
    request = image_request(TEXT, existing=True)
    state = reserve(running_state(request), AgentRole.INQUIRY, "inv")
    before = deepcopy(state)
    result = InquiryResult(
        invocationId="inv",
        problems=[make_problem()],
        questions=[],
        analysis=[
            ProblemAnalysis(
                problemRef=PROBLEM,
                keywords=[],
                featureCandidates=[],
                imageFields=[
                    ImageFieldHint.model_validate(
                        {
                            "field": "actualBehavior",
                            "attachmentId": IMAGE,
                            "messageId": MESSAGE,
                            "messageRevision": 1,
                            "text": None,
                            **changes,
                        }
                    )
                ],
            )
        ],
    )
    with pytest.raises(OutputRejected):
        merge_inquiry_result(state, result)
    assert state == before


def test_image_field_schema_requires_nullable_observation_reference_for_strict_output():
    schema = extraction_schema([])
    assert "imageFields" in schema["required"]
    field = schema["$defs"]["ExtractedImageField"]
    assert "observationIndex" in field["required"]
    assert {"type": "null"} in field["properties"]["observationIndex"]["anyOf"]


@pytest.mark.parametrize("judgment", [False, True])
async def test_text_and_readable_screen_ask_only_for_the_unreadable_error_through_graph(judgment):
    import hashlib

    from hops_ai.supervisor.graph import Supervisor
    from tests.unit.test_knowledge_wiring import services_for as judgment_services
    from tests.unit.test_problem_graph import judgment_supervisor
    from tests.unit.test_supervisor_graph import ScriptedLLM, decision
    from tests.unit.test_supervisor_image_graph import PNG, Guard, ok, reader

    payload = image_request(TEXT, existing=True).model_dump(mode="json")
    payload["messages"][0]["imageAttachments"][0]["digest"] = hashlib.sha256(PNG).hexdigest()
    request = AiRunRequest.model_validate(payload)
    output = extraction(
        fields=[field_hint(field="taskOrScreen", index=0), field_hint()],
        observations=[observation().model_copy(update={"text": "문서 조회 화면"})],
    )
    model = ScriptedLLM(output, *([] if judgment else [decision("ASK_USER")]))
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
    assert result.status == "SUCCEEDED", result.error
    assert len(result.questions) == 1
    assert result.questions[0].requestedFields == ["actualBehavior"]
    assert "읽기 어려운 오류·안내 문구만 채팅으로" in result.answer
    assert "어떤 업무" not in result.answer and "재첨부" not in result.answer
    assert result.problemProposals[0].details.actualBehavior is None
    assert len(result.imageObservations) == 1
    assert sum(call.prompt_version == "inquiry-extraction-v14" for call in model.requests) == 1
    assert not any(call.prompt_version.startswith("inquiry.question") for call in model.requests)
