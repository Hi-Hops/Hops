package com.hihops.hops.image.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.global.idempotency.IdempotentRequest;
import com.hihops.hops.global.idempotency.CommandReceipt;
import com.hihops.hops.global.idempotency.OperationState;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.service.ImageAssetService;
import com.hihops.hops.image.service.ImageBindingService;
import com.hihops.hops.image.service.ImageCleanupService;
import com.hihops.hops.image.service.ImageExpiryService;
import com.hihops.hops.image.service.port.ImageObjectStore;
import com.hihops.hops.image.service.port.ImageUsagePolicy;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;

import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"hops.image-attachments.enabled=true", "hops.image-attachments.bucket=test-private"})
@AutoConfigureMockMvc
@ActiveProfiles({"db", "test"})
@Import(IndependentImageAssetTest.ProfileTestPolicy.class)
class IndependentImageAssetTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper mapper;
    @Autowired ImageAssetService images;
    @Autowired ImageBindingService bindings;
    @Autowired ImageExpiryService expiry;
    @Autowired ImageCleanupService cleanup;
    @Autowired PlatformTransactionManager transactions;
    @Autowired AtomicBoolean rejectRegistration;
    @MockitoBean S3Client s3Client;
    @MockitoBean ImageObjectStore store;
    @MockitoBean ImagePrivacyProtector privacy;
    private final UUID department = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();

    @BeforeEach
    void setup() {
        rejectRegistration.set(false);
        when(privacy.protect(any())).thenAnswer(call -> call.getArgument(0));
        when(store.putOrVerify(any(), any())).thenReturn(ImageObjectStore.SaveResult.STORED);
        jdbc.update("INSERT INTO department(id, code, name) VALUES (?, ?, '이미지 원장 검사')", department,
                "IA_" + department.toString().substring(0, 8));
        for (UUID id : new UUID[]{owner, other}) {
            jdbc.update("INSERT INTO member(id, login_id, employee_no, password_hash, name, department_id) "
                    + "VALUES (?, ?, ?, 'fixture', '테스트', ?)", id, id.toString(), id.toString(), department);
        }
    }

    @AfterEach
    void cleanupData() {
        jdbc.update("DELETE FROM image_asset WHERE owner_member_id IN (?, ?)", owner, other);
        jdbc.update("DELETE FROM idempotency_key WHERE actor_member_id IN (?, ?)", owner, other);
        jdbc.update("DELETE FROM member WHERE id IN (?, ?)", owner, other);
        jdbc.update("DELETE FROM department WHERE id=?", department);
    }

    @Test
    void 문의_생성_전에도_원장_API에서_소유자만_이미지를_조회한다() throws Exception {
        UUID request = UUID.randomUUID();
        String receipt = mvc.perform(post("/api/v2/image-attachments").with(jwt().jwt(j -> j.subject(owner.toString())))
                        .header(IdempotentRequest.HEADER, request).contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("requestId", request, "mediaType", "image/png", "dataBase64", image()))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(mapper.readTree(receipt).path("resource").path("id").asString());
        mvc.perform(get("/api/v2/images/{id}", id).with(jwt().jwt(j -> j.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.purpose").value("INQUIRY_ATTACHMENT"))
                .andExpect(jsonPath("$.state").value("READY")).andExpect(jsonPath("$.mediaType").value("image/png"))
                .andExpect(jsonPath("$.messageId").doesNotExist()).andExpect(jsonPath("$.contentSha256").doesNotExist());
        mvc.perform(get("/api/v2/images/{id}", id).with(jwt().jwt(j -> j.subject(other.toString()))))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v2/images/{id}", UUID.randomUUID()).with(jwt().jwt(j -> j.subject(owner.toString()))))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v2/images/{id}", id)).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry WHERE requester_member_id=?", Integer.class, owner)).isZero();
    }

    @Test
    void 다른_용도는_문의_행_없이_등록되고_문의_연결은_서버와_FK에서_거부한다() throws Exception {
        UUID id = uploadProfile(UUID.randomUUID());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry_image_attachment WHERE id=?", Integer.class, id)).isZero();
        mvc.perform(get("/api/v2/images/{id}", id).with(jwt().jwt(j -> j.subject(owner.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.purpose").value("PROFILE"));
        mvc.perform(get("/api/v2/image-attachments/{id}", id).with(jwt().jwt(j -> j.subject(owner.toString()))))
                .andExpect(status().isNotFound());
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(
                tx -> bindings.claim(owner, id, ImagePurpose.INQUIRY_ATTACHMENT)))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> jdbc.update("INSERT INTO inquiry_image_attachment(id) VALUES (?)", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT image_status FROM image_asset WHERE id=?", String.class, id)).isEqualTo("READY");
        verify(privacy, never()).protect(any());
    }

    @Test
    void 같은_키의_다른_용도_재요청은_기존_영수증을_반환하지_않는다() throws Exception {
        UUID request = UUID.randomUUID();
        uploadProfile(request);
        assertThatThrownBy(() -> images.upload(ImagePurpose.INQUIRY_ATTACHMENT,
                new IdempotentRequest(owner, request, "POST", "/test/profile-images", ""), "image/png", image()))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_KEY_REUSED));
        verify(privacy, never()).protect(any());
    }

    @Test
    void 사용처_등록이_실패하면_원장과_명령_예약이_롤백되고_같은_키로_재시도한다() throws Exception {
        UUID request = UUID.randomUUID();
        rejectRegistration.set(true);
        assertThatThrownBy(() -> uploadProfile(request)).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_asset WHERE owner_member_id=?", Integer.class, owner)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_key WHERE actor_member_id=?", Integer.class, owner)).isZero();
        verify(store, never()).putOrVerify(any(), any());
        rejectRegistration.set(false);
        assertThat(uploadProfile(request)).isNotNull();
        verify(store).putOrVerify(any(), any());
    }

    @Test
    void 문의_연결이_없는_이미지도_용도별_보관시간과_공통_만료_정리를_적용한다() throws Exception {
        UUID id = uploadProfile(UUID.randomUUID());
        assertThat(jdbc.queryForObject("SELECT expires_at-created_at BETWEEN interval '59 minutes' AND interval '61 minutes' "
                + "FROM image_asset WHERE id=?", Boolean.class, id)).isTrue();
        assertThatThrownBy(() -> cleanup.deleteVersionPage(id, null)).isInstanceOf(IllegalStateException.class);
        verify(store, never()).deleteVersionPage(any(), any());
        jdbc.update("UPDATE image_asset SET expires_at=clock_timestamp()-interval '1 day' WHERE id=?", id);
        expiry.expireBatch();
        assertThat(jdbc.queryForObject("SELECT image_status FROM image_asset WHERE id=?", String.class, id)).isEqualTo("EXPIRED");
        when(store.deleteVersionPage(id, null)).thenReturn(new ImageObjectStore.VersionPage(1, null));
        assertThat(cleanup.deleteVersionPage(id, null).deletedVersions()).isEqualTo(1);
        verify(store).deleteVersionPage(id, null);
    }

    @Test
    void 저장_결과가_미확정이면_같은_키와_같은_이미지로_복구한다() throws Exception {
        UUID request = UUID.randomUUID();
        when(store.putOrVerify(any(), any())).thenReturn(ImageObjectStore.SaveResult.UNKNOWN);
        CommandReceipt pending = profileReceipt(request);
        assertThat(pending.state()).isEqualTo(OperationState.PENDING);
        UUID id = pending.resource().id();
        assertThat(jdbc.queryForObject("SELECT upload_lease_token IS NULL FROM image_asset WHERE id=?", Boolean.class, id)).isTrue();
        when(store.putOrVerify(any(), any())).thenReturn(ImageObjectStore.SaveResult.STORED);
        CommandReceipt ready = profileReceipt(request);
        assertThat(ready.state()).isEqualTo(OperationState.SUCCEEDED);
        assertThat(ready.resource().id()).isEqualTo(id);
        assertThat(ready.operationId()).isEqualTo(pending.operationId());
        assertThat(profileReceipt(request)).isEqualTo(ready);
        verify(store, times(2)).putOrVerify(any(), any());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM image_asset WHERE owner_member_id=?", Integer.class, owner)).isOne();
    }

    @Test
    void 진행_중인_임대는_중복_저장하지_않고_중단된_임대는_이어받는다() throws Exception {
        UUID request = UUID.randomUUID();
        when(store.putOrVerify(any(), any())).thenReturn(ImageObjectStore.SaveResult.UNKNOWN);
        UUID id = profileReceipt(request).resource().id();
        jdbc.update("UPDATE image_asset SET upload_lease_token=?, upload_lease_until=clock_timestamp()+interval '1 minute' WHERE id=?",
                UUID.randomUUID(), id);
        when(store.putOrVerify(any(), any())).thenReturn(ImageObjectStore.SaveResult.STORED);
        assertThat(profileReceipt(request).state()).isEqualTo(OperationState.PENDING);
        verify(store).putOrVerify(any(), any());
        jdbc.update("UPDATE image_asset SET upload_lease_until=clock_timestamp()-interval '1 second' WHERE id=?", id);
        assertThat(profileReceipt(request).state()).isEqualTo(OperationState.SUCCEEDED);
        verify(store, times(2)).putOrVerify(any(), any());
    }

    @Test
    void 같은_키의_동시_업로드는_저장소를_한_번만_호출한다() throws Exception {
        UUID request = UUID.randomUUID();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(store.putOrVerify(any(), any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return ImageObjectStore.SaveResult.STORED;
        });
        var first = CompletableFuture.supplyAsync(() -> {
            try { return profileReceipt(request); }
            catch (Exception failure) { throw new CompletionException(failure); }
        });
        CommandReceipt second;
        try {
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            second = profileReceipt(request);
            assertThat(second.state()).isEqualTo(OperationState.PENDING);
        } finally { release.countDown(); }
        CommandReceipt ready = first.get(10, TimeUnit.SECONDS);
        assertThat(ready.resource()).isEqualTo(second.resource());
        assertThat(ready.state()).isEqualTo(OperationState.SUCCEEDED);
        verify(store).putOrVerify(any(), any());
    }

    @Test
    void 접수_기간이_지난_PENDING만_만료시키고_READY와_BOUND는_보존한다() throws Exception {
        UUID ready = uploadProfile(UUID.randomUUID());
        UUID bound = uploadProfile(UUID.randomUUID());
        new TransactionTemplate(transactions).executeWithoutResult(tx -> bindings.claim(owner, bound, ImagePurpose.PROFILE));
        when(store.putOrVerify(any(), any())).thenReturn(ImageObjectStore.SaveResult.UNKNOWN);
        CommandReceipt old = profileReceipt(UUID.randomUUID());
        CommandReceipt recent = profileReceipt(UUID.randomUUID());
        jdbc.update("UPDATE idempotency_key SET expires_at=clock_timestamp()-interval '1 day' WHERE operation_id=?", old.operationId());
        assertThat(expiry.expireBatch()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT image_status FROM image_asset WHERE id=?", String.class, old.resource().id())).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT image_status FROM image_asset WHERE id=?", String.class, recent.resource().id())).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT image_status FROM image_asset WHERE id=?", String.class, ready)).isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT image_status FROM image_asset WHERE id=?", String.class, bound)).isEqualTo("BOUND");
        when(store.deleteVersionPage(old.resource().id(), null)).thenReturn(new ImageObjectStore.VersionPage(1, null));
        assertThat(cleanup.deleteVersionPage(old.resource().id(), null).deletedVersions()).isOne();
    }

    @Test
    void 접수_기간이_지나도_활성_업로드는_만료시키지_않는다() throws Exception {
        when(store.putOrVerify(any(), any())).thenReturn(ImageObjectStore.SaveResult.UNKNOWN);
        CommandReceipt pending = profileReceipt(UUID.randomUUID());
        UUID id = pending.resource().id();
        jdbc.update("UPDATE idempotency_key SET expires_at=clock_timestamp()-interval '1 day' WHERE operation_id=?", pending.operationId());
        jdbc.update("UPDATE image_asset SET upload_lease_token=?, upload_lease_until=clock_timestamp()+interval '1 minute' WHERE id=?",
                UUID.randomUUID(), id);
        assertThat(expiry.expireBatch()).isZero();
        jdbc.update("UPDATE image_asset SET upload_lease_until=clock_timestamp()-interval '1 second' WHERE id=?", id);
        assertThat(expiry.expireBatch()).isOne();
    }

    @Test
    void 만료_후_늦게_끝난_저장은_READY로_되돌리지_않고_객체_정리를_다시_요청한다() throws Exception {
        when(store.putOrVerify(any(), any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            UUID id = call.getArgument(0);
            jdbc.update("UPDATE idempotency_key SET expires_at=clock_timestamp()-interval '1 day' WHERE resource_id=?", id);
            jdbc.update("UPDATE image_asset SET upload_lease_until=clock_timestamp()-interval '1 second' WHERE id=?", id);
            assertThat(expiry.expireBatch()).isOne();
            jdbc.update("UPDATE image_asset SET object_cleaned_at=clock_timestamp() WHERE id=?", id);
            return ImageObjectStore.SaveResult.STORED;
        });
        assertThatThrownBy(() -> profileReceipt(UUID.randomUUID())).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.OPERATION_RESULT_EXPIRED));
        assertThat(jdbc.queryForObject("SELECT image_status FROM image_asset WHERE owner_member_id=?", String.class, owner)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT object_cleaned_at IS NULL FROM image_asset WHERE owner_member_id=?", Boolean.class, owner)).isTrue();
    }

    private CommandReceipt profileReceipt(UUID request) throws Exception {
        return images.upload(ImagePurpose.PROFILE,
                new IdempotentRequest(owner, request, "POST", "/test/profile-images", ""), "image/png", image()).receipt();
    }

    private UUID uploadProfile(UUID request) throws Exception {
        // 공통 도메인의 독립성을 위한 테스트 사용처다. 프로필 공개 API를 구현한 것은 아니다.
        var receipt = profileReceipt(request);
        assertThat(receipt.state()).isEqualTo(OperationState.SUCCEEDED);
        return receipt.resource().id();
    }

    private String image() throws Exception {
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", output);
        return Base64.getEncoder().encodeToString(output.toByteArray());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ProfileTestPolicy {
        @Bean AtomicBoolean rejectRegistration() {
            return new AtomicBoolean();
        }

        @Bean ImageUsagePolicy testProfileUsage(AtomicBoolean rejectRegistration) {
            return new ImageUsagePolicy() {
                public ImagePurpose purpose() { return ImagePurpose.PROFILE; }
                public Duration unboundTtl() { return Duration.ofHours(1); }
                public void onReserved(UUID imageId) {
                    if (rejectRegistration.get()) throw new IllegalStateException("합성 사용처 등록 실패");
                }
            };
        }
    }
}
