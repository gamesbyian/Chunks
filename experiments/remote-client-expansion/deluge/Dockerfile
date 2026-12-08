FROM debian@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
RUN apt-get update && apt-get install -y --no-install-recommends deluged=2.2.0-1 deluge-web=2.2.0-1 deluge-common=2.2.0-1 python3-libtorrent=2.0.11-1 && rm -rf /var/lib/apt/lists/*
