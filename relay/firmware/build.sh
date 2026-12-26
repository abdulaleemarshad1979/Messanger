#!/bin/sh
# Host tests of the firmware logic (no ESP-IDF needed). The core is compiled with the firmware's table sizes.
set -e
cd "$(dirname "$0")"
mkdir -p out/core
size() { sed -n "s/^set(RELAY_$1 \([0-9]*\) .*/\1/p" CMakeLists.txt; }
want="SLOTS = $(size SLOTS), CLIPS = $(size CLIPS), SEEN = $(size SEEN), PHONES = $(size PHONES)"
sed "s/SLOTS = [0-9]*, CLIPS = [0-9]*, SEEN = [0-9]*, PHONES = [0-9]*/$want/" ../core/relay.h > out/core/relay.h
grep -q "$want" out/core/relay.h
cp ../core/packet.h ../core/sha256.h out/core/
g++ -std=c++17 -Wall -Wextra -g -O1 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -Iinclude -Iout/core test/test.cpp -o out/test
exec ./out/test
