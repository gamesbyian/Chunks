# source tools/interop/local_env.sh <root used by start_local_clients.sh>
_root="$(realpath -m "${1:-build/interop}")"
export CHUNKS_INTEROP_TRANSMISSION_URL=http://127.0.0.1:19091/transmission/rpc
export CHUNKS_INTEROP_TRANSMISSION_USER=chunks CHUNKS_INTEROP_TRANSMISSION_PASS=chunkspass
export CHUNKS_INTEROP_TRANSMISSION_PAYLOAD_DIR="$_root/dl/tr"
# Fixed peer ports from start_local_clients.sh, for tests that hand a peer address over directly.
export CHUNKS_INTEROP_TRANSMISSION_PEER_PORT=51513
export CHUNKS_INTEROP_QBITTORRENT_URL=http://127.0.0.1:18080/
export CHUNKS_INTEROP_QBITTORRENT_USER=chunks CHUNKS_INTEROP_QBITTORRENT_PASS=chunkspass
export CHUNKS_INTEROP_QBITTORRENT_PAYLOAD_DIR="$_root/dl/qb"
export CHUNKS_INTEROP_QBITTORRENT_PEER_PORT=51514
if [ -f "$_root/de/hostlist.conf" ]; then
  export CHUNKS_INTEROP_DELUGE_URL=http://127.0.0.1:18112/json
  export CHUNKS_INTEROP_DELUGE_PASS=deluge
  export CHUNKS_INTEROP_DELUGE_PAYLOAD_DIR="$_root/dl/de"
  export CHUNKS_INTEROP_DELUGE_PEER_PORT=51516
  if [ -f "$_root/de2web/hostlist.conf" ]; then
    export CHUNKS_INTEROP_DELUGE2_URL=http://127.0.0.1:18113/json
    export CHUNKS_INTEROP_DELUGE2_PASS=deluge
    export CHUNKS_INTEROP_DELUGE2_HOST_A=c0ffee00c0ffee00c0ffee00c0ffee00
    export CHUNKS_INTEROP_DELUGE2_HOST_B=decaf000decaf000decaf000decaf000
  fi
fi
if [ -f "$_root/rt/rtorrent.rc" ]; then
  export CHUNKS_INTEROP_RTORRENT_URL=http://127.0.0.1:18090/RPC2
  export CHUNKS_INTEROP_RTORRENT_USER=chunks CHUNKS_INTEROP_RTORRENT_PASS=chunkspass
  export CHUNKS_INTEROP_RTORRENT_PAYLOAD_DIR="$_root/dl/rt"
  export CHUNKS_INTEROP_RTORRENT_PEER_PORT=51515
fi
export CHUNKS_INTEROP_TRACKER=http://127.0.0.1:16969/announce
if [ -f "$_root/qb5.ready" ]; then
  # start_full_identity_qbittorrent.sh
  export CHUNKS_INTEROP_QB5_URL=http://127.0.0.1:18081/ CHUNKS_INTEROP_QB5B_URL=http://127.0.0.1:18082/
  export CHUNKS_INTEROP_QB5_USER=chunks CHUNKS_INTEROP_QB5_PASS=chunkspass
  export CHUNKS_INTEROP_QB5_PAYLOAD_DIR="$_root/dl/qb5a"
fi
if [ -d "$_root/prowlarr" ]; then
  export CHUNKS_INTEROP_PROWLARR_URL=http://127.0.0.1:19696
  export CHUNKS_INTEROP_PROWLARR_KEY=0123456789abcdef0123456789abcdef
fi
