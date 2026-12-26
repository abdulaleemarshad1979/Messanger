#!/bin/sh
# Usage: ./build.sh [part of a test name]   (needs g++ with C++17; all groups at once use about 8 cores, under 1 GB)
set -e
cd "$(dirname "$0")"
mkdir -p out
g++ -std=c++17 -Wall -Wextra -Os -fno-exceptions -fno-rtti -c test/core_only.cpp -o out/core_only.o
if nm -uC out/core_only.o | grep -E 'operator new|operator delete|malloc|calloc|realloc'; then echo "core uses the heap"; exit 1; fi
g++ -std=c++17 -Wall -Wextra -g -O2 -fsanitize=address,undefined -fno-sanitize-recover=all test/test.cpp -o out/test
if [ $# -gt 0 ]; then exec ./out/test "$@"; fi
# One process per group, all at once; each ends normally, so each gets its own leak check. Printed in order.
./out/test --list > out/groups
n=0; pids=""
while IFS= read -r g; do
    n=$((n + 1))
    ./out/test "$g" > "out/group$n.log" 2>&1 & pids="$pids $!"
done < out/groups
bad=0; i=0
for p in $pids; do
    i=$((i + 1))
    wait "$p" || bad=$((bad + 1))
    grep -v ' test group(s) failed$' "out/group$i.log" || true
    rm "out/group$i.log"
done
rm out/groups
echo "$bad test group(s) failed"
[ "$bad" -eq 0 ]
