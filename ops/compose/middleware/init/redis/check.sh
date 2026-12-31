#!/bin/sh
# 核对 Redis 真的能用：写、读、删一个键，不带口令的进不去。由 bootstrap.py check 在 redis 容器里跑，那里没有挂这个目录，内容是当参数带进去的。
# 口令由 redis-cli 自己从 REDISCLI_AUTH 取，不进命令行，也不打印。
set -eu
: "${REDISCLI_AUTH:?}"

fail() {
    echo "$1" >&2
    exit 1
}

key="fleet-check:$$"
[ "$(redis-cli set "$key" written ex 60 2>&1)" = OK ] || fail "写不进 Redis：口令对不上，或者内存、磁盘到了上限"
[ "$(redis-cli get "$key")" = written ] || fail "写进 Redis 的读不回来"
[ "$(redis-cli del "$key")" = 1 ] || fail "写进 Redis 的删不掉"
case "$(REDISCLI_AUTH='' redis-cli get "$key" 2>&1)" in
    *NOAUTH*) ;;
    *) fail "不带口令也能用 Redis，认证没有生效" ;;
esac
echo "写、读、删都正常，不带口令会被拒绝"
