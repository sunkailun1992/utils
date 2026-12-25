#!/bin/sh
# 一次性任务：首次给内置管理员 nacos 设口令；已经设过就只核对能登录，不改任何东西，可反复执行。
# 两个接口的响应体会带回口令或令牌，所以只取结果码，不打印响应体；口令走 curl 的标准输入，不进命令行参数。
set -eu
LC_ALL=C
export LC_ALL

server="${NACOS_SERVER:?}"
# 空口令时服务端会随机生成一个并写在响应里，谁也不知道，所以必须先挡住。
: "${NACOS_ADMIN_PASSWORD:?}"

login() {
    body=$(printf '%s' "$NACOS_ADMIN_PASSWORD" | curl -sS --max-time 10 \
        --data-urlencode 'username=nacos' --data-urlencode 'password@-' \
        "$server/nacos/v3/auth/user/login" 2>/dev/null) || return 1
    case "$body" in
        *'"accessToken"'*) return 0 ;;
    esac
    return 1
}

if login; then
    echo "nacos 管理员未变"
    exit 0
fi

body=$(printf '%s' "$NACOS_ADMIN_PASSWORD" | curl -sS --max-time 10 \
    --data-urlencode 'password@-' "$server/nacos/v3/auth/user/admin") || {
    echo "nacos-init：管理员接口没有响应" >&2
    exit 1
}
# 已有管理员时 HTTP 状态不一定是错误，要看响应体里的结果码。
code=$(printf '%s' "$body" | tr -d ' \t\r\n' | sed -n 's/.*"code":\([0-9][0-9]*\).*/\1/p')
case "$code" in
    0) outcome="已设口令" ;;
    409) outcome="未变" ;;
    *)
        echo "nacos-init：设管理员口令失败，结果码 ${code:-无}" >&2
        exit 1
        ;;
esac

# 登录用的是服务端缓存的用户表，约每 15 秒从库里刷新一次；刚启动或刚设完口令时要等一轮。
attempt=0
while [ "$attempt" -lt 30 ]; do
    sleep 2
    if login; then
        echo "nacos 管理员$outcome"
        exit 0
    fi
    attempt=$((attempt + 1))
done
echo "nacos-init：管理员已存在，但 MW_NACOS_ADMIN_PASSWORD 登录不上。数据目录如果是以前建的，这里要写当时的口令；" >&2
echo "nacos-init：要换口令，先在控制台里改，再改 .env。" >&2
exit 1
