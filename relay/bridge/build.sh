#!/bin/sh
set -e
cd "$(dirname "$0")/.."
mkdir -p out
g++ -std=c++17 -Wall -Wextra -O2 bridge/bridge.cpp -o out/bridge
