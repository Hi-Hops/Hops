plugins {
    java
    id("org.springframework.boot") version "4.1.1"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.hihops"
version = "0.0.1-SNAPSHOT"
description = "hops"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    runtimeOnly("org.postgresql:postgresql")
    // pgvector의 vector 컬럼(knowledge_chunk.embedding)을 Java float[]로 읽고 쓴다. 버전은 Spring Boot가 관리하는 Hibernate와 같다.
    implementation("org.hibernate.orm:hibernate-vector")
    // DB 테이블 생성·변경을 버전 붙은 SQL 파일(src/main/resources/db/migration)로 관리한다.
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    // Refresh 토큰·로그인 세션 저장소(#58). 키마다 만료 시간(TTL)을 걸 수 있어 7일 뒤 자동으로 지워진다.
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-security")
    // 요청의 "Authorization: Bearer 토큰"(JWT)을 검증한다. 발급은 로그인 기능(#20)에서 추가한다.
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
    // Python AI 서버 호출용 RestClient. Boot 4부터 별도 모듈이며, 서버와 같은 JSON 설정(UTC 등)을 쓴다.
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    implementation("software.amazon.awssdk:s3:2.57.4")
    // PNG OCR에는 Tess4J의 네이티브 API만 사용한다. PDF/TIFF 처리 의존성은 가져오지 않는다.
    implementation("net.sourceforge.tess4j:tess4j:5.21.0") {
        exclude(group = "org.apache.pdfbox")
        exclude(group = "com.github.jai-imageio")
    }
    // Swagger UI. Boot가 관리하지 않는 라이브러리라 버전을 직접 적는다 (docs/AGENT_DEVELOPMENT.md 11장: 3.1.1).
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.1.1")
    // 생성자 주입 코드를 줄이려고 @RequiredArgsConstructor 등에 쓴다.
    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// OS 기본 인코딩(Windows MS949 등)과 상관없이 한글 소스를 UTF-8로 컴파일한다.
tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

tasks.withType<Test> {
    environment("OMP_THREAD_LIMIT", "1")
    useJUnitPlatform()
    // Curator 상한 값 계약 테스트가 읽는 문서. 문서만 바뀌어도 테스트가 UP-TO-DATE로 건너뛰지 않게 입력으로 등록한다.
    inputs.file("../../../contracts/agents/README.md")
    inputs.file("../../../docs/knowledge/packs/electronic-approval-v1/cases.json")
    inputs.file("../../../ai/evaluation/recommendations/electronic-approval-v1.json")
    inputs.file("../../../contracts/fixtures/ocr-sensitive-tokens.json")
    System.getenv("HOPS_ASSISTANCE_EVAL_DIR")?.let { directory ->
        inputs.files("$directory/frames.json", "$directory/query-vectors.json", "$directory/evaluation-index.sql")
    }
}

// 같은 언어 데이터를 검증해 JAR에 포함한다. 개발 PC에 Tesseract CLI/언어팩을 설치할 필요가 없다.
apply(from = "gradle/ocr-data.gradle.kts")
sourceSets.main {
    resources.srcDir(layout.buildDirectory.dir("generated/ocr-resources"))
}
tasks.processResources {
    dependsOn("prepareOcrData")
    // 시드 본문·digest는 LF 기준이다. Windows 체크아웃의 CRLF를 DB 본문에 넣지 않는다.
    filesMatching("db/seed/*.sql") {
        filter(mapOf("eol" to org.apache.tools.ant.filters.FixCrLfFilter.CrLf.newInstance("lf")),
            org.apache.tools.ant.filters.FixCrLfFilter::class.java)
    }
}

tasks.test {
    useJUnitPlatform { excludeTags("ocr-integration") }
}
val ocrIntegrationTest = tasks.register<Test>("ocrIntegrationTest") {
    description = "Tess4J 네이티브 OCR과 개인정보 가림을 실제 실행한다."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("ocr-integration") }
    shouldRunAfter(tasks.test)
}
tasks.check {
    dependsOn(ocrIntegrationTest)
}

tasks.bootRun {
    environment("OMP_THREAD_LIMIT", "1")
}
