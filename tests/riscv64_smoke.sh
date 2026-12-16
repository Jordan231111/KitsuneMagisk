#!/bin/sh
# Run as an ordinary user on a RISC-V Linux guest with the two static binaries.
set -eu
test "$(uname -m)" = riscv64
test "$(id -u)" != 0
bin=$(cd "${1:?Pass the directory containing magiskboot and magiskinit}" && pwd)
test -x "$bin/magiskboot"
test -x "$bin/magiskinit"
umask 077
tmp=$(cd "${TMPDIR:-/tmp}" && pwd)
work=$(mktemp -d "$tmp/kitsune-rv64.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
cd "$work"

# Outside PID 1 magiskinit must decline to start. A missing loader or an
# illegal instruction produces a different status.
status=0
"$bin/magiskinit" || status=$?
test "$status" = 1
printf '%s\n' 'Kitsune compression test' > sample
test "$("$bin/magiskboot" sha1 sample)" = "$(sha1sum sample | cut -d' ' -f1)"
for format in gzip xz lz4 bzip2; do
    "$bin/magiskboot" "compress=$format" sample "$format.data"
    "$bin/magiskboot" decompress "$format.data" "$format.out"
    cmp sample "$format.out"
done
gzip -dc gzip.data > independent
cmp sample independent
echo "RISC-V static tools passed"
