#!/bin/sh
# 一次性任务：等 broker 按对外地址登记到 namesrv，再确认管理员凭据可用。只读，不改任何东西，可反复执行。
set -eu
. "${0%/*}/lib.sh"
: "${ROCKETMQ_ADVERTISE_HOST:?}"
broker="rocketmq-broker:$ROCKETMQ_BROKER_PORT"

# broker 刚启动时第一次登记可能落空，10 秒后才再登记一次。
attempt=0
until mqadmin clusterList >"$work/output" 2>"$work/error" &&
    grep -qF -- " $ROCKETMQ_ADVERTISE_HOST:$ROCKETMQ_BROKER_PORT " "$work/output"; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 60 ]; then
        echo "rocketmq-init：namesrv 里没有 broker 按 MW_ADVERTISE_HOST 与 MW_ROCKETMQ_BROKER_PORT 的登记" >&2
        reason "$work/error"
        exit 1
    fi
    sleep 2
done
echo "broker 已按对外地址登记"

# 表格第三列是账号类型。这张表带明文口令，只取这一列，不打印原文。
type=$(mqadmin getUser -b "$broker" -u "$ROCKETMQ_ADMIN_USERNAME" 2>"$work/error" |
    awk -v user="$ROCKETMQ_ADMIN_USERNAME" '$1 == user { print tolower($3) }')
if [ "$type" != super ]; then
    echo "rocketmq-init：管理员 $ROCKETMQ_ADMIN_USERNAME 登录不上，或者不是超级用户。broker 只在账号不存在时建它，" >&2
    echo "rocketmq-init：数据目录如果是以前建的，MW_ROCKETMQ_ADMIN_PASSWORD 要写当时的口令；换口令的做法见 README.md。" >&2
    reason "$work/error"
    exit 1
fi
echo "管理员 $ROCKETMQ_ADMIN_USERNAME 可用"
