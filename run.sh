#!/usr/bin/env bash
# Compile and run the self-check demo. No external dependencies.
# Requires JDK 21. Uses JAVA_HOME if it points at a JDK, otherwise
# falls back to javac/java on PATH.
set -euo pipefail
cd "$(dirname "$0")"

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"; JAVA="$JAVA_HOME/bin/java"
else
  JAVAC=javac; JAVA=java
fi

rm -rf out
mkdir -p out
# shellcheck disable=SC2046
"$JAVAC" -d out $(find payment-service mcp-wrapper host-demo -name '*.java' | sort)
"$JAVA" -cp out com.example.host.SelfCheckMain
