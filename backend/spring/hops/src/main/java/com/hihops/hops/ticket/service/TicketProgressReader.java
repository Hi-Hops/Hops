package com.hihops.hops.ticket.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.hihops.hops.agent.domain.AgentRun;
import com.hihops.hops.agent.domain.AgentTask;
import com.hihops.hops.agent.domain.RunStatus;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.global.exception.ErrorResponse;
import com.hihops.hops.global.filter.RequestIdFilter;
import com.hihops.hops.ticket.domain.Ticket;
import com.hihops.hops.ticket.domain.TicketWorkLog;
import com.hihops.hops.ticket.domain.WorkLogType;
import com.hihops.hops.ticket.dto.CaseGenerationResponse;
import com.hihops.hops.ticket.dto.ResolutionRequestResponse;
import com.hihops.hops.ticket.repository.TicketEventRepository;
import com.hihops.hops.ticket.repository.TicketProgressQueryRepository;

import tools.jackson.databind.JsonNode;

import lombok.RequiredArgsConstructor;

/** 처리·확인·사례 생성의 저장 결과를 읽는다. GET에서 실행·저장·성공 상태를 만들지 않는다. */
@Service
@RequiredArgsConstructor
public class TicketProgressReader {
    private final TicketEventRepository events;
    private final TicketProgressQueryRepository runs;
    private final TicketStoredData data;

    public ResolutionRequestResponse resolution(Ticket ticket, List<TicketWorkLog> records) {
        var history = resolutionHistory(ticket);
        ResolutionRequestResponse result = history.isEmpty() ? null : history.getLast();
        if (result == null) {
            if (ticket.getConfirmRequestedAt() != null) unavailable();
            return null;
        }
        UUID source = result.sourceId();
        TicketWorkLog record = records.stream().filter(value -> value.getId().equals(source)).findFirst().orElse(null);
        if (!ticket.getId().equals(result.ticketId()) || !ticket.getInquiry().getId().equals(result.inquiryId())
                || !ticket.getInquiryProblem().getId().equals(result.problemId()) || !"WORK_RECORD".equals(result.source())
                || result.sourceVersion() != 1 || record == null
                || (record.getLogType() != WorkLogType.RESOLVED && record.getLogType() != WorkLogType.IMPLEMENTED)) {
            unavailable();
        }
        return result;
    }

    /**
     * 처리 기록 하나가 만든 해결 확인 요청과 그 응답(ticket_event에 저장된 최신 값)을 읽는다.
     * 사례는 원 처리 기록에 고정되므로 같은 티켓의 다른 처리 기록이 만든 요청을 대신 쓰지 않는다.
     */
    public ResolutionRequestResponse resolution(TicketWorkLog record) {
        var ticket = record.getTicket();
        ResolutionRequestResponse result = null;
        for (var request : resolutionHistory(ticket)) {
            if (record.getId().equals(request.sourceId())) result = request;
        }
        if (result == null || !ticket.getId().equals(result.ticketId())
                || !ticket.getInquiry().getId().equals(result.inquiryId())
                || !ticket.getInquiryProblem().getId().equals(result.problemId()) || !"WORK_RECORD".equals(result.source())
                || result.sourceVersion() != 1
                || (record.getLogType() != WorkLogType.RESOLVED && record.getLogType() != WorkLogType.IMPLEMENTED)) {
            unavailable();
        }
        return result;
    }

    /** 요청 사이의 기존 이력 순서를 유지하되 같은 요청 안에서는 높은 revision의 응답을 보존한다. */
    private List<ResolutionRequestResponse> resolutionHistory(Ticket ticket) {
        var latest = new LinkedHashMap<UUID, ResolutionRequestResponse>();
        for (var event : events.findByTicketIdOrderByCreatedAtAscIdAsc(ticket.getId())) {
            if (event.getAfterData() == null) continue;
            var node = data.parse(event.getAfterData()).get("resolutionRequest");
            if (node == null || node.isNull()) continue;
            var request = data.value(node, ResolutionRequestResponse.class);
            var previous = latest.remove(request.id());
            latest.put(request.id(), previous != null && previous.requestRevision() > request.requestRevision()
                    ? previous : request);
        }
        return List.copyOf(latest.values());
    }

    public CaseGenerationResponse generation(Ticket ticket) {
        var curations = runs.findCurationsByTicketId(ticket.getId());
        if (curations.isEmpty()) return null;
        return generation(curations.getLast());
    }

    public UUID generationTicketId(UUID generationId) {
        return curation(generationId).getTicket().getId();
    }

    public CaseGenerationResponse generation(UUID generationId) {
        return generation(curation(generationId));
    }

    private AgentRun curation(UUID generationId) {
        return runs.findById(generationId).filter(run -> run.getTask() == AgentTask.CURATION && run.getTicket() != null
                && run.getTriggerWorkLog() != null).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private CaseGenerationResponse generation(AgentRun run) {
        var record = run.getTriggerWorkLog();
        if (!record.getTicket().getId().equals(run.getTicket().getId())
                || !run.getInquiry().getId().equals(run.getTicket().getInquiry().getId())
                || (record.getLogType() != WorkLogType.RESOLVED && record.getLogType() != WorkLogType.IMPLEMENTED)
                || record.getVerificationResult() == null || record.getVerificationResult().isBlank()) unavailable();
        String state;
        UUID caseId = null;
        ErrorResponse error = null;
        if (run.getRunStatus() == RunStatus.QUEUED) {
            state = "PENDING";
        } else if (run.getRunStatus() == RunStatus.RUNNING) {
            state = "RUNNING";
        } else if (run.getRunStatus() == RunStatus.SUCCEEDED) {
            var validation = run.getValidationResult() == null ? null : data.parse(run.getValidationResult());
            if (noReusableCase(run, validation)) {
                state = "NO_REUSABLE_CASE";
            } else {
                var resolved = runs.findCaseByWorkLogId(run.getTriggerWorkLog().getId())
                        .orElseThrow(() -> new BusinessException(ErrorCode.SERVICE_UNAVAILABLE));
                if (resolved.getCuratorRun() == null || !resolved.getCuratorRun().getId().equals(run.getId())) unavailable();
                state = "SUCCEEDED";
                caseId = resolved.getId();
            }
        } else {
            state = "FAILED";
            error = ErrorResponse.of(ErrorCode.SERVICE_UNAVAILABLE, RequestIdFilter.currentRequestId());
        }
        return new CaseGenerationResponse(run.getId(), run.getTriggerWorkLog().getId(), state, caseId, error);
    }

    private boolean noReusableCase(AgentRun run, JsonNode validation) {
        if (validation == null) return false;
        if ("NO_REUSABLE_CASE".equals(validation.path("caseGenerationState").asString())) return true;
        // 별도 사례 저장 흐름은 적용 여부와 저장 자원 목록을 기록한다. 빈 자원만으로 성공을 추측하지 않는다.
        if (!validation.path("applied").isBoolean() || !validation.path("applied").asBoolean()
                || !validation.path("resources").isArray() || !validation.path("resources").isEmpty()
                || run.getResult() == null) return false;
        var reusable = data.parse(run.getResult()).path("caseProposal").path("reusable");
        return reusable.isBoolean() && !reusable.asBoolean();
    }

    private static void unavailable() {
        throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
    }
}
