"""Report only authenticated state categories from the disposable CI Deluge endpoints."""

import http.client
import http.cookiejar
import json
import sys
import urllib.request


EXPECTED_DAEMON = "c0ffee00c0ffee00c0ffee00c0ffee00"
INVALID_RESPONSE = (OSError, ValueError, TypeError, RecursionError, http.client.HTTPException)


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
    print(f"CHUNKS_DELUGE_FAILURE_PROBE mode={mode} direct={direct} directSlot={direct_slot} "
          f"relay={relay} relaySlot={relay_slot}")
