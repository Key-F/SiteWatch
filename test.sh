#!/usr/bin/env bash
# No external traffic. ProbeTest uses an ephemeral loopback port.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build/tests
src=app/src/main/java/ru/sitewatch/app
javac --release 8 -encoding UTF-8 -d build/tests "$src/Probe.java" "$src/Plan.java" tests/ProbeTest.java tests/PlanTest.java
java -cp build/tests ru.sitewatch.app.PlanTest
java -cp build/tests ru.sitewatch.app.ProbeTest
