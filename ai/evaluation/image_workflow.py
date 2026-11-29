"""합성 모델·로컬 저장소 통합 점검. 실행 중인 격리 Spring/AI 서버만 호출한다.

이미지 판독 품질, AWS 정책, AI ledger 내구성 검증을 대신하지 않는다.
비밀번호는 HOPS_IMAGE_CHECK_PASSWORD로 주입하며 결과에 기록하지 않는다.
"""

import argparse
import base64
import json
import os
import time
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import httpx

OBSERVATION = "DEMO-403 오류 안내가 표시됨"
TEXT = (
    "업무·화면: 전자결재 문서 열람\n기대한 동작: 문서 내용 표시\n"
    "실제 현상: 화면에 오류 창\n발생 시점: 오늘"
)


class LocalApi:
    def __init__(self, url, login_id, password):
        if urlsplit(url).hostname not in ("localhost", "127.0.0.1"):
            raise ValueError("이 검사는 loopback의 격리 로컬 서버만 지원합니다")
        self.client = httpx.Client(base_url=url + "/api/v2", timeout=40, trust_env=False)
        response = self.client.post("/auth/login", json={"loginId": login_id, "password": password})
        response.raise_for_status()
        self.client.headers["Authorization"] = "Bearer " + response.json()["accessToken"]

    def get(self, path):
        response = self.client.get(path)
        response.raise_for_status()
        return response.json()

    def command(self, path, body):
        body = {"requestId": str(uuid4()), **body}
        response = self.client.post(path, json=body, headers={"Idempotency-Key": body["requestId"]})
        response.raise_for_status()
        receipt = response.json()
        if receipt["state"] != "SUCCEEDED":
            raise AssertionError("로컬 명령 저장 결과가 확정되지 않았습니다")
        return receipt, body

    def settled(self, inquiry_id):
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            inquiry = self.get(f"/inquiries/{inquiry_id}")
            run = inquiry.get("currentRun")
            if run and run["status"] not in ("QUEUED", "RUNNING"):
                if run["status"] != "SUCCEEDED":
                    code = (run.get("error") or {}).get("code", run["status"])
                    raise AssertionError(f"합성 실행 실패: {code}")
                return inquiry
            time.sleep(0.25)
        raise TimeoutError("합성 실행 결과 제한 시간 초과")


def run(base_url, ai_url, image):
    if urlsplit(ai_url).hostname not in ("localhost", "127.0.0.1"):
        raise ValueError("합성 AI도 loopback 주소여야 합니다")
    readiness = httpx.get(ai_url + "/__synthetic_checks", timeout=5, trust_env=False)
    readiness.raise_for_status()
    if readiness.json().get("model") != "synthetic":
        raise ValueError("명시적 합성 모델 서버를 먼저 준비해야 합니다")
    password = os.environ["HOPS_IMAGE_CHECK_PASSWORD"]
    owner = LocalApi(base_url, "requester1", password)
    staff = LocalApi(base_url, "ea_owner", password)
    other = LocalApi(base_url, "requester2", password)
    try:
        systems = owner.get("/systems")
        system_id = next(item["id"] for item in systems if item["code"] == "ELECTRONIC_APPROVAL")
        upload_receipt, upload_body = owner.command(
            "/image-attachments",
            {
                "mediaType": "image/png",
                "dataBase64": base64.b64encode(image.read_bytes()).decode(),
            },
        )
        attachment_id = upload_receipt["resource"]["id"]
        assert owner.command("/image-attachments", upload_body)[0] == upload_receipt
        receipt, create_body = owner.command(
            "/inquiries",
            {
                "content": "",
                "reportedSystemId": system_id,
                "attachmentIds": [attachment_id],
            },
        )
        inquiry_id = receipt["resource"]["id"]
        inquiry = owner.settled(inquiry_id)
        assert owner.command("/inquiries", create_body)[0] == receipt
        messages = owner.get(f"/inquiries/{inquiry_id}/messages")["items"]
        source = next(item for item in messages if item["sender"] == "USER")
        assert source["content"] == "" and source["attachments"][0]["id"] == attachment_id
        observations = [
            item for message in messages for item in message.get("imageObservationQuestions", [])
        ]
        assert len(observations) == 1 and observations[0]["text"] == OBSERVATION
        observation = observations[0]
        observation_id = observation["observationId"]
        content_path = f"/inquiries/{inquiry_id}/image-attachments/{attachment_id}/content"
        protected = owner.client.get(content_path)
        assert protected.status_code == 200 and protected.content.startswith(b"\x89PNG")
        assert other.client.get(content_path).status_code in (403, 404)

        confirmation, confirm_body = owner.command(
            f"/inquiries/{inquiry_id}/image-observation-responses",
            {
                "expectedInquiryVersion": inquiry["inquiryVersion"],
                "responses": [
                    {
                        "observationId": observation_id,
                        "expectedObservationRevision": observation["observationRevision"],
                        "decision": "CONFIRMED",
                    }
                ],
            },
        )
        inquiry = owner.settled(inquiry_id)
        current_run_id = inquiry["currentRun"]["id"]
        assert (
            owner.command(f"/inquiries/{inquiry_id}/image-observation-responses", confirm_body)[0]
            == confirmation
        )
        assert owner.get(f"/inquiries/{inquiry_id}")["currentRun"]["id"] == current_run_id
        reply, reply_body = owner.command(
            f"/inquiries/{inquiry_id}/messages",
            {
                "expectedInquiryVersion": inquiry["inquiryVersion"],
                "content": TEXT,
                "problemIds": [],
            },
        )
        inquiry = owner.settled(inquiry_id)
        problem = inquiry["problems"][0]
        assert problem["ticket"] and problem["creationResult"]["outcome"] == "STORED"
        ticket_id = problem["ticket"]["id"]
        assert owner.command(f"/inquiries/{inquiry_id}/messages", reply_body)[0] == reply
        public = staff.get(f"/tickets/{ticket_id}")
        facts = public["standardRequest"]["confirmedFacts"]
        assert any(
            fact["text"] == OBSERVATION
            and fact.get("sourceImageObservationIds") == [observation_id]
            for fact in facts
        )
        assert "합성 오류 화면 문의" not in public["standardRequest"]["summary"]
        assert staff.get(f"/tickets/{ticket_id}/image-attachments") == []
        assert other.client.get(f"/tickets/{ticket_id}").status_code in (403, 404)
        for kind, action, verification in (
            ("PROGRESS", "합성 환경에서 오류를 재현하고 설정을 확인함", None),
            (
                "VERIFIED_RESOLUTION",
                "합성 환경의 문서 열람 설정을 복구함",
                "가상 문서 열람 동작을 확인함",
            ),
        ):
            detail = staff.get(f"/tickets/{ticket_id}")
            staff.command(
                f"/tickets/{ticket_id}/work-records",
                {
                    "expectedTicketRevision": detail["ticketRevision"],
                    "kind": kind,
                    "action": action,
                    "verification": verification,
                    "confirmedCause": None,
                    "appliesToSystemVersion": None,
                },
            )
        deadline = time.monotonic() + 180
        while True:
            generation = staff.get(f"/tickets/{ticket_id}").get("caseGeneration")
            if generation and generation["state"] not in ("PENDING", "RUNNING", "QUEUED"):
                assert generation["state"] == "SUCCEEDED", "합성 사례 생성 실패"
                case_id = generation["caseId"]
                break
            if time.monotonic() >= deadline:
                raise TimeoutError("합성 사례 생성 제한 시간 초과")
            time.sleep(0.25)
        case = staff.get(f"/cases/{case_id}")
        assert case["version"]["sourceImageObservationIds"] == [observation_id]
        assert case["version"]["problemStatement"] == OBSERVATION
        assert case["version"]["sourceMessageIds"] == []
        assert not case["publication"]["canSearch"]
        assert other.client.get(f"/cases/{case_id}").status_code in (403, 404)
        before = owner.get(f"/inquiries/{inquiry_id}")["inquiryVersion"]
        empty_id = str(uuid4())
        empty = owner.client.post(
            f"/inquiries/{inquiry_id}/messages",
            json={
                "requestId": empty_id,
                "expectedInquiryVersion": before,
                "content": "",
                "problemIds": [],
            },
            headers={"Idempotency-Key": empty_id},
        )
        assert empty.status_code == 400
        assert owner.get(f"/inquiries/{inquiry_id}")["inquiryVersion"] == before

        # 원 이미지 메시지 revision을 바꾸면 이전 관찰은 업무 공개본에서 제거돼야 한다.
        owner.command(
            f"/inquiries/{inquiry_id}/messages/{source['id']}/revisions",
            {
                "expectedInquiryVersion": before,
                "expectedMessageRevision": source["revision"],
                "content": "",
            },
        )
        current = staff.get(f"/tickets/{ticket_id}")
        assert current["id"] == ticket_id
        assert not any(
            fact.get("sourceImageObservationIds")
            for fact in current["standardRequest"]["confirmedFacts"]
        )
        assert OBSERVATION not in current["standardRequest"]["summary"]
        assert OBSERVATION not in json.dumps(current, ensure_ascii=False)
        assert len(current["workRecords"]) == 2
        assert staff.client.get(f"/cases/{case_id}").status_code == 404
        revised = next(
            item
            for item in owner.get(f"/inquiries/{inquiry_id}/messages")["items"]
            if item["id"] == source["id"]
        )
        assert revised["content"] == "" and revised["revision"] == source["revision"] + 1
        assert revised["attachments"][0]["id"] == attachment_id
        assert revised["revisions"][0]["content"] == ""
        counters = httpx.get(ai_url + "/__synthetic_checks", timeout=5, trust_env=False).json()
        assert counters["model"] == "synthetic"
        assert counters["jointImages"] > 0 and counters["jointImages"] == counters["guardedImages"]
        assert not any("image-observations" in key for key in counters["calls"])
        return {
            "passed": True,
            "inquiryId": inquiry_id,
            "ticketId": ticket_id,
            "caseId": case_id,
            "model": "synthetic",
            "storage": "local-s3-compatible-test-server",
            "checks": [
                "image-only",
                "text-follow-up",
                "joint-extraction",
                "real-local-ocr",
                "confirmed-observation",
                "ticket-stored",
                "idempotency",
                "raw-sharing-separated",
                "other-user-denied",
                "empty-rejected",
                "source-revision-revoked",
                "case-draft-image-provenance",
                "revoked-case-hidden-work-records-preserved",
            ],
            "counters": counters,
        }
    finally:
        for api in (owner, staff, other):
            api.client.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8098")
    parser.add_argument("--ai-url", default="http://127.0.0.1:8018")
    parser.add_argument("--image", required=True, type=Path)
    parser.add_argument("--report", required=True, type=Path)
    args = parser.parse_args()
    report = run(args.base_url.rstrip("/"), args.ai_url.rstrip("/"), args.image)
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"PASS: {len(report['checks'])}개 로컬 통합 경계 확인(합성 모델)")


if __name__ == "__main__":
    main()
