#!/usr/bin/env python3
"""Exercise one refund competition, interrupted handoff and RocketMQ redelivery."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime
import importlib.util
import json
import os
from pathlib import Path
import re
import selectors
import subprocess


spec = importlib.util.spec_from_file_location("refund_events", Path(__file__).with_name("refund-events.py"))
events = importlib.util.module_from_spec(spec)
spec.loader.exec_module(events)
saga, lab = events.saga, events.lab


@contextmanager
def hold_order_row(order_no):
    # Only the fixture session owns this lock. The Java readers keep their ordinary snapshots.
    mysql = subprocess.Popen(
        ["docker", "exec", "-i", "ddd-mysql", "sh", "-c",
         'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec mysql -uroot -N -B --unbuffered "$1"',
         "fixture", lab.SCHEMAS["order"]],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
    )
    try:
        mysql.stdin.write(f"START TRANSACTION; SELECT order_no FROM t_order WHERE order_no='{order_no}' FOR UPDATE;\n")
        mysql.stdin.flush()
        with selectors.DefaultSelector() as ready:
            ready.register(mysql.stdout, selectors.EVENT_READ)
            assert ready.select(timeout=10) and mysql.stdout.readline().strip() == order_no
        yield
    finally:
        mysql.communicate("ROLLBACK;\n", timeout=10)
        assert mysql.returncode == 0


def waiting_versions():
    statements = lab.sql(f"""
        SELECT DISTINCT t.PROCESSLIST_ID,t.PROCESSLIST_INFO
        FROM performance_schema.data_lock_waits w
        JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
        JOIN performance_schema.threads t ON t.THREAD_ID=w.REQUESTING_THREAD_ID
        WHERE l.OBJECT_SCHEMA='{lab.SCHEMAS['order']}' AND l.OBJECT_NAME='t_order'
          AND t.PROCESSLIST_INFO LIKE 'UPDATE t_order %'
        """)
    versions = {}
    for statement in statements.splitlines():
        thread, sql = statement.split("\t", 1)
        match = re.search(r"\bAND\s+version\s*=\s*(\d+)", sql, re.IGNORECASE)
        assert match, sql
        versions[thread] = int(match.group(1))
    return versions


def amounts(order_no):
    view = saga.summary(order_no)
    return [view["inFlightAmount"], view["refundedAmount"]]


def paid_action_phase(action):
    return lab.sql(f"SELECT phase FROM t_refund_action WHERE action_id='{action}'", "payment")


def sent(refund):
    return events.wait(lambda: events.event(refund), lambda found: found and found[2] == "SENT", refund)


def run(port, modes, trace, _controls):
    saga.base.initialize()
    lab.sql("CREATE TABLE refund_ledger(action_id CHAR(36) PRIMARY KEY,report JSON NOT NULL)", "channel")
    events.rocket("updateTopic", "-c", "DefaultCluster", "-t", events.TOPIC)
    events.start_subscriber("sales", "AFTER_SALES")
    events.start_subscriber("finance", "FINANCE")
    events.start_order(port, worker=False)
    saga.start_payment(port)
    order_no, line = saga.purchase()

    def request(refund_no):
        return saga.command(order_no, line, refund_no)

    first = saga.saga_http(body=request("R1"), status=202)
    action1 = first["actionId"]
    modes[action1] = "dropAfterLedger"
    lab.stop("order")
    events.start_order(port)

    saga.stage(order_no, "R1", lambda progress: progress["lastError"] == "PAYMENT_RESULT_UNKNOWN")
    assert saga.ledger_count(action1, "REFUNDED") == 1 and paid_action_phase(action1) == "CHECKING"
    assert amounts(order_no) == [50, 0] and events.outbox_count() == 0
    assert lab.sql("SELECT refund_no,quantity FROM t_order_partial_refund", "order") == "R1\t1"
    duplicate = saga.saga_http(body=request("R1"), status=202)
    assert duplicate["actionId"] == action1 and amounts(order_no) == [50, 0]
    checkpoint1 = {"channelLedger": 1, "paymentPhase": "CHECKING", "orderPhase": duplicate["phase"],
                   "reservedQuantity": 1, "inFlightAndRefundedYuan": [50, 0],
                   "successOutboxRows": 0, "sameActionOnRetry": True}

    version = saga.version(order_no)
    with ThreadPoolExecutor(max_workers=2) as pool:
        with hold_order_row(order_no):
            r2 = pool.submit(saga.saga_http, body=request("R2"), status=202)
            first_waiter = events.wait(waiting_versions, lambda m: len(m) == 1, "R2 update blocked", seconds=6)
            r3 = pool.submit(saga.saga_http, body=request("R3"), status=422)
            both = events.wait(waiting_versions, lambda m: len(m) == 2, "both version updates blocked", seconds=6)
            assert set(first_waiter) < set(both) and list(both.values()) == [version, version]
            assert saga.version(order_no) == version
        action2 = r2.result()["actionId"]
        rejected = r3.result()
    saga.stage(order_no, "R2", lambda progress: progress["phase"] == "SUCCEEDED")
    assert rejected["message"] == "部分退款超过订单行数量", rejected
    saga.saga_http("?orderNo=" + order_no + "&refundNo=R3", status=404)
    assert lab.sql("SELECT refund_no,quantity FROM t_order_partial_refund ORDER BY refund_no", "order") == "R1\t1\nR2\t1"
    assert lab.sql("SELECT refund_no FROM t_refund_saga ORDER BY refund_no", "order") == "R1\nR2"
    assert lab.sql("SELECT refund_no FROM t_refund_action ORDER BY refund_no", "payment") == "R1\nR2"
    assert action2 != action1 and saga.ledger_count(action2, "REFUNDED") == 1
    assert amounts(order_no) == [50, 50] and events.event("R1") is None and events.outbox_count() == 1
    r2_event, raw2, _ = sent("R2")
    key2 = r2_event["eventId"]
    for role in events.GROUP:
        events.wait(lambda: events.effect_count(role, "R2"), lambda c: c == 1, role + " received R2 first")
        assert events.effect_count(role, "R1") == 0
    r2_messages = events.wait(lambda: events.broker_copies(key2), bool, "broker has first R2")
    checkpoint2 = {"bothUsedVersion": list(both.values()), "versionBeforeWrite": version,
                   "r2Status": 202, "r3Status": 422, "r3Problem": rejected,
                   "inFlightAndRefundedYuan": [50, 50], "successOutbox": ["R2"]}

    saga.kill("order")
    saga.kill("payment")
    saga.start_payment(port)
    events.start_order(port, accept_new=False)
    saga.saga_http(body=request("R4"), status=503)
    still_waiting = saga.lookup(order_no, "R1")
    assert still_waiting["actionId"] == action1 and still_waiting["phase"] == "WAITING_PAYMENT"
    assert amounts(order_no) == [50, 50] and events.event("R1") is None
    trace_before_resume = len(trace)
    modes[action1] = "success"
    current = saga.stage(order_no, "R1", lambda p: p["phase"] == "SUCCEEDED" or p["manualReview"])
    if current["manualReview"]:
        saga.resume_paused(order_no, "R1")
        current = saga.stage(order_no, "R1", lambda p: p["phase"] == "SUCCEEDED")
    assert current["actionId"] == action1 and paid_action_phase(action1) == "SUCCEEDED"
    assert ("GET", action1) in trace[trace_before_resume:] and trace.count(("POST", action1)) == 1
    assert saga.ledger_count(action1, "REFUNDED") == 1 and trace.count(("POST", action2)) == 1
    assert lab.sql("SELECT COUNT(*) FROM refund_ledger", "channel") == "2"
    assert amounts(order_no) == [0, 100] and events.outbox_count() == 2
    r1_event, _, _ = sent("R1")
    key1 = r1_event["eventId"]
    assert datetime.fromisoformat(r2_event["occurredAt"]) < datetime.fromisoformat(r1_event["occurredAt"])
    for role in events.GROUP:
        events.wait(lambda: events.effect_count(role, "R1"), lambda c: c == 1, role + " received R1 second")

    # Resend the stored row through the actual relay and Broker after both groups have committed R1.
    lab.sql(f"UPDATE t_outbox_event SET status='PENDING',next_retry_at=NOW(6) WHERE event_id='{key2}'", "order")
    assert sent("R2")[1] == raw2
    copies = events.wait(lambda: events.broker_copies(key2), lambda ids: bool(ids - r2_messages), "new R2 Broker message")
    recorded = {}
    for role, table in events.TABLE.items():
        events.wait(lambda: events.observe(role, key2, "Refund subscription committed"),
                    lambda logs: len(logs) >= 2, role + " observed R2 redelivery")
        rows = lab.sql(f"SELECT refund_no,amount_minor FROM {table} ORDER BY refund_no", role).splitlines()
        assert rows == ["R1\t5000", "R2\t5000"] and events.inbox_count(role, key1) == events.inbox_count(role, key2) == 1
        recorded[role] = {"amountMinor": {"R1": 5000, "R2": 5000}, "inboxRowsPerEvent": 1}
    assert all(event["orderNo"] == order_no and event["lineId"] == line
               and event["amountMinor"] == 5000 and event["schemaVersion"] == 1 for event in (r1_event, r2_event))
    return {
        "r1Unknown": checkpoint1,
        "lastUnitRace": checkpoint2,
        "resumed": {"newApplicationStatus": 503, "orderRestart": True, "paymentRestart": True,
                    "actionId": action1, "lookupAfterRestarts": True, "r1ChannelSubmissions": 1,
                    "r2ChannelSubmissions": 1, "r1LedgerRows": 1, "r2LedgerRows": 1,
                    "inFlightAndRefundedYuan": [0, 100], "firstPublicationOrder": [r2_event, r1_event]},
        "redelivery": {"eventId": key2, "sameBytes": True, "firstBrokerMessageIds": sorted(r2_messages),
                       "newBrokerMessageIds": sorted(copies - r2_messages), "subscriptions": recorded},
    }


if __name__ == "__main__":
    os.environ.setdefault("SPRING_DATASOURCE_USERNAME", "root")
    if "SPRING_DATASOURCE_PASSWORD" not in os.environ:
        os.environ["SPRING_DATASOURCE_PASSWORD"] = subprocess.check_output(
            ["docker", "exec", "ddd-mysql", "sh", "-c", 'printf %s "$MYSQL_ROOT_PASSWORD"'], text=True)
    try:
        with saga.channel_and_proxy() as runtime:
            print(json.dumps(run(*runtime), ensure_ascii=False, indent=2))
    finally:
        for role in list(lab.PROCESSES):
            lab.stop(role)
