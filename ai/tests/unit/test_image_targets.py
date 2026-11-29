"""이미지 분석 대상과 결과의 권한 범위를 검증한다."""

from uuid import uuid4

import pytest

from hops_ai.contracts.wire import AiResult, AiRunRequest
from tests.supervisor_fixtures import PROBLEM, make_request


def fixture():
    payload = make_request().model_dump(mode="json")
    ids = [str(uuid4()), str(uuid4())]
    payload["messages"][0]["imageAttachments"] = [
        {"attachmentId": image_id, "digest": "a" * 64} for image_id in ids
    ]
    return AiRunRequest.model_validate(payload), ids


@pytest.mark.parametrize("invalid", ["duplicate", "unknown", "outside-run"])
def test_image_analysis_targets_are_validated_against_input_scope(invalid: str) -> None:
    request, ids = fixture()
    payload = request.model_dump(mode="json")
    other = str(uuid4())
    payload["problems"].append(dict(payload["problems"][0], id=other))
    selected = {"duplicate": [PROBLEM, PROBLEM], "unknown": [str(uuid4())], "outside-run": [other]}
    payload["messages"][0]["imageAttachments"][0]["analysisProblemIds"] = selected[invalid]
    with pytest.raises(ValueError):
        AiRunRequest.model_validate(payload)


def test_observation_cannot_use_other_problem_than_image_selection() -> None:
    request, ids = fixture()
    payload = request.model_dump(mode="json")
    other = str(uuid4())
    payload["problems"].append(dict(payload["problems"][0], id=other))
    payload["problemIds"] = [PROBLEM, other]
    payload["messages"][0]["imageAttachments"][0]["analysisProblemIds"] = [PROBLEM]
    request = AiRunRequest.model_validate(payload)
    result = AiResult.model_validate(
        {
            "contractVersion": request.contractVersion,
            "runId": request.runId,
            "kind": request.kind,
            "inquiryId": request.inquiryId,
            "inquiryVersion": request.inquiryVersion,
            "status": "SUCCEEDED",
            "answer": "확인해 주세요.",
            "problemProposals": [],
            "questions": [],
            "guide": None,
            "ticketProposals": [],
            "caseProposal": None,
            "evidence": [],
            "error": None,
            "imageObservations": [
                {
                    "observationRef": "img-1",
                    "attachmentId": ids[0],
                    "messageId": request.messages[0].id,
                    "messageRevision": request.messages[0].revision,
                    "problemRef": other,
                    "text": "오류 안내",
                    "questionRef": None,
                }
            ],
        }
    )
    with pytest.raises(ValueError):
        result.validate_image_observations_for(request)
