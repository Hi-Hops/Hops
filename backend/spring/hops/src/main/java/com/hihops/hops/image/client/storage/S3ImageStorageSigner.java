package com.hihops.hops.image.client.storage;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.config.ImageStorageIssuerProperties;
import com.hihops.hops.image.domain.ImageStorageException;
import com.hihops.hops.image.dto.ImageStorageContract;
import com.hihops.hops.image.dto.ImageStorageGrant;
import com.hihops.hops.image.dto.ImageStorageGrantCommand;
import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.service.port.ImageStorageSigner;

import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.DeleteObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

/** AWS 서명·자격 증명 snapshot·목록 조회만 담당한다. SDK 예외는 공통 오류로 감춘다. */
@Component
@ConditionalOnProperty(prefix = "hops.image-attachments.issuer", name = "enabled", havingValue = "true")
public class S3ImageStorageSigner implements ImageStorageSigner {
    private final S3Presigner presigner;
    private final S3Client client;
    private final AwsCredentialsProvider credentials;
    private final ImageStorageIssuerProperties properties;
    private final Clock clock;

    public S3ImageStorageSigner(@Qualifier("imageIssuerPresigner") S3Presigner presigner,
            @Qualifier("imageIssuerS3Client") S3Client client,
            @Qualifier("imageIssuerCredentials") AwsCredentialsProvider credentials,
            ImageStorageIssuerProperties properties, Clock clock) {
        this.presigner = presigner;
        this.client = client;
        this.credentials = credentials;
        this.properties = properties;
        properties.validate();
        this.clock = clock;
    }

    public ImageStorageGrant issue(ImageStorageGrantCommand command) {
        try {
            if (command.operation() == ImageStorageGrantCommand.Operation.LIST_VERSIONS) return listVersions(command);
            AwsCredentials resolved = credentials.resolveCredentials();
            Duration ttl = properties.ttl();
            if (resolved.expirationTime().isPresent()) {
                Duration remaining = Duration.between(clock.instant(), resolved.expirationTime().orElseThrow().minusSeconds(5));
                if (remaining.compareTo(ttl) < 0) ttl = remaining;
            }
            if (ttl.compareTo(Duration.ofSeconds(10)) < 0) throw new IllegalStateException();
            // TTL 판정과 실제 서명에 동일한 자격 증명 snapshot을 사용한다.
            var override = AwsRequestOverrideConfiguration.builder()
                    .credentialsProvider(StaticCredentialsProvider.create(resolved)).build();
            PresignedRequest signed;
            Map<String, String> headers;
            switch (command.operation()) {
                case PUT -> {
                    var request = PutObjectRequest.builder().bucket(properties.bucket()).key(command.objectKey())
                            .contentType("image/png").contentLength(command.contentLength()).ifNoneMatch("*")
                            .checksumSHA256(command.checksumSha256()).overrideConfiguration(override).build();
                    signed = presigner.presignPutObject(PutObjectPresignRequest.builder().signatureDuration(ttl)
                            .putObjectRequest(request).build());
                    headers = Map.of("Content-Type", "image/png", "If-None-Match", "*",
                            "x-amz-checksum-sha256", command.checksumSha256());
                }
                case GET -> {
                    var request = GetObjectRequest.builder().bucket(properties.bucket()).key(command.objectKey())
                            .overrideConfiguration(override).build();
                    signed = presigner.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(ttl)
                            .getObjectRequest(request).build());
                    headers = Map.of();
                }
                case DELETE_VERSION -> {
                    var request = DeleteObjectRequest.builder().bucket(properties.bucket()).key(command.objectKey())
                            .versionId(command.versionId()).overrideConfiguration(override).build();
                    signed = presigner.presignDeleteObject(DeleteObjectPresignRequest.builder().signatureDuration(ttl)
                            .deleteObjectRequest(request).build());
                    headers = Map.of();
                }
                default -> throw new IllegalStateException();
            }
            return new ImageStorageGrant.Signed(ImageStorageContract.VERSION, command.operation().name(),
                    command.objectKey(), signed.url().toExternalForm(), signed.expiration().toString(), headers);
        } catch (RuntimeException exception) {
            // SDK·자격 증명·외부 URL 오류는 원문이나 원인 예외를 남기지 않는다.
            throw new ImageStorageException();
        }
    }

    private ImageStorageGrant listVersions(ImageStorageGrantCommand command) {
        var builder = ListObjectVersionsRequest.builder().bucket(properties.bucket()).prefix(command.objectKey()).maxKeys(100);
        if (command.cursor() != null) builder.keyMarker(command.cursor().keyMarker()).versionIdMarker(command.cursor().versionIdMarker());
        var page = client.listObjectVersions(builder.build());
        if (page.versions().size() + page.deleteMarkers().size() > 100) throw new IllegalStateException();
        var versions = page.versions().stream().filter(item -> command.objectKey().equals(item.key()))
                .map(item -> {
                    if (item.versionId() == null || item.versionId().isBlank() || item.versionId().length() > 1024) {
                        throw new IllegalStateException();
                    }
                    return new ImageStorageGrant.ObjectVersion(item.key(), item.versionId());
                }).toList();
        ImageVersionCursor next = null;
        if (Boolean.TRUE.equals(page.isTruncated())) {
            if (page.nextKeyMarker() == null || !page.nextKeyMarker().startsWith(command.objectKey())
                    || page.nextVersionIdMarker() == null || page.nextVersionIdMarker().isBlank()) throw new IllegalStateException();
            next = new ImageVersionCursor(page.nextKeyMarker(), page.nextVersionIdMarker());
            if (next.equals(command.cursor())) throw new IllegalStateException();
        }
        return new ImageStorageGrant.Versions(ImageStorageContract.VERSION, command.operation().name(),
                command.objectKey(), versions, next);
    }

}
