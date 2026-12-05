"""외부 모델 전송 전 로컬 OCR로 탐지 가능한 민감 문구를 가린다.

OCR·정규식은 이름·문맥상 개인정보와 인식하지 못한 글자를 모두 찾는다고 보장하지 않는다.
원문/OCR 결과를 저장·로그·외부 API로 보내지 않으며 실패하면 원본으로 대체하지 않는다.
"""

import asyncio
import csv
import io
import re
import shutil
from collections import defaultdict
from dataclasses import dataclass, field

from PIL import Image, ImageDraw

from hops_ai.harness.errors import ComponentNotReady, InputRejected
from hops_ai.services.llm.client import LLMImage

MAX_BYTES = 8 * 1024 * 1024
MAX_PIXELS = 4_000_000
MAX_OCR_BYTES = 1024 * 1024
MAX_WORDS = 10_000
MAX_WORD_CHARS = 256
MAX_LINE_CHARS = 4096
_EMAIL_RUN = re.compile(r"[a-z0-9._%+@-]+", re.IGNORECASE)
_PATTERNS = (
    re.compile(r"(?<!\d)01[016789][ -]?\d{3,4}[ -]?\d{4}(?!\d)"),
    re.compile(r"(?<!\d)\d{6}[ -]?[1-8]\d{6}(?!\d)"),
    re.compile(r"(?i)(?:비밀번호|패스워드|password|인증번호|otp)[:=][^,;]+"),
)
_COLUMNS = {
    "level",
    "page_num",
    "block_num",
    "par_num",
    "line_num",
    "left",
    "top",
    "width",
    "height",
    "text",
}


@dataclass(frozen=True)
class _Word:
    line: tuple[int, ...]
    box: tuple[int, int, int, int]
    text: str = field(repr=False)


def _email_spans(text: str) -> list[tuple[int, int]]:
    """허용 문자 구간을 한 번 나누고 @ 양쪽을 검사한다. 긴 실패 접두어를 재탐색하지 않는다."""
    if "@" not in text:
        return []
    spans = []
    for match in _EMAIL_RUN.finditer(text):
        parts = match.group().split("@")
        offset = match.start()
        for local, following in zip(parts, parts[1:], strict=False):
            domain = re.match(r"[a-z0-9.-]+", following, re.IGNORECASE)
            if local and domain:
                # 문장 끝의 마침표·대시가 TLD 판독을 무효화하지 않게 한다.
                domain_text = domain.group().rstrip(".-")
                host, separator, suffix = domain_text.rpartition(".")
                if (
                    host
                    and separator
                    and len(suffix) >= 2
                    and suffix.isascii()
                    and suffix.isalpha()
                ):
                    spans.append((offset, offset + len(local) + 1 + len(domain_text)))
            offset += len(local) + 1
    return spans


def _normalized(data: bytes) -> tuple[bytes, tuple[int, int]]:
    try:
        if not 0 < len(data) <= MAX_BYTES:
            raise ValueError
        with Image.open(io.BytesIO(data), formats=["PNG"]) as source:
            w, h = source.size
            if not (0 < w <= 8192 and 0 < h <= 8192 and w * h <= MAX_PIXELS):
                raise ValueError
            if source.n_frames != 1:
                raise ValueError
            source.load()
            # 투명 영역·메타데이터에 원문을 남기지 않고 OCR과 모델이 같은 화면을 보게 한다.
            with (
                source.convert("RGBA") as rgba,
                Image.new("RGBA", source.size, "white") as background,
            ):
                background.alpha_composite(rgba)
                with background.convert("RGB") as clean:
                    output = io.BytesIO()
                    clean.save(output, format="PNG")
                    result = output.getvalue()
        if len(result) > MAX_BYTES:
            raise ValueError
        return result, (w, h)
    except (OSError, ValueError, Image.DecompressionBombError):
        raise InputRejected("이미지를 가드레일에서 검증하지 못했습니다") from None


def _sensitive_words(parts: list[str], separator: str) -> set[int]:
    text = separator.join(parts)
    if len(text) > MAX_LINE_CHARS:
        raise ValueError
    matches = _email_spans(text) + [
        match.span() for pattern in _PATTERNS for match in pattern.finditer(text)
    ]
    intervals: list[tuple[int, int]] = []
    for start, stop in sorted(matches):
        if intervals and start <= intervals[-1][1]:
            intervals[-1] = (intervals[-1][0], max(intervals[-1][1], stop))
        else:
            intervals.append((start, stop))
    selected: set[int] = set()
    offset = interval = 0
    for index, part in enumerate(parts):
        end = offset + len(part)
        while interval < len(intervals) and intervals[interval][1] <= offset:
            interval += 1
        if interval < len(intervals) and intervals[interval][0] < end:
            selected.add(index)
        offset = end + len(separator)
    return selected


def _redacted(data: bytes, tsv: bytes, size: tuple[int, int]) -> bytes:
    """OCR 단어의 위치를 원본 좌표에 대조하고 탐지 문구가 걸친 단어를 불투명하게 덮는다."""
    lines: dict[tuple[int, ...], list[_Word]] = defaultdict(list)
    try:
        if len(tsv) > MAX_OCR_BYTES:
            raise ValueError
        reader = csv.DictReader(io.StringIO(tsv.decode("utf-8")), delimiter="\t")
        if not _COLUMNS.issubset(reader.fieldnames or []):
            raise ValueError
        count = 0
        for row in reader:
            if row.get(None) is not None:
                raise ValueError
            if row["level"] != "5" or not row["text"]:
                continue
            count += 1
            if count > MAX_WORDS or len(row["text"]) > MAX_WORD_CHARS:
                raise ValueError
            x, y, w, h = (int(row[key]) for key in ("left", "top", "width", "height"))
            if min(x, y) < 0 or min(w, h) <= 0 or x + w > size[0] or y + h > size[1]:
                raise ValueError
            line = tuple(int(row[key]) for key in ("page_num", "block_num", "par_num", "line_num"))
            lines[line].append(_Word(line, (x, y, x + w, y + h), row["text"]))
        boxes: list[tuple[int, int, int, int]] = []
        redaction_area = 0
        for words in lines.values():
            # 토큰 경계를 유지한 검사와 OCR 내부 공백을 제거한 검사를 함께 적용한다.
            parts = [re.sub(r"\s", "", word.text) for word in words]
            sensitive = _sensitive_words(parts, "") | _sensitive_words(
                [word.text for word in words], " "
            )
            for index, word in enumerate(words):
                if index in sensitive:
                    x1, y1, x2, y2 = word.box
                    redaction_area += (min(size[0], x2 + 3) - max(0, x1 - 3)) * (
                        min(size[1], y2 + 3) - max(0, y1 - 3)
                    )
                    if redaction_area > 2 * size[0] * size[1]:
                        raise ValueError
                    boxes.append(
                        (max(0, x1 - 3), max(0, y1 - 3), min(size[0], x2 + 3), min(size[1], y2 + 3))
                    )
        with Image.open(io.BytesIO(data), formats=["PNG"]) as source:
            draw = ImageDraw.Draw(source)
            for box in boxes:
                draw.rectangle(box, fill="black")
            output = io.BytesIO()
            source.save(output, format="PNG")
            result = output.getvalue()
        if len(result) > MAX_BYTES:
            raise ValueError
        return result
    except (UnicodeError, csv.Error, KeyError, TypeError, ValueError, OSError):
        raise InputRejected("OCR 결과를 안전하게 처리하지 못했습니다") from None


async def _read_limited(stream: asyncio.StreamReader, maximum: int) -> bytes:
    data = bytearray()
    while chunk := await stream.read(65536):
        if len(chunk) > maximum - len(data):
            raise InputRejected("OCR 출력이 허용 범위를 넘었습니다")
        data.extend(chunk)
    return bytes(data)


class LocalImageGuard:
    """고정된 로컬 Tesseract를 stdin/stdout으로 실행한다. 셸·임시 원본 파일을 사용하지 않는다."""

    def __init__(self) -> None:
        self._executable = shutil.which("tesseract")
        if self._executable is None:
            raise ComponentNotReady("로컬 이미지 개인정보 가드레일(Tesseract)")

    async def protect(self, data: bytes, *, timeout: float) -> LLMImage:
        if timeout <= 0:
            raise InputRejected("이미지 가드레일 실행 시간이 없습니다")
        async with asyncio.timeout(timeout):
            normalized, size = await asyncio.to_thread(_normalized, data)
            tsv = await self._ocr(normalized)
            cleaned = await asyncio.to_thread(_redacted, normalized, tsv, size)
        return LLMImage("image/png", cleaned, privacy_guarded=True)

    async def _ocr(self, data: bytes) -> bytes:
        try:
            process = await asyncio.create_subprocess_exec(
                self._executable,
                "stdin",
                "stdout",
                "-l",
                "eng+kor",
                "--psm",
                "11",
                "tsv",
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                env={"OMP_THREAD_LIMIT": "1"},
            )
        except OSError:
            raise InputRejected("로컬 OCR를 시작하지 못했습니다") from None
        assert (
            process.stdin is not None and process.stdout is not None and process.stderr is not None
        )

        async def feed() -> None:
            process.stdin.write(data)
            await process.stdin.drain()
            process.stdin.close()

        tasks = [
            asyncio.create_task(feed()),
            asyncio.create_task(_read_limited(process.stdout, MAX_OCR_BYTES)),
            asyncio.create_task(_read_limited(process.stderr, 65536)),
            asyncio.create_task(process.wait()),
        ]
        try:
            _, stdout, _, code = await asyncio.gather(*tasks)
            if code != 0:
                raise InputRejected("로컬 OCR가 이미지 처리를 완료하지 못했습니다")
            return stdout
        except (BrokenPipeError, ConnectionError):
            raise InputRejected("로컬 OCR 입력을 처리하지 못했습니다") from None
        finally:
            if process.returncode is None:
                try:
                    process.kill()
                except ProcessLookupError:
                    pass
            await process.wait()
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
