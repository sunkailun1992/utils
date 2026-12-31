#!/bin/bash
# 核对 RocketMQ 控制台：没登录的看不到数据，它自带的账号打不开管理接口，口令不对登录不了，管理员登录以后看得到 broker。
# 由 bootstrap.py check 在它的容器里跑，那里没有挂这个目录，内容是当参数带进去的；镜像里也没有 curl，用 bash 自带的 /dev/tcp 发请求。
# 口令从容器自己的环境变量取，走请求正文，不进命令行，也不打印。
set -eu
LC_ALL=C
port="${FLEET_CHECK_PORT:-8082}"  # 只有用例会另外给
: "${ROCKETMQ_CONFIG_ACCESSKEY:?}" "${ROCKETMQ_CONFIG_SECRETKEY:?}"

fail() {
    echo "$1" >&2
    exit 1
}

# ask 方法 路径 [JSON 正文 [请求头…]]：整个应答放进 answer，状态那一行放进 status。写 1.0，应答就不分块。
ask() {
    local method=$1 target=$2 body=${3:-} header
    shift $(($# < 3 ? $# : 3))
    exec 3<>"/dev/tcp/127.0.0.1/$port" || fail "连不上控制台"
    {
        printf '%s %s HTTP/1.0\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: %s\r\n' "$method" "$target" "${#body}"
        for header in "$@"; do printf '%s\r\n' "$header"; done
        printf '\r\n%s' "$body"
    } >&3
    answer=$(cat <&3)
    exec 3>&-
    status=${answer%%$'\r'*}
}

# 每个字符都写成 \u00XX，口令里有什么都不会拆坏 JSON。
quoted() {
    local index
    for ((index = 0; index < ${#1}; index++)); do
        printf '\\u%04x' "'${1:index:1}"
    done
}

# 和它的登录页一样：令牌在 Cookie 与请求头里各带一次，防跨站的那一层才放行。
login() {
    ask POST /login/login.do "{\"username\":\"$(quoted "$ROCKETMQ_CONFIG_ACCESSKEY")\",\"password\":\"$(quoted "$1")\"}" \
        "Cookie: XSRF-TOKEN=$token" "X-XSRF-TOKEN: $token"
}

ask GET /cluster/list.query
[[ "$status" == *" 302"* ]] || fail "没登录的应该转去登录页，现在是：$status"

# 这一对账号口令写死在镜像里，源码是公开的；管理接口又是全开的，内存转储里就有 broker 的管理口令。compose.yaml 里把管理接口关了。
ask GET /actuator/env "" "Authorization: Basic $(printf 'rocketmq:1234567' | base64)"
[[ "$status" != *" 200"* ]] || fail "控制台自带的账号打得开它的管理接口，那里拿得到 broker 的管理口令"

ask GET /rocketmq-dashboard/csrf-token
pattern=$'XSRF-TOKEN=([^;\r]+)'
[[ "$answer" =~ $pattern ]] || fail "控制台没有给登录要带的令牌，现在是：$status"
token=${BASH_REMATCH[1]}

login not-the-password
[[ "$answer" != *'"status":0'* ]] || fail "口令不对也能登录控制台"
[[ "$answer" == *'"status":-1'* ]] || fail "控制台的登录接口没有照常应答，现在是：$status"
login "$ROCKETMQ_CONFIG_SECRETKEY"
[[ "$answer" == *'"status":0'* ]] || fail "管理员登录不了控制台：broker 里的口令和 MW_ROCKETMQ_ADMIN_PASSWORD 不一样，或者控制台连不上 broker"
pattern=$'JSESSIONID=([^;\r]+)'
[[ "$answer" =~ $pattern ]] || fail "登录以后控制台没有给会话"

ask GET /cluster/list.query "" "Cookie: JSESSIONID=${BASH_REMATCH[1]}"
[[ "$answer" == *'"status":0'* && "$answer" == *'"brokerServer":{"'* ]] || fail "登录以后控制台看不到 broker，现在是：$status"
echo "管理员登录以后看得到 broker，没登录、口令不对的都看不到，自带的账号打不开管理接口"
