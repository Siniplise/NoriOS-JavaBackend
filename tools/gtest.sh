#!/usr/bin/env bash
# 串行化的 gradle 包装器。
#
# 为什么需要：多个 agent / 多个终端共用一个 build/ 目录时，并发跑 gradle
# 会互相抢 test worker 与构建输出，典型症状是 test 直接抛
# `java.io.EOFException` 或 `Could not stop ... until process ended`。
# 所有 gradle 调用（test / bootRun / compileJava）都走这里，用文件锁排成一队。
#
# 用法：  tools/gtest.sh --offline test --tests "*Story*"
#         tools/gtest.sh --offline bootRun
set -euo pipefail
LOCK="${TMPDIR:-/tmp}/nori-gradle.lock"
cd "$(dirname "$0")/.."
exec flock "$LOCK" ./gradlew "$@"
