"""Run on a disposable database. Reject stale approvals, then test a permanent conflict."""
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import subprocess
import threading
from uuid import uuid4
from demo import api, BASE, JAR, until

seen = []
class RefusingProcessor(BaseHTTPRequestHandler):
    def do_POST(self):
        seen.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_error(409)
    def log_message(self, *args):
        pass


def run():
    key = uuid4().hex
    path = "/cases/" + key
    def event(kind, entity, **body):
        return api("/events", dict(eventId=uuid4().hex, kind=kind, entity=entity, payment=key, revision=1, body=body))
    children = []
    def launch(*args):
        child = subprocess.Popen(["java","-jar",str(JAR),*args],stdout=subprocess.DEVNULL)
        children.append(child)
        return child
    with ThreadingHTTPServer(("127.0.0.1",0), RefusingProcessor) as mock:
        threading.Thread(target=mock.serve_forever,daemon=True).start()
        try:
            launch("--worker.enabled=false")
            until(lambda: api("/cases") is not None)
            event("dispute",key,deadline=(datetime.now(timezone.utc)+timedelta(minutes=5)).isoformat())
            event("payment",key,status="captured",amountMinor=8000,currency="INR")
            event("order","order-"+key,description="Service")
            event("delivery","delivery-"+key,proof="Signed")
            old = api(path)["evidence"]
            api(path+"/approve",dict(reviewer="first", evidence=old))
            event("refund","refund-"+key,status="settled",amountMinor=1200,currency="INR")
            launch("--spring.main.web-application-type=none", "--worker.enabled=true",
                   "--processor.url=http://127.0.0.1:"+str(mock.server_port))
            until(lambda:api(path)["state"]=="OPEN")
            changed=api(path)
            assert changed["approved_evidence"]==old and changed["evidence_changed"] and not seen
            api(path+"/approve",dict(reviewer="second", evidence=changed["evidence"]))
            until(lambda:api(path).get("delivery",{}).get("parked_reason")=="Processor HTTP 409")
            detail=api(path)
            assert [a["packet"] for a in detail["approvals"]]==[old,changed["evidence"]]
            assert seen==[changed["evidence"]] and detail["delivery"]["attempts"]==1
            print(json.dumps(dict(facts_before=len(old),facts_after=len(seen[0]),sent_packets=len(seen),
                                  history=[a["action"] for a in detail["audit"]]),indent=2))
        finally:
            for proc in reversed(children):
                proc.terminate()
                proc.wait(15)
            mock.shutdown()


if __name__=="__main__":
    run()
