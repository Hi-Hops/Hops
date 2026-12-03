"""가상 문구·로컬 OCR만으로 개인정보 가드레일의 가림·실패·취소 경계를 검사한다."""

import asyncio
import io
import json
import shutil
import subprocess
import sys
from pathlib import Path

import pytest
from PIL import Image, ImageDraw, ImageFont, PngImagePlugin

from hops_ai.harness.errors import ComponentNotReady, InputRejected
from hops_ai.services.image_guard import (
    LocalImageGuard,
    _email_spans,
    _normalized,
    _read_limited,
    _redacted,
)

HEADER = "level\tpage_num\tblock_num\tpar_num\tline_num\tleft\ttop\twidth\theight\ttext\n"


def png(width=400, height=50):
    output = io.BytesIO()
    with Image.new("RGB", (width, height), "white") as image:
        image.save(output, format="PNG")
    return output.getvalue()


def tsv(words):
    return (
        HEADER
        + "".join(
            f"5\t1\t1\t1\t1\t{10 + index * 80}\t10\t70\t20\t{word}\n"
            for index, word in enumerate(words)
        )
    ).encode()


@pytest.mark.parametrize(
    "case",
    json.loads(
        (
            Path(__file__).resolve().parents[3] / "contracts/fixtures/ocr-sensitive-tokens.json"
        ).read_text(encoding="utf-8")
    ),
    ids=lambda case: case["id"],
)
def test_shared_sensitive_tokens_cover_private_words_and_preserve_safe_rows(case):
    result = _redacted(png(), tsv(case["tokens"]), (400, 50))
    with Image.open(io.BytesIO(result)) as image:
        for index in case["sensitive"]:
            assert image.getpixel((20 + index * 80, 20)) == (0, 0, 0)
        if not case["sensitive"]:
            assert result == png()


@pytest.mark.parametrize(
    "words",
    [
        ["user@example.test"],
        ["010", "1234", "5678"],
        ["900101-1234567"],
        ["password:", "DEMO1234"],
        ["인증번호:", "123456"],
    ],
)
def test_detected_tokens_are_covered_with_opaque_pixels(words):
    result = _redacted(png(), tsv(words), (400, 50))
    with Image.open(io.BytesIO(result)) as image:
        for index in range(len(words)):
            assert image.getpixel((20 + index * 80, 20)) == (0, 0, 0)
        assert image.getpixel((399, 49)) == (255, 255, 255)


def test_non_sensitive_error_text_is_preserved():
    data = png()
    assert _redacted(data, tsv(["Error", "403"]), (400, 50)) == data


def test_email_runs_handle_missing_domains_and_multiple_addresses():
    assert _email_spans("a" * 4096) == []
    assert _email_spans("a" * 4000 + "@") == []
    assert len(_email_spans("first@example.testsecond@example.test")) == 2


@pytest.mark.parametrize("suffix", [".", "-", "...", ",-", "/"])
def test_sentence_end_punctuation_does_not_bypass_email_redaction(suffix):
    address = "synthetic@example.test"
    assert _email_spans(address + suffix) == [(0, len(address))]
    result = _redacted(png(), tsv([address + suffix]), (400, 50))
    with Image.open(io.BytesIO(result)) as image:
        assert image.getpixel((20, 20)) == (0, 0, 0)


def test_hostile_oversized_word_cannot_hold_the_worker():
    code = """
import io, sys
from PIL import Image
from hops_ai.services.image_guard import _redacted
from hops_ai.harness.errors import InputRejected
image=Image.new("RGB", (400,50), "white"); data=io.BytesIO(); image.save(data,format="PNG")
header="level\\tpage_num\\tblock_num\\tpar_num\\tline_num\\tleft\\ttop\\twidth\\theight\\ttext\\n"
tsv=(header+"5\\t1\\t1\\t1\\t1\\t10\\t10\\t70\\t20\\t"+"a"*100000+"@\\n").encode()
try: _redacted(data.getvalue(),tsv,(400,50))
except InputRejected: sys.exit(0)
sys.exit(1)
"""
    result = subprocess.run([sys.executable, "-c", code], capture_output=True, timeout=3)
    assert result.returncode == 0


@pytest.mark.parametrize(
    "output", [b"invalid", b"\xff", (HEADER + "5\t1\t1\t1\t1\t-1\t0\t3\t3\tprivate\n").encode()]
)
def test_malformed_ocr_is_rejected_without_echoing_text(output):
    with pytest.raises(InputRejected) as caught:
        _redacted(png(), output, (400, 50))
    assert "private" not in str(caught.value)


def test_normalization_drops_metadata_and_rejects_invalid_bytes():
    output = io.BytesIO()
    metadata = PngImagePlugin.PngInfo()
    metadata.add_text("private", "synthetic-only")
    with Image.new("RGB", (20, 20)) as image:
        image.save(output, format="PNG", pnginfo=metadata)
    clean, size = _normalized(output.getvalue())
    assert size == (20, 20)
    with Image.open(io.BytesIO(clean)) as image:
        assert "private" not in image.info
    with pytest.raises(InputRejected):
        _normalized(b"\x89PNG\r\n\x1a\ninvalid")


@pytest.mark.parametrize("mode", ["RGB", "P"])
def test_transparent_color_keys_do_not_reveal_hidden_pixels(mode):
    output = io.BytesIO()
    with Image.new(mode, (10, 10), (220, 0, 0) if mode == "RGB" else 0) as image:
        if mode == "P":
            image.putpalette([220, 0, 0] + [0] * 765)
        image.save(output, format="PNG", transparency=(220, 0, 0) if mode == "RGB" else 0)
    result, _ = _normalized(output.getvalue())
    with Image.open(io.BytesIO(result)) as image:
        assert image.getpixel((0, 0)) == (255, 255, 255)


def test_overlapping_redaction_cannot_multiply_pixel_work_without_bound():
    rows = "".join(f"5\t1\t1\t1\t{line}\t10\t10\t70\t20\tpassword:demo\n" for line in range(50))
    with pytest.raises(InputRejected):
        _redacted(png(), (HEADER + rows).encode(), (400, 50))


def test_missing_ocr_fails_closed(monkeypatch):
    monkeypatch.setattr(shutil, "which", lambda _: None)
    with pytest.raises(ComponentNotReady):
        LocalImageGuard()


async def test_output_size_is_bounded():
    stream = asyncio.StreamReader()
    stream.feed_data(b"x" * 100)
    stream.feed_eof()
    with pytest.raises(InputRejected):
        await _read_limited(stream, 10)


async def test_timeout_kills_and_reaps_the_ocr_child(monkeypatch):
    original = asyncio.create_subprocess_exec
    children = []

    async def slow_process(*args, **kwargs):
        child = await original(sys.executable, "-c", "import time; time.sleep(60)", **kwargs)
        children.append(child)
        return child

    monkeypatch.setattr(asyncio, "create_subprocess_exec", slow_process)
    guard = object.__new__(LocalImageGuard)
    guard._executable = sys.executable
    with pytest.raises(TimeoutError):
        async with asyncio.timeout(0.3):
            await guard._ocr(png())
    assert len(children) == 1
    assert children[0].returncode is not None


@pytest.mark.skipif(shutil.which("tesseract") is None, reason="로컬 Tesseract 미설치")
async def test_real_local_ocr_redacts_a_synthetic_secret():
    output = io.BytesIO()
    with Image.new("RGB", (800, 90), "white") as image:
        ImageDraw.Draw(image).text(
            (15, 15), "password: DEMO1234", font=ImageFont.load_default(size=35), fill="black"
        )
        original_black = sum(pixel == (0, 0, 0) for pixel in image.get_flattened_data())
        image.save(output, format="PNG")
    result = await LocalImageGuard().protect(output.getvalue(), timeout=10)
    assert result.privacy_guarded
    with Image.open(io.BytesIO(result.data)) as image:
        assert (
            sum(pixel == (0, 0, 0) for pixel in image.get_flattened_data()) > original_black + 100
        )
