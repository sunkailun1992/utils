#!/bin/sh
# 一次性任务：核对参数，建各中间件的数据与配置目录并改属主，把 Redis、RocketMQ 的配置渲染进配置目录。
# 每次 up 都会重跑：属主与内容都没变就不动，所以第二次不改变任何东西。输出只有相对路径、键名与状态，没有值。
set -eu
LC_ALL=C
export LC_ALL
umask 077

# 容器里用缺省值，只有用例会改这两个路径。
data_root="${FLEET_DATA_ROOT:-/fleet-data}"
init_root="${FLEET_INIT_ROOT:-/fleet-init}"

fail() {
    echo "prepare：$1" >&2
    exit 1
}

# 口令会原样写进配置文件、SQL 与 HTTP 表单，只收在这些地方都不用转义的字符。
# 手工复制样例会得到“# generate:password”这样的假口令，也在这里被挡住。
for key in \
    MW_POSTGRES_SUPERUSER_PASSWORD MW_REDIS_PASSWORD \
    MW_NACOS_AUTH_TOKEN MW_NACOS_IDENTITY_KEY MW_NACOS_IDENTITY_VALUE MW_NACOS_ADMIN_PASSWORD \
    MW_ROCKETMQ_ADMIN_PASSWORD MW_KEYCLOAK_DB_PASSWORD MW_OPENBAO_DB_PASSWORD; do
    eval "value=\${$key:-}"
    case "$value" in
        "") fail "$key 没有值，用 bootstrap.py init 生成 .env" ;;
        *[!A-Za-z0-9._~+/=-]*) fail "$key 有不允许的字符，只收字母、数字和 . _ ~ + / = -；用 bootstrap.py init 生成" ;;
    esac
done
[ "${#MW_NACOS_AUTH_TOKEN}" -ge 43 ] || fail "MW_NACOS_AUTH_TOKEN 太短：原文至少 32 字节，再做 Base64"

host="${MW_ADVERTISE_HOST:-}"
case "$host" in
    "" | 0.0.0.0) fail "MW_ADVERTISE_HOST 要写服务访问这台机器用的主机名或 IPv4 地址" ;;
    *[!A-Za-z0-9.-]*) fail "MW_ADVERTISE_HOST 只写主机名或 IPv4 地址，不带协议与端口" ;;
    localhost | 127.*) echo "prepare：注意，MW_ADVERTISE_HOST 是回环地址，别的机器和容器里的服务都连不上" >&2 ;;
esac
# broker 与 Seata 在容器里也要解析它。只写在宿主机 hosts 文件里的名字，容器里解析不到。
getent ahosts "$host" >/dev/null || fail "容器里解析不了 MW_ADVERTISE_HOST，改用 IPv4 地址或 DNS 里有的名字"

port="${MW_ROCKETMQ_BROKER_PORT:-}"
case "$port" in
    "" | *[!0-9]*) fail "MW_ROCKETMQ_BROKER_PORT 不是端口号" ;;
esac
# broker 还占用这个端口加 1 与减 2 的两个端口，所以两头都要留余量。
{ [ "$port" -ge 1026 ] && [ "$port" -le 65000 ]; } || fail "MW_ROCKETMQ_BROKER_PORT 要在 1026 到 65000 之间"

# provision 在 broker 容器里以 uid 3000 执行 init/rocketmq 下的脚本，只能靠“其他用户”的读权限。
unreadable=$(find "$init_root/rocketmq" \( -type f ! -perm -004 \) -o \( -type d ! -perm -005 \))
[ -z "$unreadable" ] || fail "init/rocketmq 有其他用户读不到的文件，在编排目录执行 chmod -R a+rX init 后再起"

own_dir() {
    directory="$data_root/$1"
    owner="$2"
    mkdir -p "$directory"
    # 只看顶层目录：属主不对说明是新建的或刚从别处搬来的，才整棵改；正在用的数据目录不会走到这一步。
    current=$(ls -nd "$directory" | awk '{ print $3 ":" $4 }')
    if [ "$current" = "$owner" ]; then
        echo "$1 未变"
    else
        chown -R "$owner" "$directory"
        echo "$1 已改属主"
    fi
    chmod 0700 "$directory"
}

# 模板里写 @键名@，值从环境变量来；有一个键没有值就整份失败。
substitute='
{
    rest = $0
    line = ""
    while (match(rest, /@[A-Z][A-Z0-9_]*@/)) {
        key = substr(rest, RSTART + 1, RLENGTH - 2)
        if (ENVIRON[key] == "") {
            missing = key
            exit
        }
        line = line substr(rest, 1, RSTART - 1) ENVIRON[key]
        rest = substr(rest, RSTART + RLENGTH)
    }
    print line rest
}
END {
    if (missing != "") {
        print "模板里的 " missing " 没有值" > "/dev/stderr"
        exit 1
    }
}'

render() {
    target="$data_root/$2"
    owner="$3"
    if ! awk "$substitute" "$init_root/$1" >"$target.new"; then
        rm -f "$target.new"
        fail "$1 渲染失败"
    fi
    current=""
    if [ -f "$target" ]; then
        current=$(ls -n "$target" | awk '{ print $3 ":" $4 }')
    fi
    if [ "$current" = "$owner" ] && cmp -s "$target.new" "$target"; then
        rm -f "$target.new"
        echo "$2 未变"
        return
    fi
    chown "$owner" "$target.new"
    chmod 0400 "$target.new"
    # 同目录改名是原子的，正在启动的服务不会读到半截配置。
    mv -f "$target.new" "$target"
    echo "$2 已更新"
}

# 属主是各镜像自己的运行用户：postgres 与 redis 都是 999，rocketmq 是 3000，其余以 root 运行。
own_dir postgres/data 999:999
own_dir redis/config 999:999
own_dir redis/data 999:999
own_dir nacos/data 0:0
own_dir rocketmq-namesrv/logs 3000:3000
own_dir rocketmq-broker/config 3000:3000
own_dir rocketmq-broker/logs 3000:3000
own_dir rocketmq-broker/store 3000:3000
own_dir rocketmq-dashboard/data 0:0
own_dir seata/sessionStore 0:0
own_dir qdrant/storage 0:0

render redis/redis.conf.template redis/config/redis.conf 999:999
render rocketmq/broker.conf.template rocketmq-broker/config/broker.conf 3000:3000
