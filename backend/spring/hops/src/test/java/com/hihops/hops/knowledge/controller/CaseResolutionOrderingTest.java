package com.hihops.hops.knowledge.controller;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.UUID;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 해결 확인 요청과 응답의 저장 시간이 같아도 요청 revision이 역전되지 않아야 한다. */
class CaseResolutionOrderingTest extends CaseDraftFixture {
    @ParameterizedTest
    @ValueSource(strings = {"RESOLVED", "UNRESOLVED"})
    void 같은_저장_시각의_이벤트_ID_순서가_달라도_해결_응답을_유지한다(String decision) throws Exception {
        UUID caseId = draft();
        String resolutionId = detail().path("activeResolutionRequest").path("id").asString();
        result(command(requester, "/resolution-requests/" + resolutionId + "/responses", mapper.createObjectNode()
                .put("requestId", UUID.randomUUID().toString()).put("expectedRequestRevision", 1)
                .put("decision", decision)));
        // 시간 정밀도가 같고 UUID의 정렬이 업무 순서와 반대인 상황을 명시적으로 재현한다.
        jdbc.update("""
                UPDATE ticket_event SET created_at='2026-01-01T00:00:00Z',
                    id=CASE WHEN after_data->'resolutionRequest'->>'state'='PENDING'
                        THEN '00000000-0000-7000-8000-000000000002'::uuid
                        ELSE '00000000-0000-7000-8000-000000000001'::uuid END
                WHERE ticket_id=? AND after_data->'resolutionRequest' IS NOT NULL
                """, ticket);
        mvc.perform(as(staff, get("/api/v2/tickets/" + ticket)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.activeResolutionRequest.state").value(decision))
                .andExpect(jsonPath("$.activeResolutionRequest.requestRevision").value(2));
        mvc.perform(as(requester, get("/api/v2/resolution-requests/" + resolutionId)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value(decision))
                .andExpect(jsonPath("$.requestRevision").value(2));
        var approve = mapper.createObjectNode().put("requestId", UUID.randomUUID().toString())
                .put("expectedCaseVersion", 1);
        var response = mvc.perform(command(staff, "/cases/" + caseId + "/approvals", approve));
        if ("RESOLVED".equals(decision)) response.andExpect(status().isOk());
        else response.andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPROVAL_PRECONDITION_FAILED"));
    }
}
