package com.hihops.hops.image.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.hihops.hops.global.exception.BusinessException;
import com.hihops.hops.global.exception.ErrorCode;
import com.hihops.hops.image.client.storage.S3ImageStorageSigner;
import com.hihops.hops.image.config.ImageStorageIssuerProperties;
import com.hihops.hops.image.dto.ImageStorageContract;
import com.hihops.hops.image.dto.ImageStorageGrant;
import com.hihops.hops.image.dto.ImageStorageGrantCommand;
import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.service.port.ImageStorageGrantAuthorizer;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

class ImageStorageGrantServiceTest {
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final String HASH = "00".repeat(32);
    private static final String CHECKSUM = Base64.getEncoder().encodeToString(new byte[32]);
    private final String key = "chat-attachments/" + UUID.randomUUID();
    private final S3Client client = mock(S3Client.class);
    private final ImageStorageGrantAuthorizer access = mock(ImageStorageGrantAuthorizer.class);
    private final S3Presigner presigner = S3Presigner.builder().region(Region.AP_NORTHEAST_2)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("fixture-access", "fixture-secret"))).build();

    private ImageStorageGrantService service(AwsCredentialsProvider credentials) {
        return new ImageStorageGrantService(new S3ImageStorageSigner(presigner, client, credentials,
                new ImageStorageIssuerProperties("fixture-private-bucket", TOKEN, Duration.ofMinutes(2), Duration.ofSeconds(10)),
                Clock.systemUTC()), access);
    }

    private ImageStorageGrantService service() {
        return service(StaticCredentialsProvider.create(AwsBasicCredentials.create("fixture-access", "fixture-secret")));
    }

    @AfterEach
    void close() { presigner.close(); }

    @Test
    void 동시_발급_한도를_초과하면_거부하고_완료후_다시_사용할_수_있다() throws Exception {
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout");
            return null;
        }).when(access).requireAllowed(any());
        var service = service();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = new ArrayList<Future<Map<String, Object>>>();
            try {
                for (int index = 0; index < 4; index++) {
                    pending.add(workers.submit(() -> json(service.issue(command(ImageStorageGrantCommand.Operation.GET, null, null)))));
                }
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> json(service.issue(command(ImageStorageGrantCommand.Operation.GET, null, null))))
                        .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS));
            } finally { release.countDown(); }
            for (var item : pending) assertThat(item.get(5, TimeUnit.SECONDS)).containsEntry("operation", "GET");
            assertThat(json(service.issue(command(ImageStorageGrantCommand.Operation.GET, null, null)))).containsEntry("operation", "GET");
        }
    }

    @Test
    void 실제_SDK로_조건부_PUT의_길이_체크섬과_헤더를_서명한다() {
        var command = put();
        var result = json(service().issue(command));
        URI uri = URI.create((String) result.get("url"));
        Map<String, String> query = query(uri);
        assertThat(uri.getHost()).isEqualTo("fixture-private-bucket.s3.ap-northeast-2.amazonaws.com");
        assertThat(uri.getPath()).isEqualTo("/" + key);
        assertThat(query.get("X-Amz-Algorithm")).isEqualTo("AWS4-HMAC-SHA256");
        assertThat(query.get("X-Amz-SignedHeaders")).contains("content-length", "content-type", "if-none-match", "x-amz-checksum-sha256");
        assertThat(query.get("X-Amz-Expires")).isEqualTo("120");
        assertThat(result.get("headers")).isEqualTo(Map.of("Content-Type", "image/png", "If-None-Match", "*",
                "x-amz-checksum-sha256", CHECKSUM));
        assertThat(result.get("operation")).isEqualTo("PUT");
        verify(access).requireAllowed(command);
        verifyNoInteractions(client);
    }

    @Test
    void GET은_현재_객체에_대해_짧은_URL을_발급하고_추가헤더가_없다() {
        var result = json(service().issue(command(ImageStorageGrantCommand.Operation.GET, null, null)));
        assertThat(result.get("headers")).isEqualTo(Map.of());
        assertThat(query(URI.create((String) result.get("url")))).doesNotContainKey("versionId");
        assertThat(Instant.parse((String) result.get("expiresAt"))).isBetween(Instant.now().plusSeconds(110), Instant.now().plusSeconds(125));
        verifyNoInteractions(client);
    }

    @Test
    void DELETE는_요청한_버전만_서명한다() {
        var result = json(service().issue(command(ImageStorageGrantCommand.Operation.DELETE_VERSION, null, "v1+with/symbols=")));
        assertThat(query(URI.create((String) result.get("url")))).containsEntry("versionId", "v1+with/symbols=");
        assertThat(result.get("headers")).isEqualTo(Map.of());
        verifyNoInteractions(client);
    }

    @Test
    void 임시_자격증명_만료보다_먼_URL을_발급하지_않는다() {
        Instant expiration = Instant.now().plusSeconds(40);
        AwsCredentials temporary = AwsSessionCredentials.builder().accessKeyId("fixture-access").secretAccessKey("fixture-secret")
                .sessionToken("fixture-session").expirationTime(expiration).build();
        var result = json(service(StaticCredentialsProvider.create(temporary)).issue(command(ImageStorageGrantCommand.Operation.GET, null, null)));
        assertThat(Instant.parse((String) result.get("expiresAt"))).isBefore(expiration);
        assertThat(query(URI.create((String) result.get("url")))).containsEntry("X-Amz-Security-Token", "fixture-session");
    }

    @Test
    void 만료_직전_자격증명과_자격증명_오류는_원문없이_실패한다() {
        AwsCredentials temporary = AwsSessionCredentials.builder().accessKeyId("fixture-access").secretAccessKey("fixture-secret")
                .sessionToken("fixture-session").expirationTime(Instant.now().plusSeconds(8)).build();
        assertUnavailable(() -> json(service(StaticCredentialsProvider.create(temporary)).issue(command(ImageStorageGrantCommand.Operation.GET, null, null))));
        assertUnavailable(() -> service(() -> { throw SdkClientException.create("fixture-secret https://secret"); })
                .issue(command(ImageStorageGrantCommand.Operation.GET, null, null)));
    }

    @Test
    void 버전목록은_정확한_key만_반환하고_삭제마커와_페이지_기준을_유지한다() {
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(ListObjectVersionsResponse.builder()
                .isTruncated(true).nextKeyMarker(key).nextVersionIdMarker("next")
                .versions(ObjectVersion.builder().key(key).versionId("v1").build(),
                        ObjectVersion.builder().key(key + "-other").versionId("v2").build())
                .deleteMarkers(DeleteMarkerEntry.builder().key(key).versionId("marker").build()).build());
        var cursor = new ImageVersionCursor(key, "previous");
        var result = json(service().issue(command(ImageStorageGrantCommand.Operation.LIST_VERSIONS, cursor, null)));
        assertThat(result.get("versions")).isEqualTo(List.of(Map.of("key", key, "versionId", "v1")));
        assertThat(result.get("nextCursor")).isEqualTo(Map.of("keyMarker", key, "versionIdMarker", "next"));
        assertThat(result).doesNotContainKeys("url", "headers", "expiresAt");
        var captor = ArgumentCaptor.forClass(ListObjectVersionsRequest.class);
        verify(client).listObjectVersions(captor.capture());
        assertThat(captor.getValue().prefix()).isEqualTo(key);
        assertThat(captor.getValue().maxKeys()).isEqualTo(100);
        assertThat(captor.getValue().keyMarker()).isEqualTo(key);
        assertThat(captor.getValue().versionIdMarker()).isEqualTo("previous");
    }

    @Test
    void 마지막_페이지는_명시적으로_null_cursor를_반환한다() {
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(ListObjectVersionsResponse.builder().isTruncated(false).build());
        var result = json(service().issue(command(ImageStorageGrantCommand.Operation.LIST_VERSIONS, null, null)));
        assertThat(result).containsKey("nextCursor");
        assertThat(result.get("nextCursor")).isNull();
    }

    @Test
    void 잘못된_다음페이지와_S3오류는_빈성공으로_바꾸지_않는다() {
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(ListObjectVersionsResponse.builder()
                .isTruncated(true).nextKeyMarker(key).build()).thenThrow(SdkClientException.create("fixture-secret"));
        assertUnavailable(() -> json(service().issue(command(ImageStorageGrantCommand.Operation.LIST_VERSIONS, null, null))));
        assertUnavailable(() -> json(service().issue(command(ImageStorageGrantCommand.Operation.LIST_VERSIONS, null, null))));
    }

    @Test
    void 접근거부는_서명과_저장소조회_전에_적용된다() {
        var credentials = mock(AwsCredentialsProvider.class);
        doThrow(new BusinessException(ErrorCode.NOT_FOUND)).when(access).requireAllowed(any());
        assertThatThrownBy(() -> json(service(credentials).issue(put()))).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        verifyNoInteractions(credentials, client);
    }

    @Test
    void 잘못된_key_해시_체크섬_추가작업필드는_발급하지_않는다() {
        List<ImageStorageGrantCommand> invalid = List.of(
                new ImageStorageGrantCommand(ImageStorageContract.VERSION, ImageStorageGrantCommand.Operation.GET, "chat-attachments/../other", null, null, null, null, null, null, null),
                new ImageStorageGrantCommand(ImageStorageContract.VERSION, ImageStorageGrantCommand.Operation.PUT, key, "image/png", 3L, HASH, "mismatch", "*", null, null),
                new ImageStorageGrantCommand(ImageStorageContract.VERSION, ImageStorageGrantCommand.Operation.PUT, key, "image/png", 3L, HASH, CHECKSUM, null, null, null),
                new ImageStorageGrantCommand(ImageStorageContract.VERSION, ImageStorageGrantCommand.Operation.GET, key, "image/png", null, null, null, null, null, null),
                command(ImageStorageGrantCommand.Operation.DELETE_VERSION, null, ""),
                command(ImageStorageGrantCommand.Operation.LIST_VERSIONS, new ImageVersionCursor("other", "v"), null));
        for (var command : invalid) {
            assertThatThrownBy(() -> json(service().issue(command))).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_INPUT));
        }
        verifyNoInteractions(access, client);
    }

    private ImageStorageGrantCommand put() {
        return new ImageStorageGrantCommand(ImageStorageContract.VERSION, ImageStorageGrantCommand.Operation.PUT,
                key, "image/png", 3L, HASH, CHECKSUM, "*", null, null);
    }

    private ImageStorageGrantCommand command(ImageStorageGrantCommand.Operation operation, ImageVersionCursor cursor, String version) {
        return new ImageStorageGrantCommand(ImageStorageContract.VERSION, operation, key, null, null, null, null, null, cursor, version);
    }

    private void assertUnavailable(ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
            assertThat(e.getMessage()).doesNotContain("secret", "https:");
            assertThat(e.getCause()).isNull();
        });
    }

    private static Map<String, Object> json(ImageStorageGrant grant) {
        return JsonMapper.builder().build().convertValue(grant,
                new TypeReference<Map<String, Object>>() { });
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> query = new HashMap<>();
        for (String part : uri.getRawQuery().split("&")) {
            String[] pair = part.split("=", 2);
            query.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return query;
    }
}
