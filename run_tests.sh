#!/bin/sh
# 不用 Maven，直接编译和跑测试（需要 JDK 21 和 JUnit 5 的 jar）
# 用法：JUNIT=/usr/share/java sh run_tests.sh
set -e
cd "$(dirname "$0")"
JUNIT="${JUNIT:-/usr/share/java}"
OUT="${OUT:-target/tests}"
CP="$JUNIT/junit-jupiter-api.jar:$JUNIT/junit-jupiter-params.jar:$JUNIT/junit-jupiter-engine.jar:$JUNIT/junit-platform-commons.jar:$JUNIT/junit-platform-engine.jar:$JUNIT/junit-platform-launcher.jar:$JUNIT/junit-platform-console.jar:$JUNIT/junit-platform-reporting.jar:$JUNIT/opentest4j.jar:$JUNIT/apiguardian-api.jar:$JUNIT/picocli.jar"
rm -rf "$OUT" && mkdir -p "$OUT"
javac -Xlint:all,-processing,-classfile,-path -Werror -encoding UTF-8 -d "$OUT" -cp "$CP" $(find src/main src/test -name '*.java')
cp src/test/resources/* "$OUT"
java -ea -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$OUT:$CP" org.junit.platform.console.ConsoleLauncher execute --scan-classpath "$OUT" --details="${DETAILS:-summary}" "$@"
