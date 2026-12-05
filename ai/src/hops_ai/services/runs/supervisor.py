"""실행 관리자가 발급한 문맥으로 공통 Supervisor를 실행하는 실행 파이프라인.

역할 조합은 생성자로 주입한다. 기본은 registry의 역할이다. 아직 구현되지 않은 역할(PendingAgent)과
지금 State에서 호출이 성립하지 않는 역할은 Supervisor가 고르지 못하게 제한한다
(supervisor.choices). 구현된 역할이 하나도 없으면 실행은 근거 없는 성공 대신
안전한 실패로 끝난다. 역할 담당자는 registry의 자기 역할만 구현하면
이 파이프라인을 바꾸지 않고 연결된다.
"""

from collections.abc import Mapping

from hops_ai.agents.base import Agent
from hops_ai.agents.registry import build_registry
from hops_ai.contracts.domain import AgentRole
from hops_ai.contracts.wire import AiResult, AiRunRequest
from hops_ai.harness.context import RunContext
from hops_ai.harness.errors import OutputRejected, UnsupportedRoute
from hops_ai.harness.policy import ToolPolicy
from hops_ai.services.attachments import SpringImageReader
from hops_ai.services.image_guard import LocalImageGuard
from hops_ai.services.llm.client import LLMClient
from hops_ai.services.retrieval.knowledge_source import KNOWLEDGE_TOOLS, KnowledgeSource
from hops_ai.services.retrieval.relation_source import RelationSource
from hops_ai.services.shared import SharedServices
from hops_ai.services.tickets import TICKET_TOOLS, TicketHTTPClient
from hops_ai.services.tools.base import ToolGateway
from hops_ai.services.tools.disabled import DisabledToolGateway
from hops_ai.services.tracing import RunTracing, TracedLLMClient
from hops_ai.supervisor.graph import Supervisor


class SupervisorPipeline:
    def __init__(
        self,
        llm: LLMClient,
        agents: Mapping[AgentRole, Agent] | None = None,
        *,
        tools: ToolGateway | None = None,
        knowledge_source: KnowledgeSource | None = None,
        tracing: RunTracing | None = None,
        ticket_client: TicketHTTPClient | None = None,
        assess_evidence: bool = False,
        problem_actions: bool | None = None,
        relation_source: RelationSource | None = None,
        guide_excerpt: bool = False,
        generate_questions: bool = True,
        fast_intake_questions: bool = False,
        image_reader: SpringImageReader | None = None,
        image_guard: LocalImageGuard | None = None,
    ) -> None:
        """llm은 원시 클라이언트다. 실행별 누적 예산 wrapper는 Supervisor가 적용한다.

        도구를 주지 않으면 거부 게이트웨이를 쓴다.
        knowledge_source는 기본 역할 조합(agents를 주지 않은 경우)에서만 Knowledge를 연결하며,
        없으면 Knowledge는 연결 전 자리로 남는다. assess_evidence는 같은 경우에 Knowledge가
        검색 근거의 충분성 판정을 만들지 정한다.

        problem_actions는 문제별 행동 경로(판정 모드)를 쓸지 명시한다. 주지 않으면 위 기본 구성
        (판정을 켠 Knowledge 연결)에서만 켠다. 평가 하네스처럼 역할 조합을 주입하는 호출 측은
        질문 분리 같은 구성(`defer_questions`)을 직접 책임지며 이 값을 True로 줘서 켠다.
        """
        if agents is not None and ticket_client is not None:
            # 주입한 역할 조합의 TICKET을 몰래 바꾸지 않는다. 호출 측이 직접 넣는다.
            raise ValueError("agents와 ticket_client를 함께 줄 수 없다")
        registry = dict(
            build_registry(
                knowledge_source,
                execute_tickets=ticket_client is not None,
                assess_evidence=assess_evidence,
                defer_questions=assess_evidence,
                generate_questions=assess_evidence and generate_questions,
                relation_source=relation_source,
                excerpt_guides=guide_excerpt,
            )
            if agents is None
            else agents
        )
        self._ticket_client = ticket_client
        self._image_reader = image_reader
        self._image_guard = image_guard
        self._knowledge_connected = agents is None and knowledge_source is not None
        self._tracing = tracing or RunTracing()
        self._raw_llm = llm
        self._tools = tools or DisabledToolGateway()
        # 판정을 켜면 문제별 행동 경로로 돈다(판정 호출, 질문 분리, 문제별 행동 선택이 한 스위치다).
        # 검색이 연결돼 있어야 하고, 역할 조합을 주입한 경우에는 호출 측이 질문 분리 같은 구성을
        # 책임지므로 켜지 않는다.
        if problem_actions is None:
            problem_actions = assess_evidence and agents is None and knowledge_source is not None
        self._supervisor = Supervisor(
            registry,
            restrict_roles=True,
            problem_actions=problem_actions,
            fast_intake_questions=fast_intake_questions,
            image_reader=image_reader,
            image_guard=image_guard,
        )

    def _tracing_for(self, request: AiRunRequest) -> RunTracing:
        """이 실행에 쓸 추적 설정. 내부 판단 경계(옵션) 실행은 내용을 외부 추적에 남기지 않는다.

        담당자 전용 자료나 이미지가 모델 입력에 들어갈 수 있다.
        본문 추적 설정이 켜져 있어도 이 실행에서는 끈다(SEC-02, LLM02).
        """
        sensitive_input = (
            request.publicationPolicy is not None
            or bool(request.imageObservationContext)
            or request.accessContext.retrievalScopes is not None
            or any(message.imageAttachments for message in request.messages)
        )
        if sensitive_input and self._tracing.capture_content:
            return RunTracing(self._tracing.client, capture_content=False)
        return self._tracing

    async def run(self, request: AiRunRequest, context: RunContext) -> AiResult:
        if any(message.imageAttachments for message in request.messages) and (
            self._image_reader is None or self._image_guard is None
        ):
            raise UnsupportedRoute("이미지 조회와 분석 경로가 아직 연결되지 않았습니다")
        tracing = self._tracing_for(request)
        llm = TracedLLMClient(self._raw_llm, tracing) if tracing.client else self._raw_llm
        allowed = dict(context.tool_policy.allowed_by_role)
        if self._ticket_client is not None:
            allowed[AgentRole.TICKET] = TICKET_TOOLS
        if self._knowledge_connected:
            # Spring 내부 읽기 API 호출은 Knowledge 역할만 하며 실행 전체의 toolCalls를 소비한다.
            allowed[AgentRole.KNOWLEDGE] = KNOWLEDGE_TOOLS
        if allowed != context.tool_policy.allowed_by_role:
            context.tool_policy = ToolPolicy.of(allowed)
        ticket_tools = self._ticket_client.bind(request, context) if self._ticket_client else None
        with tracing.observe(
            "hops.ai.run",
            {"kind": request.kind, "messageCount": len(request.messages)},
        ) as span:
            result = await self._supervisor.analyze(
                request,
                SharedServices(
                    runtime=context,
                    llm=llm,
                    tools=self._tools,
                    tracing=tracing,
                    ticket_tools=ticket_tools,
                ),
            )
            if result.imageObservations:
                try:
                    result.validate_image_observations_for(request)
                except ValueError as exc:
                    raise OutputRejected("이미지 관찰의 출처를 확인할 수 없습니다") from exc
            if span is not None:
                output = {
                    "status": result.status,
                    "questionCount": len(result.questions),
                    "ticketProposalCount": len(result.ticketProposals),
                    "errorCode": result.error.code if result.error else None,
                }
                if tracing.capture_content:
                    output["answer"] = result.answer
                span.update(output=output)
            return result
