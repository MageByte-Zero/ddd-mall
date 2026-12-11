#!/usr/bin/env python3
"""Exercise the published refund fact with two real Java consumers and the DDD stack."""

import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4

spec = importlib.util.spec_from_file_location("refund_saga", Path(__file__).with_name("refund-saga.py"))
saga = importlib.util.module_from_spec(spec)
spec.loader.exec_module(saga)
lab = saga.lab
lab.PORTS.update(product=29281, inventory=29282, payment=29283, order=29284, sales=29285, finance=29286)
lab.SCHEMAS = {role: f"ddd25_{role}_{lab.RUN}" for role in (*lab.PORTS, "channel")}
lab.TOPIC = f"payment-l25-{lab.RUN}"
saga.base.ORDER_TOPIC = f"orders-l25-{lab.RUN}"
TOPIC = f"refunds-l25-{lab.RUN}"
TYPE = "OrderPartialRefundCompleted"
TOKEN = secrets.token_urlsafe()
GROUP = {role: f"refund-{role}-l25-{lab.RUN}" for role in ("sales", "finance")}
TABLE = {"sales": "t_refund_notification_task", "finance": "t_refund_reconciliation_item"}


def wait(read, predicate, description, seconds=35):
    deadline = time.monotonic() + seconds
    last = None
    while time.monotonic() < deadline:
        last = read()
        if predicate(last):
            return last
        time.sleep(0.2)
    raise AssertionError((description, str(last)[:400], str(lab.LOGS)))


def rocket(command, *args, check=True):
    result = subprocess.run(["docker", "exec", "ddd-rocketmq-broker", "sh", "mqadmin", command,
                             "-n", "rocketmq-namesrv:9876", *args],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=20)
    if check and result.returncode:
        raise AssertionError((command, result.stdout[-1800:]))
    return result.stdout


def start_order(port, *, accept_new=True, worker=True):
    lab.start("order", lab.jar("order"), "--spring.cloud.nacos.discovery.register-enabled=false",
              "--ddd.order.event-logger-enabled=false", "--ddd.payment.new-orders-enabled=true",
              "--ddd.payment.consumer-enabled=true", f"--ddd.payment.consumer-group=pay-l25-{lab.RUN}",
              f"--ddd.order.catalog-base-url=http://127.0.0.1:{lab.PORTS['product']}",
              "--ddd.outbox.relay-initial-delay-ms=100", "--ddd.outbox.relay-interval-ms=800",
              f"--ddd.refund.start-enabled={str(accept_new).lower()}",
              f"--ddd.refund.worker-enabled={str(worker).lower()}",
              f"--ddd.refund.operations-token={saga.OPS}", f"--ddd.refund.handoff-token={saga.HANDOFF}",
              f"--ddd.refund.payment-base-url=http://127.0.0.1:{port}",
              "--ddd.refund.sweep-ms=200", "--ddd.refund.retry-delay-ms=3000",
              f"--ddd.refund.events-topic={TOPIC}", order_topic=saga.base.ORDER_TOPIC)
    lab.ready("order", "/api/orders/refund-events-readiness", 404)


def start_subscriber(role, subscription):
    lab.start(role, lab.jar("refund-subscriber"), f"--ddd.refund.subscription-role={subscription}",
              f"--ddd.refund.consumer-group={GROUP[role]}", f"--ddd.refund.events-topic={TOPIC}",
              f"--ddd.refund.replay-token={TOKEN}", "--ddd.refund.max-reconsume-times=1")
    lab.ready(role, "/internal/refund-events/readiness", 404)


def outbox_count():
    return int(lab.sql(f"SELECT COUNT(*) FROM t_outbox_event WHERE event_type='{TYPE}'", "order"))


def event(refund_no):
    result = lab.sql(f"SELECT HEX(payload),status FROM t_outbox_event WHERE event_type='{TYPE}' "
                     f"AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.refundNo'))='{refund_no}'", "order")
    if not result:
        return None
    payload, status = result.split()
    body = bytes.fromhex(payload)
    return json.loads(body), body, status


def effect_count(role, refund_no=None):
    clause = "" if refund_no is None else f"WHERE refund_no='{refund_no}'"
    return int(lab.sql(f"SELECT COUNT(*) FROM {TABLE[role]} {clause}", role))


def inbox_count(role, event_id=None):
    clause = "" if event_id is None else f"WHERE event_id='{event_id}'"
    return int(lab.sql(f"SELECT COUNT(*) FROM t_refund_inbox {clause}", role))


def observe(role, event_id, message, retry=None):
    logs = "\n".join(path.read_text(errors="replace") for path in lab.LOGS.glob(role + "-*.log"))
    lines = [line for line in logs.splitlines() if message in line and f"eventId={event_id} " in line]
    return [line for line in lines if retry is None or f"retry={retry}" in line]


def fail_finance_write():
    lab.sql("CREATE TRIGGER fail_refund_finance BEFORE INSERT ON t_refund_reconciliation_item FOR EACH ROW "
            "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture: reconciliation unavailable'", "finance")


def repair_finance_write():
    lab.sql("DROP TRIGGER fail_refund_finance", "finance")


def replay(role, key, payload, expected=204, token=TOKEN):
    req = Request(f"http://127.0.0.1:{lab.PORTS[role]}/internal/refund-events/replay",
                  data=payload, headers={"Content-Type": "application/json", "X-Event-Id": key,
                                         "X-Refund-Replay-Token": token})
    try:
        response = urlopen(req, timeout=10)
    except HTTPError as error:
        response = error
    with response:
        body = response.read()
        assert response.status == expected, (role, response.status, expected, body[:350])


def broker_copies(event_id):
    records = rocket("queryMsgByKey", "-t", TOPIC, "-k", event_id, check=False)
    return set(re.findall(r"(?m)^\s*([0-9A-F]{32,64})\s+", records))


def dead_letter_body(group, event_id):
    topic = "%DLQ%" + group
    # NameServer may not report the per-group DLQ until the retry budget is spent.
    detail = rocket("printMsg", "-t", topic, "-d", "true", "-c", "UTF-8", check=False)
    for line in detail.splitlines():
        start = line.find('{"eventId":')
        if start < 0:
            continue
        excerpt = line[start:]
        try:
            value, end = json.JSONDecoder().raw_decode(excerpt)
        except json.JSONDecodeError:
            continue
        if value.get("eventId") == event_id:
            return excerpt[:end].encode()
    return None


def run(port, modes, trace, controls):
    saga.base.initialize()
    lab.sql("CREATE TABLE refund_ledger(action_id CHAR(36) PRIMARY KEY,report JSON NOT NULL)", "channel")
    rocket("updateTopic", "-c", "DefaultCluster", "-t", TOPIC)
    start_subscriber("sales", "AFTER_SALES")
    start_subscriber("finance", "FINANCE")
    start_order(port)
    saga.start_payment(port)
    order_no, line = saga.purchase()
    wait(lambda: lab.sql("SELECT COUNT(*) FROM t_inventory_reservation WHERE state='CONFIRMED'", "inventory"),
         lambda count: count == "2", "original shipment")

    controls["holdPaymentResults"] = True
    r1 = saga.command(order_no, line, "R1")
    action = saga.saga_http(body=r1, status=202)["actionId"]
    wait(lambda: lab.sql(f"SELECT phase FROM t_refund_action WHERE action_id='{action}'", "payment"),
         lambda phase: phase == "SUCCEEDED", "payment has the result")
    assert saga.lookup(order_no, "R1")["phase"] == "WAITING_PAYMENT"
    assert outbox_count() == 0

    lab.sql(f"ALTER TABLE t_outbox_event ADD CONSTRAINT deny_new_refund_event CHECK (event_type <> '{TYPE}')", "order")
    fail_finance_write()
    controls["holdPaymentResults"] = False
    if saga.lookup(order_no, "R1")["manualReview"]:
        saga.resume_paused(order_no, "R1")
    saga.stage(order_no, "R1", lambda status: status["phase"] == "RECORD_SUCCESS" and status["lastError"] == "STEP_FAILED")
    assert outbox_count() == 0 and saga.summary(order_no)["inFlightAmount"] == 50
    lab.sql("ALTER TABLE t_outbox_event DROP CHECK deny_new_refund_event", "order")
    if saga.lookup(order_no, "R1")["manualReview"]:
        saga.resume_paused(order_no, "R1")
    first, raw, _ = wait(lambda: event("R1"), lambda row: row and row[2] == "SENT", "published R1")
    assert first == {"eventId": first["eventId"], "eventType": TYPE, "schemaVersion": 1,
                     "occurredAt": first["occurredAt"], "orderNo": order_no, "refundNo": "R1",
                     "lineId": line, "amountMinor": 5000, "currency": "CNY"}
    assert first["occurredAt"].endswith("Z")
    saga.stage(order_no, "R1", lambda info: info["phase"] == "SUCCEEDED")
    assert saga.saga_http(body=r1, status=202)["actionId"] == action and outbox_count() == 1
    wait(lambda: effect_count("sales", "R1"), lambda count: count == 1, "sales committed independently")
    key1 = first["eventId"]
    wait(lambda: observe("finance", key1, "Refund subscription failed", 0), bool, "finance first attempt failed")
    assert effect_count("finance", "R1") == inbox_count("finance", key1) == 0
    repair_finance_write()
    wait(lambda: observe("finance", key1, "Refund subscription committed", 1), bool, "finance broker retry")
    assert effect_count("finance", "R1") == inbox_count("finance", key1) == 1

    # Recreate the send-before-SENT window for the already delivered row in the isolated schema.
    lab.sql(f"UPDATE t_outbox_event SET status='PENDING', next_retry_at=TIMESTAMPADD(SECOND,3,NOW(6)) "
            f"WHERE event_id='{key1}'; "
            f"ALTER TABLE t_outbox_event ADD CONSTRAINT deny_refund_sent CHECK (event_type <> '{TYPE}' OR status <> 'SENT')",
            "order")
    try:
        copies = wait(lambda: broker_copies(key1), lambda ids: len(ids) >= 2, "broker holds a second message ID")
        assert event("R1")[1:] == (raw, "PENDING")
    finally:
        lab.sql("ALTER TABLE t_outbox_event DROP CHECK deny_refund_sent", "order")
    wait(lambda: event("R1"), lambda row: row[2] == "SENT", "mark recovered")
    for role in GROUP:
        wait(lambda: observe(role, key1, "Refund subscription committed"), lambda logs: len(logs) >= 2,
             role + " observed duplicates")
        assert effect_count(role, "R1") == inbox_count(role, key1) == 1

    fail_finance_write()
    controls["holdPaymentResults"] = True
    r2 = saga.saga_http(body=saga.command(order_no, line, "R2"), status=202)
    wait(lambda: lab.sql(f"SELECT phase FROM t_refund_action WHERE action_id='{r2['actionId']}'", "payment"),
         lambda phase: phase == "SUCCEEDED", "payment confirmed R2 before order records it")
    before_recording = {
        "httpStatus": 202, "paymentPhase": "SUCCEEDED",
        "orderPhase": saga.lookup(order_no, "R2")["phase"], "outboxR2": event("R2"),
    }
    assert before_recording["orderPhase"] == "WAITING_PAYMENT"
    assert before_recording["outboxR2"] is None, ("R2 published before order recording", before_recording)
    controls["holdPaymentResults"] = False
    if saga.lookup(order_no, "R2")["manualReview"]:
        saga.resume_paused(order_no, "R2")
    second, raw2, _ = wait(lambda: event("R2"), lambda row: row and row[2] == "SENT", "published legal R2")
    assert second["eventId"] != key1 and second["lineId"] == first["lineId"]
    wait(lambda: effect_count("sales", "R2"), lambda count: count == 1, "sales processes R2")
    key2 = second["eventId"]
    wait(lambda: observe("finance", key2, "Refund subscription failed", 1), bool, "finance retries R2", seconds=40)
    dead = wait(lambda: dead_letter_body(GROUP["finance"], key2), bool, "finance DLQ", seconds=45)
    assert dead == raw2 and inbox_count("finance", key2) == effect_count("finance", "R2") == 0
    assert not dead_letter_body(GROUP["sales"], key2)
    repair_finance_write()
    replay("finance", key2, dead, expected=401, token="wrong")
    replay("finance", key2, dead)
    replay("finance", key2, dead)
    assert effect_count("finance", "R2") == inbox_count("finance", key2) == 1
    assert effect_count("sales", "R2") == inbox_count("sales", key2) == 1
    amounts = {role: [int(amount) for amount in lab.sql(
        f"SELECT amount_minor FROM {TABLE[role]} ORDER BY refund_no", role).splitlines()] for role in GROUP}
    semantic_result = {"beforeRecording": before_recording, "publishedR2": second,
                       "summaryRefunded": saga.summary(order_no)["refundedAmount"],
                       "subscriberAmountsMinor": amounts,
                       "financeRecoveryHttpStatus": 204, "dlqPayloadMatches": dead == raw2}
    assert second["amountMinor"] == 5000 and amounts == {"sales": [5000, 5000], "finance": [5000, 5000]}, (
        "R2 must publish and record the amount of this application (5000 fen)", semantic_result)
    assert semantic_result["summaryRefunded"] == 100, semantic_result

    changed = {**second, "amountMinor": 5001}
    replay("finance", key2, json.dumps(changed).encode(), 409)
    new_key = str(uuid4())
    replay("finance", new_key, json.dumps({**changed, "eventId": new_key}).encode(), 409)
    replay("finance", new_key, json.dumps({**second, "eventId": new_key, "schemaVersion": 2}).encode(), 422)
    missing = {**second, "eventId": new_key}
    del missing["lineId"]
    replay("finance", new_key, json.dumps(missing).encode(), 422)
    assert inbox_count("finance", new_key) == 0
    replay("finance", new_key, json.dumps({**second, "eventId": new_key, "optionalAddedField": "v1"}).encode())
    assert inbox_count("finance", new_key) == 1 and effect_count("finance") == 2
    assert effect_count("sales") == 2 and outbox_count() == 2

    # The remaining line has capacity, but a final channel refusal still emits no completion event.
    left_line = lab.http("order", f"/api/orders/{order_no}")["data"]["items"][0]["lineId"]
    controls["defaultMode"] = "reject"
    saga.saga_http(body=saga.command(order_no, left_line, "R3"), status=202)
    saga.stage(order_no, "R3", lambda progress: progress["phase"] == "REJECTED")
    assert outbox_count() == 2 and event("R3") is None
    assert trace.count(("POST", action)) == 1

    return {
        "publication": {"beforeOrderRecording": 0, "afterRecordingRollback": 0, "afterR1Commit": 1,
                        "afterFinalRefusal": 0},
        "independentGroups": {"salesCommittedWhileFinanceFailed": True, "financeInboxRolledBack": True,
                              "financeBrokerRetry": 1},
        "producerRedelivery": {"distinctBrokerMessageIdsAtLeast": len(copies), "sameEventAndPayload": True,
                               "effectsPerRoleForR1": 1},
        "deadLetterRecovery": {"financeDlq": True, "salesDlq": False, "originalPayloadMatches": True,
                               "financeRecoveryReplayEffects": 1},
        "legalR2": {"sameOrderAndLine": True, "effectRowsPerRole": 2},
        "semanticContract": semantic_result,
        "contractChecks": {"changedPayloadRejected": True, "businessConflictRejected": True,
                           "unsupportedVersionRejected": True, "missingFieldRejected": True,
                           "v1OptionalAdditionAccepted": True},
    }


if __name__ == "__main__":
    os.environ.setdefault("SPRING_DATASOURCE_USERNAME", "root")
    if "SPRING_DATASOURCE_PASSWORD" not in os.environ:
        os.environ["SPRING_DATASOURCE_PASSWORD"] = subprocess.check_output(
            ["docker", "exec", "ddd-mysql", "sh", "-c", 'printf %s "$MYSQL_ROOT_PASSWORD"'], text=True)
    try:
        with saga.channel_and_proxy() as fixture:
            print(json.dumps(run(*fixture), ensure_ascii=False, indent=2))
    finally:
        for role in list(lab.PROCESSES):
            lab.stop(role)
