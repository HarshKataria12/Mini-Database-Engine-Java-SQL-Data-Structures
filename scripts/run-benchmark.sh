#!/usr/bin/env bash
# Builds the project and runs the reproducible benchmark suite.
# Usage: scripts/run-benchmark.sh [rows] [seed]   (defaults: 50000 rows, seed 42)
set -euo pipefail
cd "$(dirname "$0")/.."
mvn -q -DskipTests package
java -jar target/minidb-studio.jar bench --rows "${1:-50000}" --seed "${2:-42}" --out docs/BENCHMARKS.md
