"""공동 추출의 이미지 입력과 미확인 관찰의 참조를 검증한다. 이미지 바이트는 State에 넣지 않는다."""

import json
from collections import Counter, defaultdict
from collections.abc import Mapping

from hops_ai.agents.inquiry.extraction import (
    SYSTEM_PROMPT,
    ExtractedImageObservation,
    InquiryExtraction,
    build_user_payload,
)
from hops_ai.contracts.wire import AiRunRequest, InputImageRef, InputMessage
from hops_ai.harness.errors import InputRejected, OutputRejected
from hops_ai.services.llm.client import LLMImage, LLMMessage


def extraction_messages(request: AiRunRequest, images: Mapping[str, LLMImage]) -> list[LLMMessage]:
    refs = [(message, image) for message in request.messages for image in message.imageAttachments]
    ids = [image.attachmentId for _, image in refs]
    if len(ids) != len(set(ids)) or set(ids) != set(images):
        raise InputRejected("문의 추출에 필요한 실행 이미지가 일치하지 않습니다")
    if any(not image.privacy_guarded for image in images.values()):
        raise InputRejected("문의 추출 이미지의 개인정보 처리가 준비되지 않았습니다")
    messages = [
        LLMMessage("system", SYSTEM_PROMPT),
        LLMMessage("user", build_user_payload(request)),
    ]
    for source, ref in refs:
        messages.append(
            LLMMessage(
                "user",
                json.dumps(
                    {
                        "messageId": source.id,
                        "messageRevision": source.revision,
                        "attachmentId": ref.attachmentId,
                        "analysisProblemIds": ref.analysisProblemIds,
                    },
                    ensure_ascii=False,
                ),
                (images[ref.attachmentId],),
            )
        )
    return messages


def observation_sources(
    extraction: InquiryExtraction,
    request: AiRunRequest,
) -> dict[int, list[tuple[ExtractedImageObservation, InputMessage, InputImageRef]]]:
    sources = {
        ref.attachmentId: (message, ref)
        for message in request.messages
        for ref in message.imageAttachments
    }
    grouped = defaultdict(list)
    counts: Counter[str] = Counter()
    seen: set[tuple[int, str, str]] = set()
    for claim in extraction.imageObservations:
        source = sources.get(claim.attachmentId)
        if (
            source is None
            or source[0].sender != "USER"
            or claim.problemIndex >= len(extraction.problems)
        ):
            raise OutputRejected("이미지 관찰의 출처나 문제 참조가 올바르지 않습니다")
        message, ref = source
        key = (claim.problemIndex, claim.attachmentId, claim.text)
        counts[claim.attachmentId] += 1
        if key in seen or counts[claim.attachmentId] > 3:
            raise OutputRejected("이미지 관찰이 중복되거나 한도를 넘었습니다")
        seen.add(key)
        target = extraction.problems[claim.problemIndex].problemRef
        if ref.analysisProblemIds and target not in ref.analysisProblemIds:
            raise OutputRejected("이미지 관찰이 선택한 분석 대상과 다릅니다")
        grouped[claim.problemIndex].append((claim, message, ref))
    return dict(grouped)
