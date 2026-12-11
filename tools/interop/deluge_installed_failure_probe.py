"""Report only authenticated state categories from the disposable CI Deluge endpoints."""

import http.client
import http.cookiejar
import json
import os
import re
import socket
import sys
import urllib.request
from pathlib import Path


EXPECTED_DAEMON = "c0ffee00c0ffee00c0ffee00c0ffee00"
INVALID_RESPONSE = (OSError, ValueError, TypeError, RecursionError, http.client.HTTPException)
DAEMON_EXIT = re.compile(rb"CHUNKS_DELUGE_PROCESS: fixture=de exit_status=([0-9]{1,3})")


def daemon_socket_state():
    try:
        with socket.create_connection(("127.0.0.1", 58946), timeout=2):
            return "CONNECTED"
    except ConnectionRefusedError:
        return "REFUSED"
    except OSError:
        return "UNAVAILABLE"


def daemon_exit_state(process_log: Path) -> str:
    # The supervisor appends its marker after the child exits. Read only a
    # bounded tail and never forward raw tracebacks or nearby fixture values.
    try:
        with process_log.open("rb") as log:
            end = log.seek(0, os.SEEK_END)
            offset = max(0, end - 4096)
            log.seek(offset)
            tail = log.read(end - offset)
    except OSError:
        return "UNOBSERVED"
    if offset:
        tail = tail.partition(b"\n")[2]
    statuses = []
    for line in tail.splitlines():
        match = DAEMON_EXIT.fullmatch(line)
        if match:
            status = int(match[1])
            if status <= 255:
                statuses.append(status)
    if not statuses:
        return "UNOBSERVED"
    if len(statuses) != 1:
        return "AMBIGUOUS"
    return str(statuses[0])


class RefuseRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def probe(port):
    # Both endpoints are runner-owned loopback fixtures. Bypass any environment proxy.
    endpoint = f"http://127.0.0.1:{port}/json"
    opener = urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()),
        RefuseRedirects(),
    )

    def rpc(method, params):
        request = urllib.request.Request(
            endpoint,
            data=json.dumps({"method": method, "params": params, "id": 1}).encode(),
            headers={"Content-Type": "application/json"},
        )
        with opener.open(request, timeout=2) as response:
            raw = response.read(16_385)
        if len(raw) > 16_384:
            raise ValueError("oversized fixture reply")
        reply = json.loads(raw)
        if (not isinstance(reply, dict) or type(reply.get("id")) is not int or
                reply["id"] != 1 or reply.get("error") is not None):
            raise ValueError("invalid fixture reply")
        return reply.get("result")

    try:
        if rpc("auth.login", ["deluge"]) is not True:
            return "LOGIN_REFUSED", "UNKNOWN"
        roster = rpc("web.get_hosts", [])
        if not isinstance(roster, list) or len(roster) != 1 or not isinstance(roster[0], list) or not roster[0]:
            return "ROSTER_NOT_SINGLE", "UNKNOWN"
        if roster[0][0] != EXPECTED_DAEMON:
            return "EXPECTED_HOST_MISSING", "UNKNOWN"
        status = rpc("web.get_host_status", [EXPECTED_DAEMON])
        if (not isinstance(status, list) or len(status) < 2 or
                status[0] != EXPECTED_DAEMON or not isinstance(status[1], str)):
            return "STATUS_INVALID", "UNKNOWN"
        hosts = {"online": "ONLINE", "connected": "CONNECTED", "offline": "OFFLINE"}
        state = hosts.get(status[1].lower(), "UNRECOGNIZED")
    except INVALID_RESPONSE:
        return "RPC_UNAVAILABLE", "UNKNOWN"

    try:
        connected = rpc("web.connected", [])
        slot = "CONNECTED" if connected is True else "DISCONNECTED" if connected is False else "UNKNOWN"
        return state, slot
    except INVALID_RESPONSE:
        return state, "UNKNOWN"


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) == 2 and sys.argv[1] in ("positive", "fault") else "unknown"
    direct, direct_slot = probe(18112)
    relay, relay_slot = probe(18212)
    runner_temp = os.environ.get("RUNNER_TEMP")
    daemon_exit = daemon_exit_state(Path(runner_temp) / "interop/de-process.log") if runner_temp else "UNOBSERVED"
    print(f"CHUNKS_DELUGE_FAILURE_PROBE mode={mode} direct={direct} directSlot={direct_slot} "
          f"relay={relay} relaySlot={relay_slot} daemonSocket={daemon_socket_state()} daemonExit={daemon_exit}")
