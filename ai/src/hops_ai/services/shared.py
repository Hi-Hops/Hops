"""호출 측이 준비한 공통 의존성. 연결의 생성·종료는 각 어댑터의 소유자가 관리한다."""

from collections.abc import Mapping
from dataclasses import dataclass, field

from hops_ai.contracts.roles import Assessment
from hops_ai.harness.context import RunContext
from hops_ai.services.llm.client import LLMClient, LLMImage
from hops_ai.services.tickets import TicketSession
from hops_ai.services.tools.base import ToolGateway
from hops_ai.services.tracing import RunTracing


@dataclass(frozen=True)
class SharedServices:
    """한 run의 실행 문맥과 모델·도구 인터페이스를 함께 전달한다.

    create_run_services가 요청별 RunContext를 생성하고 나머지 구현체는 그대로 주입한다.
    SupervisorRuntime은 이 객체를 복사해 누적 제한 wrapper를 적용한다.
    기본 서비스나 테스트 대역을 여기서 자동 생성하지 않는다.
    """

    runtime: RunContext
    llm: LLMClient
    tools: ToolGateway
    tracing: RunTracing = field(default_factory=RunTracing)
    ticket_tools: TicketSession | None = None
    # 같은 실행 안에서 현재 권한 재조회가 끝난 동일 근거의 검증된 판정만 재사용한다.
    assessment_cache: dict[str, Assessment] = field(default_factory=dict, repr=False)
    # 해당 run에서 가드레일을 마친 임시 이미지. State/wire/추적에 직렬화하지 않는다.
    image_inputs: Mapping[str, LLMImage] = field(default_factory=dict, repr=False)
