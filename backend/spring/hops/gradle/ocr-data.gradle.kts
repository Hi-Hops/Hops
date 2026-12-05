import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

// 기존 Linux 실행 환경의 tessdata_fast 4.1.0과 동일한 바이트다. 갱신 시 OCR 회귀 검증이 필요하다.
val revision = "65727574dfcd264acbb0c3e07860e4e9e9b22185"
val models = mapOf(
    "eng" to "7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2",
    "kor" to "6b85e11d9bbf07863b97b3523b1b112844c43e713df8b66418a081fd1060b3b2"
)
val generated = layout.buildDirectory.dir("generated/ocr-resources/hops-ocr/tessdata")

tasks.register("prepareOcrData") {
    description = "고정된 공식 OCR 언어 데이터의 SHA-256을 검증하고 패키징한다."
    inputs.property("revision", revision)
    inputs.property("sha256", models)
    inputs.file("gradle/ocr-data-notice.txt")
    inputs.file("gradle/ocr-data-LICENSE.txt")
    outputs.dir(generated)
    doLast {
        val directory = generated.get().asFile
        directory.mkdirs()
        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
        models.forEach { (language, expected) ->
            val target = directory.resolve("$language.traineddata")
            if (!target.isFile || sha256(target.readBytes()) != expected) {
                val connection = URI("https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/$revision/$language.traineddata")
                    .toURL().openConnection().apply { connectTimeout = 15_000; readTimeout = 30_000 }
                val bytes = connection.getInputStream().use { it.readNBytes(8 * 1024 * 1024 + 1) }
                check(bytes.size <= 8 * 1024 * 1024 && sha256(bytes) == expected) {
                    "공식 OCR 데이터의 SHA-256이 일치하지 않습니다: $language"
                }
                val temporary = Files.createTempFile(directory.toPath(), language, ".download")
                try {
                    Files.write(temporary, bytes)
                    Files.move(temporary, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temporary)
                }
            }
        }
        directory.resolve("sha256.properties").writeText(models.entries.joinToString("\n", postfix = "\n") { "${it.key}=${it.value}" })
        directory.resolve("LICENSE.txt").writeText(file("gradle/ocr-data-LICENSE.txt").readText())
        directory.resolve("NOTICE.txt").writeText(file("gradle/ocr-data-notice.txt").readText())
    }
}
