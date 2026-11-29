"""로컬 통합 검증 전용 합성 LLM 서버. 운영 앱은 이 모듈을 가져오지 않는다.

OpenAI를 호출하지 않는다. 실제 Supervisor·역할·guard·Spring 도구를 사용하며,
고정 DEMO-403 그림의 관찰과 명시적 양식 원문만 결정적으로 반환한다.
AI ledger는 MemoryLedger이므로 재시작 내구성을 검증하는 서버가 아니다.
"""

import json
import os
from collections import Counter
from urllib.parse import urlsplit

from hops_ai.agents.curator.drafting import CaseDraft
from hops_ai.agents.inquiry.extraction import DETAIL_FIELDS, InquiryExtraction
from hops_ai.agents.ticket.proposal import TicketDecisions
from hops_ai.main import create_app
from hops_ai.services.attachments import SpringImageReader
from hops_ai.services.image_guard import LocalImageGuard
from hops_ai.services.llm.client import LLMResponse, LLMUsage
from hops_ai.services.retrieval.fixture_source import FixtureKnowledgeSource
from hops_ai.services.runs.supervisor import SupervisorPipeline
from hops_ai.services.tickets import TicketHTTPClient
from hops_ai.settings import Settings
from hops_ai.supervisor.decision import SupervisorDecision
from tests.doubles.ledger import MemoryLedger


class SyntheticImageModel:
    def __init__(self):
        self.calls = Counter()
        self.joint_images = 0
        self.guarded_images = 0

    async def generate(self, request):
        self.calls[request.prompt_version] += 1
        payload = json.loads(request.messages[1].content)
        if request.response_model is InquiryExtraction:
            images = [image for message in request.messages for image in message.images]
            self.joint_images += len(images)
            self.guarded_images += sum(image.privacy_guarded for image in images)
            problem = {
                "problemRef": payload["existingProblems"][0]["id"]
                if payload["existingProblems"]
                else None,
                "summary": "합성 오류 화면 문의",
                "intent": "OBSERVED_SYMPTOM",
                "systemCode": "ELECTRONIC_APPROVAL",
                "unknownFields": [],
                "keywords": [],
                "featureCandidates": [],
                **dict.fromkeys(DETAIL_FIELDS),
            }
            labels = {
                "taskOrScreen": "업무·화면",
                "expectedBehavior": "기대한 동작",
                "actualBehavior": "실제 현상",
                "occurredAt": "발생 시점",
            }
            for message in payload["messages"]:
                if message["sender"] != "USER":
                    continue
                for line in message["text"].splitlines():
                    for field, label in labels.items():
                        if line.startswith(label + ":"):
                            problem[field] = {
                                "messageId": message["messageId"],
                                "quote": line.split(":", 1)[1].strip(),
                            }
            claims = [
                {
                    "problemIndex": 0,
                    "attachmentId": json.loads(message.content)["attachmentId"],
                    "text": "DEMO-403 오류 안내가 표시됨",
                }
                for message in request.messages
                if message.images
            ]
            parsed = InquiryExtraction.model_validate(
                {"problems": [problem], "imageObservations": claims}
            )
        elif request.response_model is SupervisorDecision:
            actions, roles = payload["allowedActions"], payload["allowedRoles"]
            action, role = "FINISH", None
            if "ASK_USER" in actions:
                action = "ASK_USER"
            elif "PROPOSE_TICKETS" in actions:
                action = "PROPOSE_TICKETS"
            elif "FINISH" not in actions:
                action = "CALL_ROLE"
                role = next(
                    candidate
                    for candidate in ("INQUIRY", "KNOWLEDGE", "TICKET", "CURATOR")
                    if candidate in roles
                )
            parsed = SupervisorDecision(
                nextAction=action, role=role, publicSummary="합성 검증 실행"
            )
        elif request.response_model is TicketDecisions:
            parsed = TicketDecisions.model_validate(
                {
                    "decisions": [
                        {
                            "problemRef": item["problem"]["problemRef"],
                            "title": "합성 오류 문의",
                            "responsibleSystemCandidateId": item["problem"][
                                "reportedSystemCandidateId"
                            ],
                            "supports": [],
                            "knowledgeEvidenceIds": [],
                        }
                        for item in payload["problems"]
                    ]
                }
            )
        elif request.response_model is CaseDraft:
            observation = payload["confirmedImageObservations"][0]
            parsed = CaseDraft(
                reusable=True,
                title="합성 이미지 문의 처리 사례",
                problemStatement=observation["text"],
                applicability="합성 전자결재 환경",
                limitations=["합성 검증 자료"],
                sources=[],
                imageSources=[
                    {"observationId": observation["observationId"], "quote": observation["text"]}
                ],
            )
        else:
            raise AssertionError("합성 검증에서 지원하지 않는 모델 스키마")
        return LLMResponse(parsed, LLMUsage(10, 5), "synthetic-image-workflow")


def build_app():
    spring_url = os.environ["HOPS_AI_SPRING_BASE_URL"]
    target = urlsplit(spring_url)
    if target.scheme != "http" or target.hostname not in (
        "localhost",
        "127.0.0.1",
        "hops-image-local-backend",
    ):
        raise ValueError("합성 서버는 loopback 또는 격리 로컬 backend만 지원합니다")
    settings = Settings(
        _env_file=None,
        internal_api_enabled=True,
        runtime_dsn="postgresql://unused@localhost/hops_ai_runtime",
        ai_service_token=os.environ["AI_SERVICE_TOKEN"],
        spring_service_token=os.environ["SPRING_SERVICE_TOKEN"],
        spring_base_url=spring_url,
        image_inputs_enabled=True,
        supervisor_model="synthetic-image-workflow",
        image_models=["synthetic-image-workflow"],
    )
    model = SyntheticImageModel()
    pipeline = SupervisorPipeline(
        model,
        knowledge_source=FixtureKnowledgeSource(()),
        ticket_client=TicketHTTPClient(settings),
        image_reader=SpringImageReader(settings),
        image_guard=LocalImageGuard(),
    )
    app = create_app(settings, ledger=MemoryLedger(), pipeline=pipeline)

    @app.get("/__synthetic_checks")
    async def counters():
        return {
            "model": "synthetic",
            "calls": dict(model.calls),
            "jointImages": model.joint_images,
            "guardedImages": model.guarded_images,
        }

    return app
