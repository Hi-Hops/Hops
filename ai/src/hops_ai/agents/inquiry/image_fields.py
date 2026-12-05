"""화면 판독과 질문 계획을 연결한다. 질문에서 생략한 값을 업무 사실로 승격하지 않는다."""

from collections import defaultdict
from collections.abc import Sequence
from dataclasses import replace

from hops_ai.agents.inquiry.extraction import InquiryExtraction
from hops_ai.agents.inquiry.forms import QuestionPlan, compose_from_prompts
from hops_ai.contracts.roles import ImageFieldHint
from hops_ai.contracts.wire import AiRunRequest
from hops_ai.harness.errors import OutputRejected

UNREADABLE_PROMPTS = {
    "taskOrScreen": (
        "이미지에서 읽기 어려운 화면·메뉴 이름만 채팅으로 적어 주시겠어요? "
        "개인정보는 제외해 주세요."
    ),
    "actualBehavior": (
        "이미지에서 읽기 어려운 오류·안내 문구만 채팅으로 적어 주시겠어요? "
        "개인정보는 제외해 주세요."
    ),
}


def image_field_hints(
    extraction: InquiryExtraction, request: AiRunRequest
) -> dict[int, list[ImageFieldHint]]:
    """모델의 항목 연결을 현재 첨부·문제·관찰과 대조한다. null은 문구를 추측하지 않는다."""
    sources = {
        ref.attachmentId: (message, ref)
        for message in request.messages
        for ref in message.imageAttachments
    }
    grouped = defaultdict(list)
    seen = set()
    for item in extraction.imageFields:
        source = sources.get(item.attachmentId)
        if (
            source is None
            or source[0].sender != "USER"
            or item.problemIndex >= len(extraction.problems)
        ):
            raise OutputRejected("이미지 판독 항목의 출처나 문제를 확인할 수 없습니다")
        message, ref = source
        problem_ref = extraction.problems[item.problemIndex].problemRef
        if ref.analysisProblemIds and problem_ref not in ref.analysisProblemIds:
            raise OutputRejected("이미지 판독 항목이 선택한 분석 범위를 벗어났습니다")
        key = (item.problemIndex, item.attachmentId, item.field)
        if key in seen:
            raise OutputRejected("이미지 판독 항목이 중복됐습니다")
        seen.add(key)
        text = None
        if item.observationIndex is not None:
            if item.observationIndex >= len(extraction.imageObservations):
                raise OutputRejected("이미지 판독 항목의 관찰이 없습니다")
            claim = extraction.imageObservations[item.observationIndex]
            if (claim.problemIndex, claim.attachmentId) != (item.problemIndex, item.attachmentId):
                raise OutputRejected("이미지 판독 항목과 관찰의 출처가 다릅니다")
            text = claim.text
            if any(
                old.problemId == problem_ref
                and old.attachmentId == item.attachmentId
                and old.messageId == message.id
                and old.messageRevision == message.revision
                and old.text == text
                and old.state in ("INCORRECT", "UNKNOWN")
                for old in request.imageObservationContext
            ):
                # 부정하거나 모른다고 한 관찰을 질문 생략의 근거로 재사용하지 않는다.
                continue
        grouped[item.problemIndex].append(
            ImageFieldHint(
                field=item.field,
                attachmentId=item.attachmentId,
                messageId=message.id,
                messageRevision=message.revision,
                text=text,
            )
        )
    return dict(grouped)


def readable_fields(hints: Sequence[ImageFieldHint]) -> dict[str, str]:
    """같은 항목의 일부라도 읽지 못했으면 전체 항목을 안다고 취급하지 않는다."""
    unreadable = {item.field for item in hints if item.text is None}
    return {item.field: item.text for item in hints if item.text and item.field not in unreadable}


def text_gap_question(plan: QuestionPlan, hints: Sequence[ImageFieldHint]) -> QuestionPlan:
    if plan.action != "ASK":
        return plan
    unreadable = {item.field for item in hints if item.text is None}
    prompts = tuple(
        UNREADABLE_PROMPTS[field] if field in unreadable else prompt
        for field, prompt in zip(plan.fields, plan.prompts, strict=True)
    )
    return replace(plan, prompts=prompts, text=compose_from_prompts(prompts))
