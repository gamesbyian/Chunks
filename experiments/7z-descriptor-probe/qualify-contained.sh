#!/usr/bin/env bash
# Usage: qualify-contained.sh /path/to/7zz /path/to/jdk17 /path/to/pinned-jars
set -euo pipefail
sevenzip=$(realpath "$1")
jdk=$(realpath "$2")
jars=$(realpath "$3")
probe=$(realpath "$(dirname "$0")/SevenZProbe.java")
scratch=$(mktemp -d "${TMPDIR:-/tmp}/chunks-7z.XXXXXXXX")
container=$(basename "$scratch")
image=debian@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
cleanup() {
    docker rm -f "$container" >/dev/null 2>&1 || true
    rm -rf -- "$scratch"
}
trap cleanup EXIT
cd "$scratch"
mkdir classes lib
for jar in commons-compress-1.28.0.jar commons-io-2.20.0.jar commons-lang3-3.18.0.jar xz-1.10.jar; do
    cp -- "$jars/$jar" lib/
done
"$jdk/bin/javac" --release 11 -cp 'lib/*' -d classes "$probe"
python3 -c 'import random,sys; sys.stdout.buffer.write(random.Random(9).randbytes(24000))' > split.bin
password=public-synthetic-witness
"$sevenzip" a -t7z -m0=lzma2 -md=64k -mmt=1 -mhe=on -p"$password" -v10k split.7z split.bin >/dev/null
before=$(sha256sum -- split.bin split.7z.*)
expected=$(sha256sum split.bin | cut -d' ' -f1)

run_probe() {
    timeout -k 5s 25s docker run --rm --name "$container" --network none --read-only \
        --memory=128m --memory-swap=128m --pids-limit=48 --cpus=1 \
        --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
        --tmpfs /tmp:rw,nosuid,nodev,noexec,size=16m \
        --mount "type=bind,src=$jdk,dst=/jdk,readonly" \
        --mount "type=bind,src=$scratch,dst=/fixture,readonly" \
        --env "CHUNKS_7Z_FIXTURE_PASSWORD=$1" --workdir /fixture "$image" \
        /bin/sh -ec '
            test "$(cat /sys/fs/cgroup/memory.max)" = 134217728
            test "$(cat /sys/fs/cgroup/pids.max)" = 48
            test ! -w /fixture
            exec /jdk/bin/java -Xms16m -Xmx48m -XX:+UseSerialGC -XX:ActiveProcessorCount=1 \
                -Djava.io.tmpdir=/tmp -cp "/fixture/classes:/fixture/lib/*" SevenZProbe \
                split.7z.001 split.bin 24000 split.7z.002 split.7z.003
        '
}

test "$(run_probe "$password")" = "$expected"
if run_probe wrong-synthetic-value >refusal.stdout 2>refusal.stderr || test -s refusal.stdout; then
    printf '%s\n' 'Unexpected digest for a wrong password under containment' >&2
    exit 1
fi
test "$(sha256sum -- split.bin split.7z.*)" = "$before"
printf '%s\n' '7z isolated split archive passed exact digest and wrong password refusal under read-only 128 MiB and 48-process bounds.'
