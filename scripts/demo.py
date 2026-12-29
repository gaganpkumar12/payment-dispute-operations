"""Run the HTTP workflow and kill a worker at the post-acceptance fault point."""
import json
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[1]
PORT = os.getenv("PORT", "8081")
BASE = "http://127.0.0.1:" + PORT
JAR = ROOT / "target/payment-dispute-operations-1.0.0.jar"


def api(path, body=None):
    req = Request(BASE + path, data=None if body is None else json.dumps(body).encode(),
                  headers={"Content-Type": "application/json"})
    with urlopen(req, timeout=5) as res:
        return json.load(res)


def until(check, seconds=45):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            if check():
                return
        except URLError:
            pass
        time.sleep(0.2)
    raise RuntimeError("Timed out waiting for " + check.__name__)


def demo():
    group = uuid4().hex[:12]
    case, payment = "case-" + group, "pay-" + group
    deadline = (datetime.now(timezone.utc) + timedelta(minutes=5)).isoformat()
    processes = []
    with tempfile.TemporaryFile(mode="w+") as log:
        def launch(*args):
            proc = subprocess.Popen(["java", "-jar", str(JAR), *args], stdout=log, stderr=log)
            processes.append(proc)
            return proc

        def event(kind, entity, revision, body):
            return api("/events", dict(eventId=f"{entity}-{revision}", kind=kind, entity=entity,
                                       payment=payment, revision=revision, body=body))

        def receipts():
            return [r for r in api("/simulator/receipts") if r["idempotency_key"] == case]

        try:
            server = launch("--worker.enabled=false")
            def ready():
                if server.poll() is not None:
                    raise RuntimeError("API exited during startup")
                api("/cases")
                return True
            until(ready)
            for expected in ("recorded","duplicate","duplicate"):
                assert event("dispute",case,1,{"deadline":deadline})["result"] == expected
            detail = "/cases/" + case
            event("order","order-" + group,1,{"description":"Desk lamp"})
            event("payment",payment,1,{"status":"captured","amountMinor":8000,"currency":"INR"})
            event("delivery","ship-" + group,1,{"proof":"signed delivery slip 042"})
            stale = api(detail)["evidence"]
            for version, status in ((2,"settled"),(1,"pending")):
                event("refund","refund-" + group,version,{"status":status,"amountMinor":1200,"currency":"INR"})
            try:
                api(detail + "/approve", {"reviewer":"demo.operator","evidence":stale})
                raise AssertionError("Stale approval accepted")
            except HTTPError as error:
                assert error.code == 409
            packet = api(detail)["evidence"]
            refund, = [f for f in packet if f["kind"] == "refund"]
            assert refund["revision"] == 2 and refund["body"]["status"] == "settled"
            api(detail + "/approve", {"reviewer":"demo.operator","evidence":packet})
            args = ("--spring.main.web-application-type=none","--worker.enabled=true","--processor.url=" + BASE)
            broken = launch(*args,"--worker.crash-after-accept=true")
            assert broken.wait(timeout=45) == 73
            receipt, = receipts()
            assert json.loads(receipt["evidence"]) == packet
            assert api(detail)["state"] == "QUEUED"
            print("Worker exited 73. Processor has accepted the approved packet. Local job is still QUEUED.")
            event("refund","refund-" + group,3,{"status":"settled","amountMinor":1600,"currency":"INR"})
            assert api(detail)["approved_evidence"] == packet and api(detail)["evidence_changed"]
            launch(*args)
            until(lambda: api(detail)["state"] == "SUBMITTED")
            result = api(detail)
            assert len(receipts()) == 1 and result["receipt"] == receipt["receipt"]
            assert len([r for r in api("/cases") if r["id"] == case]) == 1
            actions = [r["action"] for r in result["audit"]]
            assert actions == ["OPEN","QUEUED","ATTEMPT","FOLLOW_UP_REQUIRED","ATTEMPT","SUBMITTED"], actions
            print(json.dumps(dict(case=case, cases=1, attempts=2, accepted=1, audit=actions,
                                  receipt=result["receipt"]), indent=2))
        except BaseException:
            log.seek(0)
            print(log.read()[-10000:])
            raise
        finally:
            for proc in reversed(processes):
                if proc.poll() is None:
                    proc.terminate()
                    proc.wait(timeout=15)


if __name__ == "__main__":
    demo()
