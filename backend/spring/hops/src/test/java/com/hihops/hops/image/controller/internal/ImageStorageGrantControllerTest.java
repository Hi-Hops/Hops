package com.hihops.hops.image.controller.internal;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.hihops.hops.global.config.ApiPathConfig;
import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.global.security.ImageStorageIssuerSecurityConfig;
import com.hihops.hops.global.security.InternalServiceSecurityConfig;
import com.hihops.hops.global.security.SecurityConfig;
import com.hihops.hops.global.security.SecurityErrorResponder;
import com.hihops.hops.image.dto.ImageStorageGrant;
import com.hihops.hops.image.service.ImageStorageGrantService;

@WebMvcTest(controllers = ImageStorageGrantController.class, properties = {
        "hops.image-attachments.issuer.enabled=true", "hops.image-attachments.issuer.bucket=fixture-private-bucket",
        "hops.image-attachments.issuer.token=" + ImageStorageGrantControllerTest.TOKEN,
        "SPRING_SERVICE_TOKEN=" + ImageStorageGrantControllerTest.AI_TOKEN})
@Import({ImageStorageIssuerSecurityConfig.class, InternalServiceSecurityConfig.class, SecurityConfig.class,
        SecurityErrorResponder.class, ApiPathConfig.class})
class ImageStorageGrantControllerTest {
    static final String TOKEN = "cHJlc2lnbi1maXh0dXJlLXNlcnZpY2UtdG9rZW4tMzItYnl0ZXM";
    static final String AI_TOKEN = "YWktZml4dHVyZS1zZXJ2aWNlLXRva2VuLTMyaHl0ZXM";
    static final String PATH = "/internal/v2/image-storage/grants";
    private static final String BODY = """
            {"contractVersion":"hops-image-storage-1","operation":"GET",
             "objectKey":"chat-attachments/00000000-0000-4000-8000-000000000001"}
            """;
    @Autowired MockMvc mvc;
    @MockitoBean ImageStorageGrantService service;
    @MockitoBean JwtDecoder decoder;

    @Test
    void 미인증_잘못된토큰_AI토큰_및_사용자JWT를_발급_권한으로_사용하지_않는다() throws Exception {
        for (String token : new String[]{"", "Bearer invalid", "Bearer " + AI_TOKEN}) {
            mvc.perform(post(PATH).header("Authorization", token).contentType(MediaType.APPLICATION_JSON).content(BODY))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
        mvc.perform(post(PATH).with(jwt()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void 전용토큰만_원래_내부경로로_호출하고_URL응답을_캐시하지_않는다() throws Exception {
        when(service.issue(any())).thenReturn(new ImageStorageGrant.Signed("hops-image-storage-1", "GET", "chat-attachments/fixture",
                "https://fixture-bucket.example.test/object?signature=fixture", "2026-01-01T00:00:00Z", Map.of()));
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.operation").value("GET"));
    }

    @Test
    void 발급토큰은_AI_내부API의_권한으로_재사용할_수_없다() throws Exception {
        mvc.perform(post("/internal/v2/runs/fixture/tickets").header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void 잘못된JSON_알수없는필드_빈본문과_과대한본문을_거부한다() throws Exception {
        for (String body : new String[]{"null", "{bad", BODY.replace("\"operation\"", "\"url\":\"https://untrusted\",\"operation\"")}) {
            mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        }
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content("x".repeat(16385)))
                .andExpect(status().isPayloadTooLarge());
        verifyNoInteractions(service);
    }

    @Test
    void GET메서드와_공개API_별칭을_제공하지_않는다() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/v2/internal/v2/image-storage/grants").with(jwt())
                        .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isNotFound());
        verifyNoInteractions(service);
    }

    @Test
    void 외부오류는_공통_서비스오류로_반환한다() throws Exception {
        doThrow(new BusinessException(ErrorCode.SERVICE_UNAVAILABLE)).when(service).issue(any());
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.url").doesNotExist());
    }
}
