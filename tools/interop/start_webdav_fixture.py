"""Run an authenticated real WebDAV server over disposable loopback storage."""

import os
from pathlib import Path

from cheroot.wsgi import Server
from wsgidav.wsgidav_app import WsgiDAVApp


if __name__ == "__main__":
    root = Path(os.environ["CHUNKS_WEBDAV_LOCAL_ROOT"])
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    app = WsgiDAVApp({
        "provider_mapping": {"/collection": str(root)},
        "http_authenticator": {
            "domain_controller": "wsgidav.dc.simple_dc.SimpleDomainController",
            "accept_basic": True,
            "accept_digest": False,
            "default_to_digest": False,
        },
        "simple_dc": {"user_mapping": {"*": {"fixture": {
            "password": os.environ["CHUNKS_WEBDAV_KEY"], "roles": ["editor"],
        }}}},
        "verbose": 0,
    })
    Server(("127.0.0.1", 20896), app).start()
