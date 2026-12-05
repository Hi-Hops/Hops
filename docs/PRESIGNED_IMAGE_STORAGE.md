# Presigned 이미지 저장 연결

상태: 기능 브랜치의 발급 API 규격과 Spring 소비 어댑터·내부 발급 API 구현 설명. 기능과 발급 API는 각각 기본 비활성이다. 실행 환경별 실제 저장·가림·권한과 서비스 연동은 해당 환경에서 검증한다.

## 실행 구조와 설정

Spring은 업로드 소유권·형식·크기를 확인하고 로컬 OCR 가림을 완료한 이미지에만 업로드 URL을 요청한다. 처리된 바이트를 Spring이 S3에 전송하고 GET URL로 재조회해 같은 바이트인지 확인한 뒤에만 기존 READY 상태로 확정한다. 문의자·담당자·AI의 이미지는 기존 Spring 권한 API로 전달하며 Presigned URL은 클라이언트·모델·DB·로그에 제공하지 않는다.

| 모드 | 인증과 실행 |
|---|---|
| `sdk` (기존 기본값) | Spring의 AWS SDK·IAM 자격 증명·버킷 설정 사용 |
| `presigned` | Spring은 발급 API 전용 Bearer 토큰 사용. AWS SDK 클라이언트를 만들지 않으며 AWS 키·버킷 설정 불필요 |

발급 서비스는 자체 AWS 역할/자격 증명으로 지정 버킷만 처리한다. 서비스 호출자를 인증하고 objectKey·작업·체크섬·크기·페이지를 검증한다. Spring이 보내는 문의자 JWT·원 이미지·OCR 문구는 없다. 기존 Spring에서 아래 내부 발급 API를 실행할 수 있다. URL 하나를 고정 설정하는 방식은 지원하지 않는다.

서버 전용 `backend/spring/hops/.env`에 다음을 설정한다. 주소·토큰은 예시이며 실제 값은 개인 설정에만 둔다.

```dotenv
HOPS_IMAGEATTACHMENTS_ENABLED=true
HOPS_IMAGEATTACHMENTS_MESSAGELINKENABLED=true
HOPS_IMAGEATTACHMENTS_STORAGEMODE=presigned
HOPS_IMAGEATTACHMENTS_PRESIGNED_ISSUERURL=https://issuer.example.com/image-storage/grants
HOPS_IMAGEATTACHMENTS_PRESIGNED_TOKEN=replace-with-service-token
HOPS_IMAGEATTACHMENTS_PRESIGNED_ALLOWEDORIGINS=https://your-bucket.s3.ap-northeast-2.amazonaws.com
HOPS_IMAGEATTACHMENTS_PRESIGNED_CONNECTTIMEOUT=3s
HOPS_IMAGEATTACHMENTS_PRESIGNED_REQUESTTIMEOUT=15s
HOPS_IMAGEATTACHMENTS_PRESIGNED_ALLOWLOCALHTTP=false
```

프론트·AI 플래그, Tesseract, 서비스 인증과 모델 설정은 [Spring 실행 안내](../backend/spring/hops/README.md)와 [AI 실행 안내](../ai/README.md)를 따른다. Presigned 저장 방식 전환 자체에는 새 migration이 필요하지 않다. 이미지 원장·문의 연결·공개 의사·주기 정리·현재 출처 검증의 최종 스키마는 V29~V32로 통합했다. 통합 전 이미지 SQL을 적용한 로컬 DB는 보존하고 별도 새 DB에서 실행한다. 자세한 호환 경계는 [Spring 로컬 migration](../backend/spring/hops/README.md#로컬-이미지-db-migration)을 따른다. 첨부 객체는 같은 버킷의 동일한 `chat-attachments/{UUID}` 키로 발급해야 한다. 다른 버킷으로 전환할 경우 기존 이미지가 자동 이동하지 않는다.

## Spring 내부 발급 API

`POST /internal/v2/image-storage/grants`를 제공한다. 사용자 공개 API가 아니며 일반 JWT·쿠키·기존 AI 서비스 토큰은 거부한다. 전용 Bearer 토큰만 허용하고 기존 AI 내부 경로에는 이 토큰을 사용할 수 없다. 응답은 `Cache-Control: no-store`이며 공개 OpenAPI에서 숨긴다.

발급 인스턴스의 서버 전용 설정:

```dotenv
HOPS_IMAGEATTACHMENTS_ISSUER_ENABLED=true
HOPS_IMAGEATTACHMENTS_ISSUER_BUCKET=your-bucket
HOPS_IMAGEATTACHMENTS_ISSUER_TOKEN=<32-byte-or-longer-base64url-random-token>
HOPS_IMAGEATTACHMENTS_ISSUER_TTL=2m
HOPS_IMAGEATTACHMENTS_ISSUER_APITIMEOUT=10s
AWS_REGION=ap-northeast-2
```

토큰 예시는 실행 가능한 비밀값이 아니다. 발급 토큰은 AI_SERVICE_TOKEN·SPRING_SERVICE_TOKEN과 다르게 설정하고 소비 쪽 PRESIGNED_TOKEN에는 같은 발급 토큰을 넣는다. 불완전한 설정·약한 토큰·토큰 재사용은 기동 실패다. 발급 기능을 켜지 않으면 AWS 발급 클라이언트를 생성하지 않는다.

현재 발급 구현은 virtual-hosted-style HTTPS를 위해 점(`.`) 없는 범용 버킷 이름을 받는다. 디렉터리 버킷·S3 Express·path-style endpoint는 이 규격의 대상이 아니다.

발급 인스턴스는 DB 프로필로 같은 첨부 DB를 사용하고 IAM 역할 또는 AWS SDK 기본 인증 체인의 자격 증명이 필요하다. 로컬 프로세스는 AWS 프로필을 사용할 수 있으나 Docker 컨테이너에는 호스트 프로필이 자동 전달되지 않는다. 로컬 Compose는 기존 AWS 환경변수 전달을 사용하고 배포에서는 실행 역할·비밀 주입 방식을 따른다. Presigned 소비 모드와 발급 기능을 같은 Spring에서 켜면 그 인스턴스에도 AWS 인증이 필요하다.

같은 Spring의 로컬 실행에서는 소비 주소를 `http://127.0.0.1:8080/internal/v2/image-storage/grants`로 설정하고 `HOPS_IMAGEATTACHMENTS_PRESIGNED_ALLOWLOCALHTTP=true`를 명시할 수 있다. 이 주소는 **Spring 프로세스가 바라보는 주소**다. 기본 Compose의 backend 컨테이너 내부 포트도 8080이며, 호스트에서 직접 Spring을 다른 포트로 실행한다면 그 포트로 바꾼다. 다른 서버의 발급 API에는 HTTPS를 사용한다. SDK 직접 저장 모드와 발급 API도 함께 사용할 수 있지만, SDK 직접 저장에는 발급 API 호출이 필요하지 않다.

발급 시 DB를 조회해 다음 조건을 검사한다. 존재 여부·권한/상태 불일치는 원문을 숨긴 404, 잘못된 입력은 400, 과대한 본문은 413, 동시 실행 초과는 429, AWS 인증·서명·저장소 오류는 503이다. 본문은 16 KiB, 인스턴스당 동시 발급은 최대 4개다.

| 작업 | 발급을 허용하는 DB 상태 |
|---|---|
| PUT | 현재 유효한 소유자의 미결합 PENDING 첨부, 저장 전 로컬 가림 버전 존재, 요청 크기·해시와 예약값 일치 |
| GET | 현재 유효한 소유자·가림 증명과 PENDING/만료 전 READY/현재 USER 메시지에 결합된 BOUND 첨부 |
| LIST_VERSIONS / DELETE_VERSION | DB에서 EXPIRED로 확정된 미결합 첨부. 기존 소유자가 탈퇴했어도 고아 객체 정리는 허용 |

이 API는 신뢰된 저장 서비스에만 URL을 준다. 문의자·담당자·AI의 개별 조회 권한은 기존 이미지 전달 API가 호출 전후에 검사한다. DB 확인은 해당 첨부의 정본 소유자·출처 상태 검사이며 서비스 토큰을 사용자 역할로 취급하지 않는다. 브라우저에 PUT URL을 제공해 서버 가림을 우회하는 경로는 추가하지 않는다.

발급 URL은 기본 2분, 설정 범위는 10초~15분이다. SDK가 자격 증명 만료 시각을 제공하면 만료 5초 전까지로 줄이고 잔여 시간이 부족하면 503으로 거부한다. 실제 서명에도 같은 자격 증명 snapshot을 사용한다. 만료 시각을 제공하지 않는 외부 자격 증명은 AWS 정책·세션 만료로 URL이 더 일찍 거부될 수 있으며 소비자는 실패를 정상 저장으로 바꾸지 않는다. LIST_VERSIONS의 SDK API 전체 시간 제한은 기본 10초(설정 1ms~30초)다.

## 발급 API 계약 `hops-image-storage-1`

환경변수의 전체 HTTPS endpoint로 `POST`한다. `Authorization: Bearer <service-token>`, `Content-Type: application/json`을 사용한다. 발급 API 성공은 HTTP 200 JSON이다. 인증·권한·입력·외부 저장소 오류는 적절한 비-200 상태로 응답하고 URL·비밀값·원문 오류를 반환하지 않는다. Spring은 비-200·잘못된 응답을 저장소 실패로 처리하며 다른 모드로 대체하지 않는다.

공통 요청 필드:

| 필드 | 의미 |
|---|---|
| `contractVersion` | 고정 문자열 `hops-image-storage-1` |
| `operation` | `PUT`, `GET`, `LIST_VERSIONS`, `DELETE_VERSION` |
| `objectKey` | Spring 발급 첨부 ID의 `chat-attachments/{UUID}`. 임의 경로·버킷·URL은 받지 않음 |

응답도 위 세 필드를 동일하게 반환한다. 발급 서비스는 버킷을 자체 설정으로 고정한다. URL은 virtual-hosted-style(`https://<bucket>.s3.<region>.amazonaws.com/chat-attachments/<UUID>`)을 사용한다. 버킷 이름이 URL 경로에 포함되는 path-style은 이 어댑터에서 지원하지 않는다.

### 업로드 `PUT`

```json
{
  "contractVersion": "hops-image-storage-1",
  "operation": "PUT",
  "objectKey": "chat-attachments/00000000-0000-4000-8000-000000000001",
  "contentType": "image/png",
  "contentLength": 12345,
  "contentSha256": "64-character-lowercase-hex-digest",
  "checksumSha256": "base64-encoded-32-byte-sha256",
  "ifNoneMatch": "*"
}
```

발급 서비스는 길이 1~8 MiB·PNG·해시 형식과 hex/base64 일치를 확인하고, `PutObject`의 `Content-Type: image/png`, `If-None-Match: *`, `x-amz-checksum-sha256`을 고정해 SigV4 서명한다. 같은 key의 기존 객체를 덮어쓰는 URL을 발급하지 않는다. 요청 길이와 본문 체크섬을 저장소가 검사하도록 요청을 구성한다.

```json
{
  "contractVersion": "hops-image-storage-1",
  "operation": "PUT",
  "objectKey": "chat-attachments/00000000-0000-4000-8000-000000000001",
  "url": "https://your-bucket.s3.ap-northeast-2.amazonaws.com/chat-attachments/00000000-0000-4000-8000-000000000001?X-Amz-Algorithm=...",
  "expiresAt": "2026-11-22T00:02:00Z",
  "headers": {
    "Content-Type": "image/png",
    "If-None-Match": "*",
    "x-amz-checksum-sha256": "base64-encoded-32-byte-sha256"
  }
}
```

URL·시각·hash는 구조 예시이며 실제로 사용할 수 있는 서명이 아니다. `headers`의 이름은 대소문자를 구분하지 않지만 중복은 거부한다. PUT은 위 3개 헤더만 허용하고 GET/DELETE는 빈 객체만 허용한다. Host·Content-Length는 HTTP 클라이언트가 설정하며 발급 API의 인증 헤더를 전송하지 않는다.

S3의 200 응답만으로 저장 완료로 처리하지 않는다. Spring은 매번 새 GET URL을 발급받아 같은 바이트를 확인한다. 409/412·429·5xx·통신 실패도 같은 key를 재확인한다. 다른 바이트는 CONFLICT, 읽지 못하면 UNKNOWN으로 기존 PENDING/재확인 흐름에 남긴다. 403이나 redirect는 정상 응답으로 처리하지 않는다.

### 조회 `GET`

공통 필드만 요청한다. 응답은 업로드 예시와 같은 구조이며 `operation: "GET"`, `headers: {}`로 지정한다. 현재 객체 전체를 읽는 `GetObject` URL을 발급한다. 응답 바이트는 1~8 MiB, HTTP 200과 정확한 Content-Length를 요구한다. 부분 응답·범위 조회를 사용하지 않는다. Spring의 호출자는 기존 DB 크기·digest·현재 권한을 다시 검증한다.

### 만료 객체 정리 `LIST_VERSIONS` / `DELETE_VERSION`

Spring은 기존 DB에서 EXPIRED·미결합 여부를 검사한 뒤에만 정리한다. 발급 서비스는 `LIST_VERSIONS`에서 AWS SDK로 `ListObjectVersions`를 호출한다. 이 작업은 목록 metadata 반환이며 목록 조회용 Presigned URL을 요구하지 않는다. Prefix는 요청 objectKey, MaxKeys는 100이다. 요청에 `cursor`가 있으면 같은 `keyMarker`, `versionIdMarker`로 이어 읽는다.

```json
{
  "contractVersion": "hops-image-storage-1",
  "operation": "LIST_VERSIONS",
  "objectKey": "chat-attachments/00000000-0000-4000-8000-000000000001",
  "cursor": {
    "keyMarker": "chat-attachments/00000000-0000-4000-8000-000000000001",
    "versionIdMarker": "previous-page-marker"
  }
}
```

첫 페이지 요청에는 `cursor`를 생략한다. 응답:

```json
{
  "contractVersion": "hops-image-storage-1",
  "operation": "LIST_VERSIONS",
  "objectKey": "chat-attachments/00000000-0000-4000-8000-000000000001",
  "versions": [
    {"key": "chat-attachments/00000000-0000-4000-8000-000000000001", "versionId": "object-version-id"}
  ],
  "nextCursor": null
}
```

최대 100개의 정확히 같은 key의 객체 버전만 반환한다. 비슷한 key와 삭제 마커는 제외한다. S3의 IsTruncated가 true이면 원래 NextKeyMarker·NextVersionIdMarker를 `nextCursor`에 반환하고 그렇지 않으면 명시적으로 null을 반환한다. 필터링 뒤 빈 목록이어도 원래 페이지가 잘렸으면 cursor를 보존한다.

Spring은 각 버전에 대해 공통 필드에 `versionId`를 추가해 `DELETE_VERSION`을 요청한다. 발급 서비스는 해당 key/versionId의 `DeleteObject` URL을 발급하고 `operation: "DELETE_VERSION"`, `headers: {}`를 반환한다. URL의 versionId도 요청값과 같아야 한다. Spring은 DELETE 204만 완료로 인정한다. 다음 페이지 기준 버전은 지우지 않고 다음 순회에서 처리하며 삭제 마커는 유지한다. 페이지나 삭제가 실패하면 정리 성공으로 표시하지 않고 기존 sweep의 다음 순회에서 재시도한다.

발급 서비스의 AWS 권한은 대상 prefix의 `s3:PutObject`, `s3:GetObject`, `s3:DeleteObjectVersion`과 버킷의 `s3:ListBucketVersions`다. KMS를 사용한다면 별도 키 권한도 발급 서비스 담당자가 준비해야 한다.

## 보안 경계와 검증

SEC-01~03·05·06·10에 따라 아래 경계를 적용한다.

- 발급 API와 허용 객체 origin을 서버 설정에서 고정하고 redirect를 따르지 않는다. 발급 API와 객체 origin은 서로 달라야 한다. 와일드카드·userinfo·fragment와 다른 첨부 경로를 거부한다.
- 기본은 HTTPS다. `allow-local-http=true`인 로컬 대역 테스트에서만 loopback HTTP를 허용한다. 외부 HTTP와 metadata 주소는 허용하지 않는다. 운영 허용 origin에는 버킷 전용 도메인만 넣고 서버의 외부 통신 정책도 적용한다.
- URL의 `expiresAt`은 서명과 알려진 자격 증명 만료 시각을 상한으로 하며 수신 시 5초 초과~15분 이내여야 한다. 세션 만료 시각을 제공하지 않는 자격 증명의 한계는 위 실행 설명을 따른다. URL은 요청마다 발급하고 저장하거나 외부 오류에 노출하지 않는다.
- HTTP 연결 3초·본문 전체 수신 15초를 기본으로 하고 설정값은 1ms~60초다. 발급·PUT/DELETE 응답은 64 KiB, GET은 8 MiB로 수신 중 제한한다. 전체 업로드는 발급·전송·GET 발급·재조회의 네 HTTP 요청이 필요할 수 있다.
- 외부 오류의 본문·URL·서명·인증정보가 포함될 수 있는 원인 예외를 업무 로그·API 응답에 전달하지 않는다. 잘못된 설정은 기동 실패이며 SDK나 Mock으로 자동 대체하지 않는다.

소비 어댑터는 로컬 HTTP 발급/S3 대역으로 검사하며 내부 발급 API는 MVC·보안 체인·실제 SDK의 합성 자격 증명 서명과 저장 상태 규칙으로 검사한다. 실제 IAM·S3의 서명 수락·버킷 정책·가림과 DB까지의 전체 통합은 AWS 인증과 실행 환경이 준비된 뒤 별도로 확인한다. AWS 공식 근거: [Presigned URL](https://docs.aws.amazon.com/AmazonS3/latest/userguide/using-presigned-url.html), [조건부 쓰기](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html).
