"""공동 추출 관찰의 원자적 State 병합과 질문 길이 경계를 검사한다."""

from copy import deepcopy

import pytest
from pydantic import ValidationError

from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.roles import InquiryResult
from hops_ai.contracts.wire import ImageObservationProposal
from hops_ai.harness.errors import OutputRejected
from hops_ai.settings import Settings
from hops_ai.supervisor.image_questions import bind_joint_image_questions
from hops_ai.supervisor.merge import merge_inquiry_result
from tests.supervisor_fixtures import make_problem, reserve, running_state, uid
from tests.unit.test_supervisor_image_graph import image_fixture
from tests.unit.test_supervisor_merge import question


def observation(request, image_id, **changes):
    return ImageObservationProposal.model_validate(
        {
            "observationRef": "image-1",
            "attachmentId": image_id,
            "messageId": request.messages[0].id,
            "messageRevision": 1,
            "problemRef": request.problems[0].id,
            "text": "오류 403 표시",
            "questionRef": None,
            **changes,
        }
    )


@pytest.mark.parametrize(
    "changes",
    [
        {"attachmentId": uid(900)},
        {"messageId": uid(901)},
        {"messageRevision": 2},
        {"problemRef": "new:unknown"},
        {"questionRef": "unknown-question"},
    ],
)
def test_invalid_observation_merge_does_not_mutate_state(changes):
    request, ids = image_fixture()
    state = reserve(running_state(request), AgentRole.INQUIRY, "image-inv")
    original = deepcopy(state)
    result = InquiryResult(
        invocationId="image-inv",
        problems=[make_problem()],
        questions=[question()],
        imageObservations=[observation(request, ids[0], **changes)],
    )
    with pytest.raises(OutputRejected):
        merge_inquiry_result(state, result)
    assert state == original


def test_observation_merge_is_idempotent_and_defensively_copied():
    request, ids = image_fixture()
    state = reserve(running_state(request), AgentRole.INQUIRY, "image-inv")
    result = InquiryResult(
        invocationId="image-inv",
        problems=[make_problem()],
        questions=[question()],
        imageObservations=[observation(request, ids[0])],
    )
    merged = merge_inquiry_result(state, result)
    assert merge_inquiry_result(merged, result) is merged
    assert not state["imageObservations"]
    result.imageObservations.clear()
    assert merged["imageObservations"]["image-1"].text == "오류 403 표시"


@pytest.mark.parametrize("budget", [0, 5, 24, 4000])
def test_question_binder_keeps_unconfirmed_observation_within_global_budget(budget):
    request, ids = image_fixture()
    original = question()
    obs = observation(request, ids[0])
    bound = bind_joint_image_questions(
        request, [original], [obs], proposals=[make_problem()], max_extra_chars=budget
    )
    assert len(bound.questions) == 1 and len(bound.observations) == 1
    assert len(bound.questions[0].text) - len(original.text) <= budget
    if bound.observations[0].questionRef:
        assert obs.text in bound.questions[0].text
    else:
        assert bound.questions[0] == original
    assert obs.questionRef is None


def test_same_text_in_two_images_is_asked_once_without_losing_either_source():
    request, ids = image_fixture()
    first = observation(request, ids[0])
    second = observation(request, ids[1], observationRef="image-2")
    bound = bind_joint_image_questions(
        request, [question()], [first, second], proposals=[make_problem()], max_extra_chars=4000
    )
    assert bound.questions[0].text.count("화면에 ‘오류 403 표시’가 보이나요?") == 1
    assert len(bound.observations) == 2
    assert {item.attachmentId for item in bound.observations} == set(ids)
    assert all(item.questionRef == bound.questions[0].bundleRef for item in bound.observations)


@pytest.mark.parametrize(
    "overrides",
    [
        {},
        {"image_models": ["gpt-6-luna"]},
        {"image_models": ["gpt-6-luna"], "spring_base_url": "https://spring.example.test"},
        {
            "image_models": ["other-model"],
            "spring_base_url": "https://spring.example.test",
            "spring_service_token": "A" * 43,
        },
    ],
)
def test_image_runtime_flag_requires_model_and_authenticated_reader(overrides):
    with pytest.raises(ValidationError):
        Settings(_env_file=None, image_inputs_enabled=True, **overrides)


def test_image_runtime_flag_uses_routed_extraction_model():
    settings = Settings(
        _env_file=None,
        image_inputs_enabled=True,
        role_models={"inquiry-extraction": "image-model"},
        image_models=["image-model"],
        spring_base_url="https://spring.example.test",
        spring_service_token="A" * 43,
    )
    assert settings.image_inputs_enabled
