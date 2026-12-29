"""Review and approve an existing case through the public operations API."""
import argparse
import json
import os
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import Request, urlopen


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("case_id",nargs="?",help="omit to list cases by deadline")
    parser.add_argument("--url",default=os.getenv("DISPUTES_URL","http://127.0.0.1:8081"))
    args = parser.parse_args()
    base = args.url.rstrip("/") + "/cases"
    if not args.case_id:
        with urlopen(base,timeout=10) as response:
            for row in json.load(response):
                print(row["deadline"],row["state"],row["id"],sep="  ")
        return
    case_url = base + "/" + quote(args.case_id,safe="")
    with urlopen(case_url,timeout=10) as response:
        case = json.load(response)
    print("Case",case["id"],"·",case["state"],"· deadline",case["deadline"])
    packet = case["evidence"]
    print(json.dumps(packet,indent=2))
    for approval in case.get("approvals", []):
        print("Approval", approval["approved_at"], "by", approval["reviewer"], "· facts", len(approval["packet"]))
    if case.get("receipt"):
        print("Processor receipt", case["receipt"])
    if case.get("evidence_changed"):
        def versions(items):
            return {(f["kind"],f["entity"]):f["revision"] for f in items}
        old, current = versions(case["approved_evidence"]), versions(packet)
        for key in sorted(old.keys() | current.keys()):
            if old.get(key) != current.get(key):
                print(*key, "· revision", old.get(key, "absent"), "→", current.get(key, "absent"))
        if any(a["action"]=="FOLLOW_UP_REQUIRED" for a in case["audit"]):
            print("Follow up on later evidence. The dispatched packet remains fixed.")
        print("Evidence changed since approval. Previously approved packet:")
        print(json.dumps(case["approved_evidence"],indent=2))
    if case.get("delivery",{}).get("parked_reason"):
        print("Escalate to operator:",case["delivery"]["parked_reason"])
    if case["state"] != "OPEN":
        return
    missing = {"order","payment","delivery"} - {fact["kind"] for fact in packet}
    if missing:
        print("Awaiting evidence:",", ".join(sorted(missing)))
        return
    reviewer = input("Reviewer name (Enter to leave open): ").strip()
    if not reviewer or input("Type APPROVE to submit this packet: ").strip() != "APPROVE":
        return
    req = Request(case_url + "/approve",data=json.dumps(dict(reviewer=reviewer,evidence=packet)).encode(),
                  headers={"Content-Type":"application/json"})
    try:
        with urlopen(req,timeout=10) as result:
            print(json.load(result)["state"])
    except HTTPError as exc:
        raise SystemExit(f"Approval returned HTTP {exc.code}: {exc.read().decode()}") from exc


if __name__ == "__main__":
    main()
