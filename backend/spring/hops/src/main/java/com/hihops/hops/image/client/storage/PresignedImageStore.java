package com.hihops.hops.image.client.storage;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.hihops.hops.image.config.PresignedStorageProperties;
import com.hihops.hops.image.domain.ImageLimits;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.dto.ImageStorageContract;
import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.service.port.ImageObjectStore;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** AWS 자격 증명 없이 신뢰된 발급 API와 단기 URL로만 객체에 접근한다. URL은 저장·반환하지 않는다. */
public final class PresignedImageStore implements ImageObjectStore, AutoCloseable {
    private static final int MAX_ISSUER_BYTES = 64 * 1024;
    private final PresignedStorageProperties properties;
    private final JsonMapper mapper;
    private final Clock clock;
    private final PresignedHttpTransport http;

    public PresignedImageStore(PresignedStorageProperties properties, JsonMapper mapper) {
        this(properties, mapper, Clock.systemUTC());
    }

    PresignedImageStore(PresignedStorageProperties properties, JsonMapper mapper, Clock clock) {
        this.properties = Objects.requireNonNull(properties);
        this.mapper = Objects.requireNonNull(mapper);
        this.clock = Objects.requireNonNull(clock);
        validateConfiguration();
        http = new PresignedHttpTransport(properties.connectTimeout());
    }

    private void validateConfiguration() {
        try {
            validateAddress(properties.issuerUrl());
            if (properties.issuerUrl().getRawQuery() != null || properties.token() == null
                    || !properties.token().matches("[\\x21-\\x7e]{1,4096}")
                    || properties.allowedOrigins() == null || properties.allowedOrigins().isEmpty()) {
                throw new IllegalArgumentException();
            }
            for (URI origin : properties.allowedOrigins()) {
                validateAddress(origin);
                if (origin.getRawQuery() != null || !List.of("", "/").contains(origin.getRawPath())) {
                    throw new IllegalArgumentException();
                }
                if (sameOrigin(origin, properties.issuerUrl())) throw new IllegalArgumentException();
            }
            for (var timeout : List.of(properties.connectTimeout(), properties.requestTimeout())) {
                if (timeout.isNegative() || timeout.isZero() || timeout.toMillis() < 1
                        || timeout.compareTo(Duration.ofSeconds(60)) > 0) {
                    throw new IllegalArgumentException();
                }
            }
        } catch (RuntimeException exception) {
            // 설정 URI/token을 오류 메시지에 포함하지 않는다.
            throw new IllegalArgumentException("Presigned 발급 주소·인증·허용 origin·시간 제한 설정이 필요합니다");
        }
    }

    @Override
    public SaveResult putOrVerify(UUID id, byte[] png) {
        Objects.requireNonNull(png);
        if (png.length == 0 || png.length > ImageLimits.MAX_OUTPUT_BYTES) {
            throw new IllegalArgumentException("이미지 파일 크기가 허용 범위를 벗어났습니다");
        }
        byte[] expected = png.clone();
        var request = request("PUT", id);
        byte[] hash = sha256(expected);
        request.put("contentType", "image/png");
        request.put("contentLength", expected.length);
        request.put("contentSha256", HexFormat.of().formatHex(hash));
        request.put("checksumSha256", Base64.getEncoder().encodeToString(hash));
        request.put("ifNoneMatch", "*");
        var grant = issue(request);
        Map<String, String> headers = Map.of("content-type", "image/png", "if-none-match", "*",
                "x-amz-checksum-sha256", Base64.getEncoder().encodeToString(hash));
        // 잘못된 발급 응답은 객체 전송 전에 거부한다.
        var upload = signedRequest(grant, "PUT", key(id), headers, HttpRequest.BodyPublishers.ofByteArray(expected));
        int status;
        try {
            status = http.send(upload, MAX_ISSUER_BYTES).statusCode();
        } catch (ImageStorageException exception) {
            // 쓰기 응답 유실·오류여도 같은 객체를 다시 읽어야 저장 여부를 판단할 수 있다.
            return verifyExisting(id, expected);
        }
        if (status != 200 && status != 409 && status != 412 && status != 429 && status < 500) {
            throw new ImageStorageException();
        }
        return verifyExisting(id, expected);
    }

    private SaveResult verifyExisting(UUID id, byte[] expected) {
        try {
            return Arrays.equals(expected, get(id)) ? SaveResult.STORED : SaveResult.CONFLICT;
        } catch (ImageStorageException exception) {
            return SaveResult.UNKNOWN;
        }
    }

    @Override
    public byte[] get(UUID id) {
        var grant = issue(request("GET", id));
        var response = http.send(signedRequest(grant, "GET", key(id), Map.of(),
                HttpRequest.BodyPublishers.noBody()), ImageLimits.MAX_OUTPUT_BYTES);
        if (response.statusCode() != 200) throw new ImageStorageException();
        long length;
        try {
            length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
        } catch (NumberFormatException exception) {
            throw new ImageStorageException();
        }
        if (length <= 0 || length != response.body().length || length > ImageLimits.MAX_OUTPUT_BYTES) {
            throw new ImageStorageException();
        }
        return response.body();
    }

    @Override
    public VersionPage deleteVersionPage(UUID id, ImageVersionCursor cursor) {
        var request = request("LIST_VERSIONS", id);
        if (cursor != null) request.put("cursor", cursor);
        var page = issue(request);
        var versions = page.path("versions");
        if (!versions.isArray() || versions.size() > 100) throw new ImageStorageException();
        var nextNode = page.path("nextCursor");
        ImageVersionCursor next = null;
        if (!page.has("nextCursor")) throw new ImageStorageException();
        if (!nextNode.isNull()) {
            String marker = requiredText(nextNode, "keyMarker");
            if (!marker.startsWith(key(id))) throw new ImageStorageException();
            next = new ImageVersionCursor(marker, requiredText(nextNode, "versionIdMarker"));
            if (next.equals(cursor)) throw new ImageStorageException();
        }
        // 페이지 전체를 검사한 뒤 삭제한다. 다른 객체와 삭제 마커는 발급 계약에서 제외한다.
        List<String> ids = new ArrayList<>();
        for (var version : versions) {
            if (!key(id).equals(requiredText(version, "key"))) throw new ImageStorageException();
            if (version.has("isDeleteMarker") && !version.path("isDeleteMarker").isBoolean()) throw new ImageStorageException();
            if (version.path("isDeleteMarker").asBoolean(false)) throw new ImageStorageException();
            String versionId = requiredText(version, "versionId");
            if (ids.contains(versionId)) throw new ImageStorageException();
            ids.add(versionId);
        }
        int deleted = 0;
        for (String versionId : ids) {
            if (next != null && key(id).equals(next.keyMarker()) && versionId.equals(next.versionIdMarker())) continue;
            var deletion = request("DELETE_VERSION", id);
            deletion.put("versionId", versionId);
            var grant = issue(deletion);
            // 실제 삭제할 versionId도 서명 URL과 일치해야 한다.
            URI url = grantUri(grant, key(id));
            if (!versionId.equals(queryValue(url, "versionId"))) throw new ImageStorageException();
            int status = http.send(signedRequest(grant, "DELETE", key(id), Map.of(),
                    HttpRequest.BodyPublishers.noBody()), MAX_ISSUER_BYTES).statusCode();
            if (status != 204) throw new ImageStorageException();
            deleted++;
        }
        return new VersionPage(deleted, next);
    }

    private Map<String, Object> request(String operation, UUID id) {
        Map<String, Object> request = new HashMap<>();
        request.put("contractVersion", ImageStorageContract.VERSION);
        request.put("operation", operation);
        request.put("objectKey", key(id));
        return request;
    }

    private JsonNode issue(Map<String, Object> payload) {
        try {
            var request = HttpRequest.newBuilder(properties.issuerUrl()).timeout(properties.requestTimeout())
                    .header("Authorization", "Bearer " + properties.token()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(payload))).build();
            var response = http.send(request, MAX_ISSUER_BYTES);
            if (response.statusCode() != 200) throw new ImageStorageException();
            JsonNode result = mapper.readTree(response.body());
            if (result == null || !ImageStorageContract.VERSION.equals(requiredText(result, "contractVersion"))
                    || !payload.get("operation").equals(requiredText(result, "operation"))
                    || !payload.get("objectKey").equals(requiredText(result, "objectKey"))) {
                throw new ImageStorageException();
            }
            return result;
        } catch (RuntimeException exception) {
            // JSON 파서·HTTP 라이브러리의 원문 예외에도 서명 URL이 포함될 수 있다.
            throw new ImageStorageException();
        }
    }

    private HttpRequest signedRequest(JsonNode grant, String method, String objectKey, Map<String, String> expected,
            HttpRequest.BodyPublisher body) {
        try {
            URI uri = grantUri(grant, objectKey);
            Instant expires = Instant.parse(requiredText(grant, "expiresAt"));
            if (!expires.isAfter(clock.instant().plusSeconds(5)) || expires.isAfter(clock.instant().plusSeconds(900))) {
                throw new ImageStorageException();
            }
            JsonNode headers = grant.path("headers");
            if (!headers.isObject()) throw new ImageStorageException();
            Map<String, String> normalized = new HashMap<>();
            for (String name : headers.propertyNames()) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (!headers.path(name).isString() || normalized.put(lower, headers.path(name).asString()) != null) {
                    throw new ImageStorageException();
                }
            }
            // 발급 API의 Authorization/Cookie/Host 등을 객체 저장소로 전달하지 않는다.
            if (!normalized.equals(expected)) throw new ImageStorageException();
            var builder = HttpRequest.newBuilder(uri).timeout(properties.requestTimeout());
            normalized.forEach(builder::header);
            return builder.method(method, body).build();
        } catch (RuntimeException exception) {
            throw new ImageStorageException();
        }
    }

    private URI grantUri(JsonNode grant, String objectKey) {
        try {
            String raw = requiredText(grant, "url");
            if (raw.length() > 16384) throw new ImageStorageException();
            URI uri = URI.create(raw);
            validateAddress(uri);
            if (properties.allowedOrigins().stream().noneMatch(origin -> sameOrigin(origin, uri))
                    || !("/" + objectKey).equals(uri.getRawPath()) || uri.getRawQuery() == null) {
                throw new ImageStorageException();
            }
            return uri;
        } catch (RuntimeException exception) {
            throw new ImageStorageException();
        }
    }

    private void validateAddress(URI uri) {
        if (uri == null || !uri.isAbsolute() || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException();
        }
        if ("https".equalsIgnoreCase(uri.getScheme())) return;
        boolean loopback = List.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost());
        if (!properties.allowLocalHttp() || !loopback || !"http".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException();
        }
    }

    private static boolean sameOrigin(URI first, URI second) {
        return first.getScheme().equalsIgnoreCase(second.getScheme()) && first.getHost().equalsIgnoreCase(second.getHost())
                && port(first) == port(second);
    }

    private static int port(URI uri) {
        return uri.getPort() == -1 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
    }

    private static String requiredText(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isString() || value.asString().isBlank() || value.asString().length() > 16384) {
            throw new ImageStorageException();
        }
        return value.asString();
    }

    private static String queryValue(URI uri, String name) {
        String found = null;
        for (String entry : uri.getRawQuery().split("&")) {
            String[] pair = entry.split("=", 2);
            if (URLDecoder.decode(pair[0], StandardCharsets.UTF_8).equals(name)) {
                if (found != null || pair.length != 2) throw new ImageStorageException();
                found = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            }
        }
        return found;
    }

    private static String key(UUID id) { return "chat-attachments/" + Objects.requireNonNull(id); }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다");
        }
    }

    @Override
    public void close() { http.close(); }
}
