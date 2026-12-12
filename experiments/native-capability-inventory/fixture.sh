#!/usr/bin/env bash
# Called only by inventory.py within a new private temporary directory.
set -euo pipefail
umask 077
[[ -f CertificateTorrent.class && ! -e ca.key && ! -e foreign.key ]] || exit 2
openssl genpkey -genparam -algorithm DH -pkeyopt group:ffdhe2048 -out params.pem
openssl req -new -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout ca.key -out ca.crt -days 1 -subj /CN=LocalFixture -addext basicConstraints=critical,CA:TRUE
openssl req -new -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout foreign.key -out foreign.crt -days 1 -subj /CN=fixture.bin
for p in source recipient; do
  openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout "$p.key" -out "$p.csr" -subj /CN=fixture.bin
  openssl x509 -req -in "$p.csr" -CA ca.crt -CAkey ca.key -CAcreateserial -days 1 -out "$p.crt"
done
