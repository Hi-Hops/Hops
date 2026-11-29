"""AI 서버 앱 조립. 실행 파이프라인이 주입된 경우에만 실행 접수를 연다."""

from asyncio import to_thread
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI

from hops_ai.api.auth import ServiceAuthMiddleware
from hops_ai.api.errors import install_error_handlers
from hops_ai.api.routes import health, runs
from hops_ai.api.routes import index_jobs as index_job_routes
from hops_ai.harness.budget import Clock
from hops_ai.harness.errors import ComponentNotReady
from hops_ai.persistence.index_jobs import IndexJobStore
from hops_ai.persistence.run_ledger import RunLedger
from hops_ai.services.attachments import SpringImageReader
from hops_ai.services.image_guard import LocalImageGuard
from hops_ai.services.indexing.clients import OpenAIEmbeddings, SpringCaseSource
from hops_ai.services.indexing.jobs import IndexJobService
from hops_ai.services.indexing.stores import GraphStore, VectorStore
from hops_ai.services.llm.openai import OpenAIClient
from hops_ai.services.retrieval.factory import knowledge_source_for, relation_source_for
from hops_ai.services.runs.admission import RunAdmissionService
from hops_ai.services.runs.events import RunEventHub
from hops_ai.services.runs.executor import RunExecutor, RunPipeline, server_ceilings
from hops_ai.services.runs.maintenance import LedgerMaintenance
from hops_ai.services.runs.supervisor import SupervisorPipeline
from hops_ai.services.tickets import TicketHTTPClient
from hops_ai.services.tracing import RunTracing
from hops_ai.settings import RunMode, Settings


def create_app(
    settings: Settings | None = None,
    *,
    ledger: RunLedger | None = None,
    pipeline: RunPipeline | None = None,
    clock: Clock | None = None,
    index_jobs: IndexJobService | None = None,
) -> FastAPI:
    resolved = settings or Settings()
    tracing = RunTracing()
    if resolved.mode is RunMode.REAL and pipeline is None:
        # 실제 모델 실행은 내부 API·OpenAI 키·모델이 모두 있을 때만 연다.
        # 하나라도 없으면 Fake로 대체하지 않고 거부한다.
        key = resolved.openai_api_key.get_secret_value() if resolved.openai_api_key else ""
        if (
            not resolved.internal_api_enabled
            or not key.strip()
            or not resolved.supervisor_model.strip()
        ):
            raise ComponentNotReady("real runtime")
        if resolved.langfuse_public_key and resolved.langfuse_secret_key:
            from langfuse import Langfuse
            from opentelemetry.sdk.trace import TracerProvider

            tracing = RunTracing(
                Langfuse(
                    public_key=resolved.langfuse_public_key.get_secret_value(),
                    secret_key=resolved.langfuse_secret_key.get_secret_value(),
                    base_url=resolved.langfuse_base_url or None,
                    tracer_provider=TracerProvider(),
                ),
                capture_content=resolved.langfuse_capture_content,
            )
        pipeline = SupervisorPipeline(
            OpenAIClient(
                key,
                resolved.supervisor_model,
                role_models=resolved.role_models,
                image_models=resolved.image_models,
            ),
            knowledge_source=knowledge_source_for(resolved),
            relation_source=relation_source_for(resolved),
            tracing=tracing,
            ticket_client=TicketHTTPClient(resolved) if resolved.ticket_tools_enabled else None,
            assess_evidence=resolved.knowledge_assessment,
            guide_excerpt=resolved.guide_excerpt,
            generate_questions=resolved.generate_questions,
            fast_intake_questions=resolved.fast_intake_questions,
            image_reader=SpringImageReader(resolved) if resolved.image_inputs_enabled else None,
            image_guard=LocalImageGuard() if resolved.image_inputs_enabled else None,
        )
    resolved_ledger = ledger
    if resolved.internal_api_enabled and resolved_ledger is None:
        # 활성 프로필의 DSN과 서비스 토큰은 Settings에서 먼저 검증한다.
        if resolved.runtime_dsn is None:
            raise ComponentNotReady("AI runtime DB")
        resolved_ledger = RunLedger(resolved.runtime_dsn.get_secret_value())
    if (
        index_jobs is None
        and resolved.internal_api_enabled
        and resolved.runtime_dsn is not None
        and resolved.index_jobs_configured
    ):
        index_jobs = _index_job_service(resolved)

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        app.state.run_executor = None
        app.state.run_events = RunEventHub()
        if resolved_ledger is None:
            yield
            return
        # 잠금 확보와 중단 실행 복구가 실패하면 앱을 기동하지 않는다.
        async with resolved_ledger:
            app.state.run_ledger = resolved_ledger
            executor: RunExecutor | None = None
            if pipeline is not None:
                admission = RunAdmissionService(resolved_ledger, server_ceilings(resolved))
                executor = RunExecutor(
                    resolved_ledger,
                    admission,
                    pipeline,
                    resolved,
                    clock=clock,
                    events=app.state.run_events,
                )
                app.state.run_executor = executor
            maintenance = LedgerMaintenance(
                resolved_ledger,
                recovery_interval=resolved.ledger_recovery_interval_seconds,
                expiry_interval=resolved.ledger_expiry_interval_seconds,
            )
            maintenance.start()
            app.state.index_jobs = index_jobs
            try:
                yield
            finally:
                app.state.index_jobs = None
                if index_jobs is not None:
                    await index_jobs.shutdown()
                # 종료가 시작되면 먼저 준비 상태를 내리고 주기 작업을 멈춘다.
                app.state.run_executor = None
                await maintenance.stop()
                # 소유 세션을 닫기 전에 실행을 멈춘다. 남은 run은 다음 복구에서 UNKNOWN이 된다.
                if executor is not None:
                    await executor.shutdown()
                if tracing.client is not None:
                    await to_thread(tracing.client.shutdown)

    app = FastAPI(title="Hops AI", description="PRD 기반 AI 서버 골격", lifespan=lifespan)
    app.state.settings = resolved
    app.include_router(health.router)
    if resolved.internal_api_enabled:
        if resolved.ai_service_token is None:
            raise ComponentNotReady("AI service token")
        app.add_middleware(ServiceAuthMiddleware, token=resolved.ai_service_token)
        install_error_handlers(app)
        app.include_router(runs.router)
        app.include_router(index_job_routes.router)
    return app


def _index_job_service(settings: Settings) -> IndexJobService:
    """승인 사례 색인 작업 조립. 설정 확인(index_jobs_configured)을 통과한 뒤에만 부른다."""
    assert settings.runtime_dsn and settings.search_dsn and settings.neo4j_url
    assert settings.neo4j_password and settings.openai_api_key
    assert settings.spring_base_url and settings.spring_service_token
    embeddings = OpenAIEmbeddings(settings.openai_api_key.get_secret_value())
    return IndexJobService(
        IndexJobStore(settings.runtime_dsn.get_secret_value()),
        SpringCaseSource(
            settings.spring_base_url, settings.spring_service_token.get_secret_value()
        ),
        {
            "VECTOR": VectorStore(settings.search_dsn.get_secret_value(), embeddings),
            "NEO4J": GraphStore(
                settings.neo4j_url,
                settings.neo4j_username,
                settings.neo4j_password.get_secret_value(),
                settings.neo4j_database,
            ),
        },
        wait_seconds=settings.index_wait_seconds,
    )
