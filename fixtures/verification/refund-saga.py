#!/usr/bin/env python3
"""Drive real ddd-mall processes; a MySQL-backed simulator controls the external refund window."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
from pathlib import Path
import secrets
import socket
from threading import Thread
import time
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlencode, urlsplit
from urllib.request import Request, urlopen


spec = importlib.util.spec_from_file_location("order_list", Path(__file__).with_name("order-list.py"))
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)
lab = base.lab
lab.PORTS.update(product=29181, inventory=29182, payment=29183, order=29184)
lab.SCHEMAS = {role: f"ddd24_{role}_{lab.RUN}" for role in lab.PORTS}
lab.SCHEMAS["channel"] = f"ddd24_channel_{lab.RUN}"
lab.TOPIC = f"payment-l24-{lab.RUN}"
base.ORDER_TOPIC = f"orders-l24-{lab.RUN}"
OPS = secrets.token_urlsafe()
HANDOFF = secrets.token_urlsafe()
USER_ID = 24001
SAGAS = "/internal/refund-sagas"


def await_value(read, predicate, description):
    deadline = time.monotonic() + 28
    while time.monotonic() < deadline:
        last = read()
        if predicate(last):
            return last
        time.sleep(0.12)
    raise AssertionError((description, last, str(lab.LOGS)))


@contextmanager
def channel_and_proxy():
    modes = {}
    trace = []
    controls = {"holdPaymentResults": False}

    class Handler(BaseHTTPRequestHandler):
        def incoming(self):
            if self.headers.get("Transfer-Encoding") != "chunked":
                return self.rfile.read(int(self.headers["Content-Length"]))
            chunks = []
            while size := int(self.rfile.readline().strip(), 16):
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)
            self.rfile.readline()
            return b"".join(chunks)

        def reply(self, payload, status=200):
            data = json.dumps(payload).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def drop_response(self):
            self.close_connection = True
            try:
                self.connection.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass

        def do_POST(self):
            raw = self.incoming()
            if self.path == "/internal/refund-actions/advance":
                target = f"http://127.0.0.1:{lab.PORTS['payment']}{self.path}"
                request = Request(target, data=raw, headers={"Content-Type": "application/json",
                                  "X-Refund-Handoff-Token": self.headers["X-Refund-Handoff-Token"]})
                try:
                    with urlopen(request, timeout=5) as response:
                        payload = json.load(response)
                except HTTPError as error:
                    self.reply({}, error.code)
                    return
                except OSError:
                    self.drop_response()
                    return
                if controls["holdPaymentResults"] and payload["outcome"] == "SUCCEEDED":
                    self.drop_response()
                    return
                self.reply(payload)
                return

            command = json.loads(raw)
            action = self.path.removeprefix("/refunds/")
            assert action == command["actionId"]
            trace.append(("POST", action))
            mode = modes.get(action, controls.get("defaultMode", "success"))
            if mode == "beforeLedger":
                self.drop_response()
                return
            status = "DECLINED" if mode == "reject" else "REFUNDED"
            payload = {"request": command, "status": status, "reference": f"receipt-{action}",
                       "finalNoRefund": status == "DECLINED"}
            # This unique channel action is committed before the network can fail.
            stored = json.dumps(payload, separators=(",", ":")).encode().hex()
            lab.sql(f"INSERT INTO refund_ledger(action_id,report) VALUES('{action}',CONVERT(UNHEX('{stored}') USING utf8mb4)) "
                    "ON DUPLICATE KEY UPDATE action_id=action_id", "channel")
            recorded = self.report(action)
            assert recorded["request"] == command, "same action used with different parameters"
            if mode == "dropAfterLedger":
                modes[action] = "hideLookup"
                self.drop_response()
                return
            self.reply(recorded)

        def report(self, action):
            raw = lab.sql(f"SELECT HEX(report) FROM refund_ledger WHERE action_id='{action}'", "channel")
            return json.loads(bytes.fromhex(raw)) if raw else None

        def do_GET(self):
            uri = urlsplit(self.path)
            action = uri.path.removeprefix("/refunds/")
            trace.append(("GET", action))
            payload = self.report(action)
            if modes.get(action) == "wrongReport" and payload:
                payload["request"]["amountMinor"] += 1
            elif modes.get(action) == "hideLookup":
                self.drop_response()
                return
            if payload is None:
                fields = parse_qs(uri.query)
                identity = {key: fields[key][0] for key in ("paymentNo", "channelTxnNo", "currency")}
                payload = {"request": {"actionId": action, "amountMinor": int(fields["amountMinor"][0]), **identity},
                           "status": "NOT_FOUND"}
            self.reply(payload)

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_address[1], modes, trace, controls
        finally:
            server.shutdown()
            thread.join()


def start_order(port, worker):
    lab.start("order", lab.jar("order"), "--spring.cloud.nacos.discovery.register-enabled=false",
              "--ddd.order.event-logger-enabled=false", "--ddd.payment.new-orders-enabled=true",
              "--ddd.payment.consumer-enabled=true", f"--ddd.payment.consumer-group=pay-l24-{lab.RUN}",
              f"--ddd.order.catalog-base-url=http://127.0.0.1:{lab.PORTS['product']}",
              "--ddd.outbox.relay-initial-delay-ms=100", "--ddd.outbox.relay-interval-ms=250",
              "--ddd.refund.start-enabled=true", f"--ddd.refund.worker-enabled={str(worker).lower()}",
              f"--ddd.refund.operations-token={OPS}", f"--ddd.refund.handoff-token={HANDOFF}",
              f"--ddd.refund.payment-base-url=http://127.0.0.1:{port}",
              "--ddd.refund.sweep-ms=150", "--ddd.refund.retry-delay-ms=3000", order_topic=base.ORDER_TOPIC)
    lab.ready("order", "/api/orders/saga-readiness", 404)


def start_payment(port):
    lab.start("payment", lab.jar("payment"), "--spring.cloud.nacos.discovery.register-enabled=false",
              f"--ddd.payment.order-base-url=http://127.0.0.1:{lab.PORTS['order']}",
              "--ddd.payment.relay-initial-delay-ms=100", "--ddd.payment.relay-interval-ms=250",
              f"--ddd.refund.channel-base-url=http://127.0.0.1:{port}", f"--ddd.refund.handoff-token={HANDOFF}")
    lab.ready("payment", "/api/payments/saga-readiness", 401)


def kill(role):
    process = lab.PROCESSES.pop(role)
    process.kill()
    process.wait(timeout=5)
    assert process.returncode == -9


def saga_http(path="", body=None, status=200, token=OPS):
    raw = json.dumps(body).encode() if body is not None else None
    request = Request(f"http://127.0.0.1:{lab.PORTS['order']}{SAGAS}{path}", data=raw,
                      headers={"Content-Type": "application/json", "X-Refund-Operations-Token": token})
    try:
        response = urlopen(request, timeout=12)
    except HTTPError as error:
        response = error
    with response:
        data = response.read()
        assert response.status == status, (path, response.status, status, data[:450])
        return json.loads(data)


def purchase():
    order = lab.http("order", "/api/orders", {"userId": USER_ID, "receiverName": "采购员",
                     "receiverPhone": "13800000000", "receiverAddress": "教学地址",
                     "items": [{"skuId": base.SKU, "quantity": 1, "purchaseRequestNo": "PR-A"},
                               {"skuId": base.SKU, "quantity": 2, "purchaseRequestNo": "PR-B"}]}, 201)["data"]
    number = order["orderNo"]
    payment = lab.create_payment(number)
    assert lab.callback(payment, number, f"captured-{payment}", amountMinor=15000)["result"] == "CONFIRMED"
    lab.wait_status(payment, "ACCEPTED")
    assert lab.http("order", f"/api/orders/{number}/shipment", {"operatedBy": "lesson24"})["data"]["status"] == "SHIPPED"
    return number, order["items"][1]["lineId"]


def command(order_no, line_id, refund_no, quantity=1):
    return {"orderNo": order_no, "lineId": line_id, "refundNo": refund_no, "quantity": quantity, "reason": "教学核验"}


def summary(order_no):
    orders = lab.http("order", f"/internal/order-list?userId={USER_ID}")["data"]["orders"]
    return next(order["refund"] for order in orders if order["orderNo"] == order_no)


def lookup(order_no, refund_no, resume=False):
    query = "?" + urlencode({"orderNo": order_no, "refundNo": refund_no})
    return saga_http("/resume" + query, {}) if resume else saga_http(query)


def stage(order_no, refund_no, predicate):
    return await_value(lambda: lookup(order_no, refund_no), predicate, refund_no)


def resume_paused(order_no, refund_no):
    return await_value(lambda: lookup(order_no, refund_no, resume=True),
                       lambda state: not state["manualReview"], f"rearm {refund_no}")


def ledger_count(action, status):
    return int(lab.sql(f"SELECT COUNT(*) FROM refund_ledger WHERE action_id='{action}' "
                       f"AND JSON_UNQUOTE(JSON_EXTRACT(report,'$.status'))='{status}'", "channel"))


def version(order_no):
    return int(lab.sql(f"SELECT version FROM t_order WHERE order_no='{order_no}'", "order"))


def inventory_fingerprint():
    return lab.sql("SELECT reservation_no,state FROM t_inventory_reservation ORDER BY reservation_no;"
                   "SELECT COUNT(*) FROM t_inventory_operation; SELECT COUNT(*) FROM t_inventory_log", "inventory")


def run(port, modes, trace, controls):
    base.initialize()
    lab.sql(f"UPDATE t_inventory SET total_stock=30,available_stock=30 WHERE sku_code='SKU-{base.SKU}'", "inventory")
    lab.sql("CREATE TABLE refund_ledger(action_id CHAR(36) PRIMARY KEY,report JSON NOT NULL)", "channel")
    start_order(port, False)
    start_payment(port)
    order_a, line_a = purchase()
    order_b, line_b = purchase()
    order_c, line_c = purchase()
    await_value(lambda: lab.sql("SELECT COUNT(*) FROM t_inventory_reservation WHERE state='CONFIRMED'", "inventory"),
                lambda count: count == "6", "original shipments completed")
    stock_before = inventory_fingerprint()

    r1 = command(order_a, line_a, "R1")
    saga_http(body=r1, status=401, token="invalid")
    lab.sql("CREATE TRIGGER fail_saga_insert BEFORE INSERT ON t_refund_saga FOR EACH ROW "
            "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture: saga insert rejected'", "order")
    try:
        saga_http(body=r1, status=500)
        assert lab.sql("SELECT COUNT(*) FROM t_order_partial_refund", "order") == "0"
        assert lab.sql("SELECT COUNT(*) FROM t_refund_saga", "order") == "0"
    finally:
        lab.sql("DROP TRIGGER fail_saga_insert", "order")

    with ThreadPoolExecutor(2) as pool:
        first, duplicate = list(pool.map(lambda _: saga_http(body=r1, status=202), range(2)))
    assert first == duplicate
    action_a = first["actionId"]
    saga_http(body=command(order_a, line_a, "R1", 2), status=422)
    saga_http(body=command(order_a, line_a, "exceeds-PR-B", 2), status=422)
    assert summary(order_a)["inFlightAmount"] == 50

    action_b = saga_http(body=command(order_b, line_b, "R2"), status=202)["actionId"]
    action_c = saga_http(body=command(order_c, line_c, "R3"), status=202)["actionId"]
    modes.update({action_a: "dropAfterLedger", action_b: "reject", action_c: "beforeLedger"})
    controls["holdPaymentResults"] = True
    lab.sql("CREATE TRIGGER fail_compensation BEFORE UPDATE ON t_order_partial_refund FOR EACH ROW "
            "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture: compensation unavailable'", "order")
    lab.stop("order")
    start_order(port, True)

    await_value(lambda: ledger_count(action_a, "REFUNDED"), lambda count: count == 1, "channel commit")
    stage(order_a, "R1", lambda s: s["lastError"] == "PAYMENT_RESULT_UNKNOWN")
    assert lab.sql(f"SELECT phase FROM t_refund_action WHERE action_id='{action_a}'", "payment") == "CHECKING"
    await_value(lambda: lab.sql(f"SELECT phase FROM t_refund_action WHERE action_id='{action_c}'", "payment"),
                lambda phase: phase == "CHECKING" and ("POST", action_c) in trace, "before channel ledger")
    assert ledger_count(action_c, "REFUNDED") == 0
    kill("payment")
    modes[action_a] = modes[action_c] = "success"
    start_payment(port)

    def payment_phase_after_restart():
        phase = lab.sql(f"SELECT phase FROM t_refund_action WHERE action_id='{action_a}'", "payment")
        current = lookup(order_a, "R1")
        if phase != "SUCCEEDED" and current["manualReview"]:
            resume_paused(order_a, "R1")
        return phase

    await_value(payment_phase_after_restart, lambda phase: phase == "SUCCEEDED", "payment recovered by original lookup")
    assert ("GET", action_a) in trace and trace.count(("POST", action_a)) == 1
    assert lookup(order_a, "R1")["phase"] == "WAITING_PAYMENT"
    assert summary(order_a)["inFlightAmount"] == 50

    failure = stage(order_b, "R2", lambda s: s["phase"] == "RELEASE_QUOTA" and s["lastError"] == "STEP_FAILED")
    assert summary(order_b)["inFlightAmount"] == 50
    saga_http(body=command(order_b, line_b, "blocked-by-R2", 2), status=422)
    paused = stage(order_b, "R2", lambda s: s["manualReview"] and s["lastError"] == "STEP_FAILED")
    assert paused["attempts"] == 3 and paused["phase"] == "RELEASE_QUOTA"
    before_release = version(order_b)

    kill("order")
    lab.sql("DROP TRIGGER fail_compensation", "order")
    controls["holdPaymentResults"] = False
    start_order(port, True)
    assert lookup(order_b, "R2")["manualReview"] and summary(order_b)["inFlightAmount"] == 50

    def completed(order, refund, phase):
        state = stage(order, refund, lambda s: s["phase"] == phase or s["manualReview"])
        if state["manualReview"]:
            # Persisted budget survives restart; operator only re-arms the original stage.
            resume_paused(order, refund)
            state = stage(order, refund, lambda s: s["phase"] == phase)
        assert state["phase"] == phase
        return state

    done_a = completed(order_a, "R1", "SUCCEEDED")
    done_b = completed(order_b, "R2", "REJECTED")
    done_c = completed(order_c, "R3", "SUCCEEDED")
    assert done_a["actionId"] == action_a and done_b["evidence"] == failure["evidence"]
    assert done_c["actionId"] == action_c and ("GET", action_c) in trace
    assert summary(order_a)["refundedAmount"] == 50 and summary(order_a)["inFlightAmount"] == 0
    assert summary(order_b)["inFlightAmount"] == 0 and summary(order_b)["refundedAmount"] == 0
    assert saga_http(body=command(order_b, line_b, "R2"), status=202) == done_b
    assert lookup(order_b, "R2", resume=True) == done_b and version(order_b) == before_release + 1
    assert trace.count(("POST", action_a)) == 1 and ledger_count(action_a, "REFUNDED") == 1
    assert ledger_count(action_c, "REFUNDED") == 1 and ledger_count(action_b, "REFUNDED") == 0
    assert trace.count(("POST", action_b)) == 1
    assert lab.http("order", f"/api/orders/{order_b}")["data"]["status"] == "SHIPPED"
    assert inventory_fingerprint() == stock_before

    order_d, line_d = purchase()
    refund_d = "R4/改金额"
    controls["defaultMode"] = "dropAfterLedger"
    action_d = saga_http(body=command(order_d, line_d, refund_d), status=202)["actionId"]
    stage(order_d, refund_d, lambda s: s["lastError"] == "PAYMENT_RESULT_UNKNOWN")
    modes[action_d] = "wrongReport"
    invalid = stage(order_d, refund_d, lambda s: s["lastError"] == "PAYMENT_RESULT_REVIEW")
    assert invalid["manualReview"] and invalid["phase"] == "WAITING_PAYMENT"
    assert summary(order_d)["inFlightAmount"] == 50 and trace.count(("POST", action_d)) == 1
    modes[action_d] = "success"
    assert completed(order_d, refund_d, "SUCCEEDED")["actionId"] == action_d
    assert ledger_count(action_d, "REFUNDED") == 1 and trace.count(("POST", action_d)) == 1
    return {
        "registration": {"atomicRollback": True, "sameActionOnConcurrentRetry": True, "changedArgumentsRejected": True},
        "lostResponse": {"channelRefunds": 1, "channelSubmissions": 1, "queriedOriginal": True,
                         "paymentRestart": True, "orderRestart": True, "afterHandoff": "SUCCEEDED", "refundedAmount": 50},
        "beforeChannelLedger": {"queriedOriginal": True, "sameActionResubmitted": True, "channelRefunds": 1},
        "compensation": {"pendingWhenWriteFailed": failure["phase"], "occupiedAmountWhenFailed": 50,
                         "afterRetry": done_b["phase"], "releasedExactlyOnce": True, "retainedOriginalEvidence": True,
                         "manualAfterAttempts": 3, "inventoryUnchanged": True},
        "wrongChannelAmount": {"preservedInFlight": True, "manualReview": True, "resumedOriginal": True},
    }


if __name__ == "__main__":
    try:
        with channel_and_proxy() as fixture:
            print(json.dumps(run(*fixture), ensure_ascii=False, indent=2))
    finally:
        for role in list(lab.PROCESSES):
            lab.stop(role)
