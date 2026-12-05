"""이미지 관찰을 출처가 분명한 문제의 질문 묶음에만 연결한다."""

from dataclasses import dataclass

from hops_ai.contracts.types import QUESTION_LIMIT
from hops_ai.contracts.wire import (
    AiRunRequest,
    ImageObservationProposal,
    ProblemProposal,
    QuestionProposal,
)
from hops_ai.harness.errors import OutputRejected


@dataclass(frozen=True)
class BoundImageQuestions:
    questions: tuple[QuestionProposal, ...]
    observations: tuple[ImageObservationProposal, ...]


def bind_joint_image_questions(
    request: AiRunRequest,
    questions: list[QuestionProposal],
    observations: list[ImageObservationProposal],
    *,
    proposals: list[ProblemProposal],
    max_extra_chars: int,
) -> BoundImageQuestions:
    """Inquiry가 검증한 기존/신규 문제 참조를 그대로 사용하고 추가 질문 묶음을 만들지 않는다."""
    sources = {
        image.attachmentId: (message, image)
        for message in request.messages
        for image in message.imageAttachments
    }
    known = {problem.id for problem in request.problems} | {p.problemRef for p in proposals}
    counts = {problem.id: problem.questionCount for problem in request.problems}
    by_problem = {question.problemRef: index for index, question in enumerate(questions)}
    if len(by_problem) != len(questions):
        raise OutputRejected("문제마다 하나의 질문 묶음만 허용합니다")
    updated = list(questions)
    linked: list[ImageObservationProposal] = []
    included: dict[tuple[str, str], str] = {}
    remaining = max(0, max_extra_chars)
    for item in observations:
        source = sources.get(item.attachmentId)
        if (
            source is None
            or item.problemRef not in known
            or (item.messageId, item.messageRevision) != (source[0].id, source[0].revision)
        ):
            raise OutputRejected("공동 추출 관찰의 출처와 문제를 확인할 수 없습니다")
        if source[1].analysisProblemIds and item.problemRef not in source[1].analysisProblemIds:
            raise OutputRejected("공동 추출 관찰이 선택한 분석 범위와 다릅니다")
        question_ref = None
        if item.problemRef in by_problem and counts.get(item.problemRef, 0) < QUESTION_LIMIT:
            index = by_problem[item.problemRef]
            question = updated[index]
            extra = f"\n\n화면에 ‘{item.text}’가 보이나요?"
            duplicate = included.get((item.problemRef, item.text))
            if duplicate is not None:
                question_ref = duplicate
            elif len(extra) <= remaining and len(question.text) + len(extra) <= 4000:
                updated[index] = question.model_copy(update={"text": question.text + extra})
                question_ref = question.bundleRef
                remaining -= len(extra)
                included[(item.problemRef, item.text)] = question_ref
        linked.append(item.model_copy(update={"questionRef": question_ref}))
    return BoundImageQuestions(tuple(updated), tuple(linked))
