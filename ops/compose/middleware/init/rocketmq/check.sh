#!/bin/sh
# 核对消息队列真的能用：发一条消息再收回来，口令不对的发不进去。由 bootstrap.py check 借 rocketmq-init 的容器跑：客户端从 namesrv 拿到
# broker 登记的对外地址再去连，和服务走的是同一条路，这个地址写错了别的地方都看不出来。
# 用专门的主题 fleet-check，留着不删；消息和别的一样，到了保留时间就没了。输出只有结果，没有口令。
set -eu
. "${0%/*}/lib.sh"
: "${ROCKETMQ_ADVERTISE_HOST:?}"
broker="$ROCKETMQ_ADVERTISE_HOST:$ROCKETMQ_BROKER_PORT"
topic=fleet-check
mark="fleet-check-$(date +%s)-$$"

# 说明放在最后一行：bootstrap.py 只给人看这一行，前面的留在日志里。
fail() {
    reason "$work/output"
    echo "$1" >&2
    exit 1
}

# 发出去的、收回来的里面要有这段文字；刚建的主题要过一会儿才查得到，所以多试几次。
until_seen() {
    expected="$1"
    shift
    for attempt in 1 2 3 4 5; do
        mqadmin "$@" >"$work/output" 2>&1 || :
        ! grep -qF -- "$expected" "$work/output" || return 0
        sleep 2
    done
    return 1
}

until_seen "create topic to $broker success" updateTopic -b "$broker" -t "$topic" -r 1 -w 1 ||
    fail "按登记的对外地址 $broker 连不上 broker，或者管理员的口令对不上"
until_seen " SEND_OK " sendMessage -t "$topic" -p "$mark" || fail "消息发不出去"
since=$(date +%s)
since=$(((since - 600) * 1000))
until_seen "$mark" consumeMessage -t "$topic" -s "$since" || fail "发出去的消息收不回来"

mkdir -p "$work/wrong/conf"
printf 'accessKey: "%s"\nsecretKey: "not-%s"\n' "$ROCKETMQ_ADMIN_USERNAME" "$ROCKETMQ_ADMIN_PASSWORD" >"$work/wrong/conf/tools.yml"
(work="$work/wrong" && mqadmin sendMessage -t "$topic" -p refused) >"$work/output" 2>&1 || :
! grep -qF ' SEND_OK ' "$work/output" || fail "口令不对也能发消息，认证没有生效"
grep -qF 'check signature failed' "$work/output" || fail "故意给错口令时，broker 报的是别的错，看不出认证有没有生效"
echo "发出去的消息收得回来，口令不对会被拒绝"
