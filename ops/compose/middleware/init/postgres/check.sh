#!/bin/sh
# 核对数据库真的能用：建表、写、读，口令不对的进不去。由 bootstrap.py check 借 postgres-init 的容器跑：它经网络连，和服务一样要口令。
# 全在一个事务里，最后回滚，什么都不留下。输出只有结果，没有口令。
set -eu
: "${PGHOST:?}" "${PGPASSWORD:?}"

fail() {
    echo "$1" >&2
    exit 1
}

round_trip() {
    psql --no-psqlrc -qAt -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
CREATE TABLE fleet_check (mark text);
INSERT INTO fleet_check VALUES ('written');
SELECT mark FROM fleet_check;
ROLLBACK;
SQL
}

answer=$(round_trip) || fail "数据库登录不上，或者写不进去。MW_POSTGRES_SUPERUSER_PASSWORD 只在第一次初始化时写进去，之后改 .env 不会改它"
[ "$answer" = written ] || fail "写进数据库的读不回来"

code=0
refusal=$(PGPASSWORD="not-$PGPASSWORD" psql --no-psqlrc -qAt -c 'SELECT 1' 2>&1) || code=$?
[ "$code" != 0 ] || fail "口令不对也能登录数据库，认证没有生效"
# 连不上之类的也以非 0 退出，不能当成拒绝。
case "$refusal" in
    *"password authentication failed"*) ;;
    *) fail "故意给错口令时，数据库报的是别的错，看不出认证有没有生效" ;;
esac
echo "建表、写、读都正常，口令不对会被拒绝"
