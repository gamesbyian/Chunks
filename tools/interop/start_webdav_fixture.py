"""Run an authenticated real WebDAV server over disposable loopback storage."""

import os
from pathlib import Path

from cheroot.wsgi import Server
from wsgidav.wsgidav_app import WsgiDAVApp


if __name__ == "__main__":
    root = Path(os.environ["CHUNKS_WEBDAV_LOCAL_ROOT"])
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    mirror = root.with_name(root.name + "-mirror")
    mirror.mkdir(mode=0o700, exist_ok=True)
    batch = root.with_name(root.name + "-batch")
    batch.mkdir(mode=0o700, exist_ok=True)
    app = WsgiDAVApp({
        "provider_mapping": {"/collection": str(root), "/mirror": str(mirror), "/batch": str(batch)},
        "http_authenticator": {
            "domain_controller": "wsgidav.dc.simple_dc.SimpleDomainController",
            "accept_basic": True,
            "accept_digest": False,
            "default_to_digest": False,
        },
        "simple_dc": {"user_mapping": {"*": {"fixture": {
            "password": os.environ["CHUNKS_WEBDAV_KEY"], "roles": ["editor"],
        }, "receiver": {
            "password": "second-" + os.environ["CHUNKS_WEBDAV_KEY"], "roles": ["editor"],
        }}}},
        "verbose": 0,
    })
    witness = os.environ.get("CHUNKS_WEBDAV_WITNESS")

    def record_request(environ, start_response):
        if environ.get("HTTP_AUTHORIZATION"):
            with open(witness, "a", encoding="ascii") as log:
                print(environ["REQUEST_METHOD"], environ["PATH_INFO"], environ.get("HTTP_RANGE", environ.get("HTTP_IF_NONE_MATCH", "-")), file=log)
        return app(environ, start_response)

    Server(("127.0.0.1", 20896), record_request if witness else app).start()
