package com.hihops.hops.image.client.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.hihops.hops.image.config.PresignedStorageProperties;
import com.hihops.hops.image.domain.ImageLimits;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.dto.ImageStorageContract;
import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.service.port.ImageObjectStore;
import com.sun.net.httpserver.HttpHandler;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PresignedImageStoreTest {
    private static final Instant NOW = Instant.parse("2026-11-22T00:00:00Z");
    private static final byte[] PNG = {1, 2, 3};
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final UUID id = UUID.randomUUID();
    private final List<JsonNode> issued = new CopyOnWriteArrayList<>();
    private final List<String> objectCalls = new CopyOnWriteArrayList<>();
    private final List<String> deleted = new CopyOnWriteArrayList<>();
    private HttpServer issuer;
    private HttpServer objects;
    private PresignedImageStore store;
    private byte[] stored;
    private int putStatus = 200;
    private int getStatus = 200;
    private int issuerStatus = 200;
    private boolean redirect;
    private boolean chunked;
    private boolean slowBody;
    private byte[] rawIssuerBody;
    private Consumer<Map<String, Object>> mutate = grant -> { };
    private List<Map<String, Object>> versions = List.of();
    private ImageVersionCursor next;

    @BeforeEach
    void start() throws IOException {
        objects = server(this::object);
        issuer = server(this::issue);
        store = build(Duration.ofSeconds(2));
    }

    @AfterEach
    void stop() {
        objects.stop(0);
        issuer.stop(0);
        store.close();
    }

    private PresignedImageStore build(Duration timeout) {
        return new PresignedImageStore(new PresignedStorageProperties(uri(issuer), "fixture-issuer-token",
                Set.of(uri(objects)), true, Duration.ofSeconds(1), timeout), mapper,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void PUT_권한거부는_GET으로_우회하지_않는다() {
        putStatus = 403;
        stored = PNG;
        assertSafeFailure(() -> store.putOrVerify(id, PNG));
        assertThat(objectCalls).containsExactly("PUT");
        assertThat(issued).hasSize(1);
    }

    @Test
    void 발급_응답의_잘못된_JSON과_크기_초과는_객체에_접속하지_않는다() {
        rawIssuerBody = "{\"url\":\"secret-signature".getBytes(StandardCharsets.UTF_8);
        assertSafeFailure(() -> store.get(id));
        rawIssuerBody = new byte[64 * 1024 + 1];
        assertSafeFailure(() -> store.get(id));
        assertThat(objectCalls).isEmpty();
    }

    @Test
    void 조건부_업로드와_바이트_재조회를_거쳐_완료하고_인증은_발급_API에만_보낸다() {
        assertThat(store.putOrVerify(id, PNG)).isEqualTo(ImageObjectStore.SaveResult.STORED);
        assertThat(issued).extracting(node -> node.path("operation").asString()).containsExactly("PUT", "GET");
        JsonNode upload = issued.getFirst();
        assertThat(upload.path("objectKey").asString()).isEqualTo(key());
        assertThat(upload.path("contentLength").asInt()).isEqualTo(3);
        assertThat(upload.path("ifNoneMatch").asString()).isEqualTo("*");
        assertThat(upload.path("contentSha256").asString()).hasSize(64);
        assertThat(objectCalls).containsExactly("PUT", "GET");
        assertThat(store.get(id)).isEqualTo(PNG);
    }

    @Test
    void 재전송은_덮어쓰지_않으며_기존_바이트가_다르면_충돌한다() {
        stored = PNG.clone();
        putStatus = 412;
        assertThat(store.putOrVerify(id, PNG)).isEqualTo(ImageObjectStore.SaveResult.STORED);
        assertThat(store.putOrVerify(id, new byte[]{4})).isEqualTo(ImageObjectStore.SaveResult.CONFLICT);
        assertThat(stored).isEqualTo(PNG);
    }

    @Test
    void 쓰기_응답_유실도_재조회하고_조회_실패는_미확인이다() {
        putStatus = 503;
        stored = PNG.clone();
        assertThat(store.putOrVerify(id, PNG)).isEqualTo(ImageObjectStore.SaveResult.STORED);
        getStatus = 403;
        assertThat(store.putOrVerify(id, PNG)).isEqualTo(ImageObjectStore.SaveResult.UNKNOWN);
    }

    @Test
    void 업로드_성공응답만으로_저장을_확정하지_않는다() {
        getStatus = 404;
        assertThat(store.putOrVerify(id, PNG)).isEqualTo(ImageObjectStore.SaveResult.UNKNOWN);
    }

    @Test
    void 만료_URL과_다른_첨부_다른_origin_및_인증헤더는_접속_전에_거부한다() {
        List<Consumer<Map<String, Object>>> invalid = List.of(
                grant -> grant.put("expiresAt", NOW.toString()),
                grant -> grant.put("expiresAt", NOW.plusSeconds(901).toString()),
                grant -> grant.put("url", uri(objects) + "/chat-attachments/other?signature=secret"),
                grant -> grant.put("url", uri(issuer) + "/" + key() + "?signature=secret"),
                grant -> grant.put("url", "http://169.254.169.254/" + key() + "?signature=secret"),
                grant -> grant.put("url", uri(objects) + "/" + key() + "?signature=secret#fragment"),
                grant -> grant.put("headers", Map.of("Authorization", "secret")),
                grant -> grant.put("objectKey", "chat-attachments/other"),
                grant -> grant.put("operation", "PUT"));
        for (var invalidGrant : invalid) {
            mutate = invalidGrant;
            assertSafeFailure(() -> store.get(id));
        }
        assertThat(objectCalls).isEmpty();
    }

    @Test
    void PUT의_조건부저장_체크섬_헤더가_빠지면_이미지를_전송하지_않는다() {
        mutate = grant -> grant.put("headers", Map.of("Content-Type", "image/png"));
        assertSafeFailure(() -> store.putOrVerify(id, PNG));
        assertThat(objectCalls).isEmpty();
    }

    @Test
    void 리다이렉트와_발급_API_오류는_따라가지_않고_비밀값을_노출하지_않는다() {
        redirect = true;
        assertSafeFailure(() -> store.get(id));
        assertThat(objectCalls).containsExactly("GET");
        assertThat(issued).hasSize(1);
        issuerStatus = 403;
        assertSafeFailure(() -> store.get(id));
        assertThat(objectCalls).hasSize(1);
    }

    @Test
    void 빈_객체와_크기_초과_및_길이_없는_객체는_거부한다() {
        stored = new byte[0];
        assertSafeFailure(() -> store.get(id));
        stored = new byte[ImageLimits.MAX_OUTPUT_BYTES + 1];
        chunked = true;
        assertSafeFailure(() -> store.get(id));
        stored = PNG;
        assertSafeFailure(() -> store.get(id));
    }

    @Test
    void 응답_헤더_뒤_느린_본문도_시간_제한으로_중단한다() {
        store.close();
        store = build(Duration.ofMillis(150));
        slowBody = true;
        stored = PNG;
        long started = System.nanoTime();
        assertSafeFailure(() -> store.get(id));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void 버전_정리는_정확한_객체와_버전만_삭제하고_페이지_기준은_보존한다() {
        versions = List.of(version("old"), version("next"));
        next = new ImageVersionCursor(key(), "next");
        var first = store.deleteVersionPage(id, null);
        assertThat(first.deletedVersions()).isEqualTo(1);
        assertThat(first.next()).isEqualTo(next);
        assertThat(deleted).containsExactly("old");
        versions = List.of(version("null"));
        next = null;
        var second = store.deleteVersionPage(id, first.next());
        assertThat(second.deletedVersions()).isEqualTo(1);
        assertThat(second.next()).isNull();
        assertThat(deleted).containsExactly("old", "null");
        assertThat(issued.get(2).path("cursor").path("versionIdMarker").asString()).isEqualTo("next");
    }

    @Test
    void 잘못된_페이지_삭제마커_다른_버전URL과_삭제실패는_완료로_처리하지_않는다() {
        versions = List.of(version("good"), Map.of("key", key() + "-other", "versionId", "bad"));
        assertSafeFailure(() -> store.deleteVersionPage(id, null));
        assertThat(deleted).isEmpty();
        versions = List.of(Map.of("key", key(), "versionId", "marker", "isDeleteMarker", true));
        assertSafeFailure(() -> store.deleteVersionPage(id, null));
        versions = List.of(version("good"));
        mutate = grant -> {
            if ("DELETE_VERSION".equals(grant.get("operation"))) {
                grant.put("url", uri(objects) + "/" + key() + "?versionId=other&signature=secret");
            }
        };
        assertSafeFailure(() -> store.deleteVersionPage(id, null));
        assertThat(deleted).isEmpty();
        mutate = grant -> { };
        getStatus = 403;
        assertSafeFailure(() -> store.deleteVersionPage(id, null));
        assertThat(deleted).containsExactly("good");
    }

    @Test
    void 잘못된_설정과_빈_입력은_외부_호출없이_거부한다() {
        assertThatThrownBy(() -> new PresignedImageStore(new PresignedStorageProperties(uri(issuer), "secret",
                Set.of(uri(objects)), false, Duration.ofSeconds(1), Duration.ofSeconds(1)), mapper))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("secret");
        assertThatThrownBy(() -> store.putOrVerify(id, new byte[0])).isInstanceOf(IllegalArgumentException.class);
        assertThat(issued).isEmpty();
    }

    private void assertSafeFailure(ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOf(ImageStorageException.class)
                .hasMessage("이미지 저장소 요청을 완료할 수 없습니다").hasNoCause();
    }

    private Map<String, Object> version(String version) { return Map.of("key", key(), "versionId", version); }

    private void issue(HttpExchange exchange) throws IOException {
        assertThat(exchange.getRequestMethod()).isEqualTo("POST");
        assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer fixture-issuer-token");
        JsonNode request = mapper.readTree(exchange.getRequestBody().readAllBytes());
        issued.add(request);
        if (rawIssuerBody != null) {
            respond(exchange, issuerStatus, rawIssuerBody);
            return;
        }
        String operation = request.path("operation").asString();
        Map<String, Object> result = new HashMap<>();
        result.put("contractVersion", ImageStorageContract.VERSION);
        result.put("operation", operation);
        result.put("objectKey", request.path("objectKey").asString());
        if (operation.equals("LIST_VERSIONS")) {
            result.put("versions", versions);
            result.put("nextCursor", next);
        } else {
            String query = "signature=fixture-secret";
            if (operation.equals("DELETE_VERSION")) {
                query += "&versionId=" + URLEncoder.encode(request.path("versionId").asString(), StandardCharsets.UTF_8);
            }
            result.put("url", uri(objects) + "/" + key() + "?" + query);
            result.put("expiresAt", NOW.plusSeconds(120).toString());
            result.put("headers", operation.equals("PUT") ? Map.of("Content-Type", "image/png", "If-None-Match", "*",
                    "x-amz-checksum-sha256", request.path("checksumSha256").asString()) : Map.of());
        }
        mutate.accept(result);
        respond(exchange, issuerStatus, mapper.writeValueAsBytes(result));
    }

    private void object(HttpExchange exchange) throws IOException {
        assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isNull();
        assertThat(exchange.getRequestHeaders().getFirst("Cookie")).isNull();
        String method = exchange.getRequestMethod();
        objectCalls.add(method);
        try {
            if (redirect) {
                exchange.getResponseHeaders().set("Location", uri(issuer) + "/leak?secret=fixture");
                respond(exchange, 307, PNG);
            } else if (method.equals("PUT")) {
                assertThat(exchange.getRequestHeaders().getFirst("If-None-Match")).isEqualTo("*");
                assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("image/png");
                byte[] bytes = exchange.getRequestBody().readAllBytes();
                assertThat(exchange.getRequestHeaders().getFirst("x-amz-checksum-sha256")).isNotBlank();
                if (putStatus == 200) stored = bytes;
                respond(exchange, putStatus, new byte[0]);
            } else if (method.equals("DELETE")) {
                String raw = exchange.getRequestURI().getRawQuery();
                deleted.add(raw.substring(raw.indexOf("versionId=") + 10));
                respond(exchange, getStatus == 200 ? 204 : getStatus, new byte[0]);
            } else if (slowBody) {
                exchange.sendResponseHeaders(200, stored.length);
                exchange.getResponseBody().write(stored, 0, 1);
                exchange.getResponseBody().flush();
                try { Thread.sleep(700); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                exchange.getResponseBody().write(stored, 1, stored.length - 1);
            } else if (chunked) {
                exchange.sendResponseHeaders(getStatus, 0);
                exchange.getResponseBody().write(stored);
            } else {
                respond(exchange, getStatus, stored == null ? new byte[0] : stored);
            }
        } catch (IOException expectedDisconnect) {
            // 크기/시간 제한 검사가 본문 수신을 취소할 수 있다.
        } finally { exchange.close(); }
    }

    private static HttpServer server(HttpHandler handler) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static URI uri(HttpServer server) { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
    private String key() { return "chat-attachments/" + id; }
}
