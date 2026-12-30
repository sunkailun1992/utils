#!/bin/sh
# 日志库的初始化与核对，用镜像自带的 curl。
# 不带参数：建运行日志的索引模板与数据流、一个只写一个只读的日志账号，设 kibana_system 的口令。模板、字段、保留天数与角色
# 每次都照这里写一遍；账号只在登录不上或角色不对时才改。
# check：用只写账号写一条、只读账号读回来，再确认越权的、口令不对的、没登录的都被拒绝；写进去的当场删掉，删不掉就算没通过。
# 口令只写在内存盘上，不进命令行；出错只给状态码，因为响应体里可能带着口令。
set -eu
LC_ALL=C
export LC_ALL
umask 077

case "$*" in
    "" | check) ;;
    *)
        echo "只认一个参数 check；不带参数就是初始化" >&2
        exit 2
        ;;
esac

here=$(cd "$(dirname "$0")" && pwd)
# 容器里用缺省值，只有用例会改。
cd "${FLEET_WORK_DIR:-/run/init}"

# 索引名用下划线，账号名用连字符；账号与它的角色同名。
stream="$(printf '%s' "${MW_HOME_ENV:?}" | tr - _)_runtime_log"
writer="${MW_HOME_ENV}-log-writer"
reader="${MW_HOME_ENV}-log-reader"

fail() {
    echo "$1" >&2
    exit 1
}

login() { # 文件名 账号 口令；curl 的 -K 读这种写法
    printf 'user = "%s:%s"\n' "$2" "$3" >"$1"
}

login elastic elastic "${ELASTIC_PASSWORD:?}"
login writer "$writer" "${LOG_WRITER_PASSWORD:?}"
login reader "$reader" "${LOG_READER_PASSWORD:?}"
login kibana kibana_system "${KIBANA_SYSTEM_PASSWORD:?}"
login stranger "$reader" "not-$LOG_READER_PASSWORD"
: >anonymous

# 发一个请求。状态码在 $status 里，连不上是 000；响应体在 answer 里。
call() { # 用谁登录 方法 路径 [正文文件]
    path="$3"
    body="${4:-}"
    set -- -sS --max-time 30 -K "$1" -X "$2" -o answer -w '%{http_code}'
    [ -z "$body" ] || set -- "$@" -H 'Content-Type: application/json' --data-binary "@$body"
    status=$(curl "$@" "${ELASTICSEARCH_URL:?}$path") || :
}

must() { # 在做什么 用谁登录 方法 路径 [正文文件]
    what="$1"
    shift
    call "$@"
    case "$status" in
        200 | 201) ;;
        *) fail "${what}没有成功（状态码 ${status}）" ;;
    esac
}

flat() { tr -d ' \n' <answer; }
field() { flat | sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p"; }

role() { # 名字 对日志流的权限 [对集群的权限]
    cluster=""
    [ -z "${3:-}" ] || cluster="\"cluster\":[$3],"
    printf '{%s"indices":[{"names":["%s"],"privileges":[%s]}]}' "$cluster" "$stream" "$2" >role.json
    must "写角色 $1" elastic PUT "/_security/role/$1" role.json
}

account() { # 用谁登录 名字 口令
    call "$1" GET /_security/_authenticate
    case "$status" in
        200)
            if flat | grep -qF "\"roles\":[\"$2\"]"; then
                return 0
            fi
            ;;
        401) ;;
        *) fail "查不了账号 ${2}（状态码 ${status}）" ;;
    esac
    printf '{"password":"%s","roles":["%s"]}' "$3" "$2" >user.json
    must "写账号 $2" elastic PUT "/_security/user/$2" user.json
}

initialize() {
    case "${LOG_RETENTION_DAYS:?}" in
        0* | *[!0-9]*) fail "MW_LOG_RETENTION_DAYS 要是正整数，单位是天" ;;
    esac
    call elastic GET /_security/_authenticate
    case "$status" in
        200) ;;
        401) fail "elastic 登录不上。在日志库里改过它的口令以后就以改过的为准，把那个口令写回 .env 的 MW_ELASTICSEARCH_PASSWORD" ;;
        *) fail "日志库没有应答（状态码 ${status}）" ;;
    esac

    printf '{"data_retention":"%sd"}' "$LOG_RETENTION_DAYS" >lifecycle.json
    {
        printf '{"index_patterns":["%s"],"data_stream":{},"priority":500,"template":{' "$stream"
        printf '"settings":{"number_of_shards":1,"number_of_replicas":0},"lifecycle":'
        cat lifecycle.json
        printf ',"mappings":'
        cat "$here/runtime-log-mappings.json"
        printf '}}'
    } >template.json
    must "写索引模板" elastic PUT "/_index_template/${MW_HOME_ENV}-runtime-log" template.json
    call elastic GET "/_data_stream/$stream"
    case "$status" in
        404) must "建日志流 $stream" elastic PUT "/_data_stream/$stream" ;;
        200)
            # 模板只管以后新建的索引，已有的流另外改。
            must "改 $stream 的字段" elastic PUT "/$stream/_mapping" "$here/runtime-log-mappings.json"
            must "改 $stream 的保留天数" elastic PUT "/_data_stream/$stream/_lifecycle" lifecycle.json
            ;;
        *) fail "查不了日志流 ${stream}（状态码 ${status}）" ;;
    esac

    role "$writer" '"create_doc"'
    # 后两项是看版本、看集群是不是正常：Grafana 核对数据源时要。
    role "$reader" '"read","view_index_metadata"' '"cluster:monitor/main","cluster:monitor/health"'
    account writer "$writer" "$LOG_WRITER_PASSWORD"
    account reader "$reader" "$LOG_READER_PASSWORD"
    # Kibana 用的内置账号，只有口令归这里管。
    call kibana GET /_security/_authenticate
    case "$status" in
        200) ;;
        401)
            printf '{"password":"%s"}' "$KIBANA_SYSTEM_PASSWORD" >password.json
            must "设 kibana_system 的口令" elastic POST /_security/user/kibana_system/_password password.json
            ;;
        *) fail "查不了账号 kibana_system（状态码 ${status}）" ;;
    esac
    echo "日志流 $stream 与账号 $writer、$reader 都在"
}

# 记下刚写进去的一条在哪里。数据流的内容落在背后的索引里，删的时候要按响应里的索引名。
remember() {
    if [ "$status" = 201 ]; then
        printf '/%s/_doc/%s\n' "$(field _index)" "$(field _id)" >>written
    fi
}

refused() { # 谁做什么 用谁登录 方法 路径 [正文文件]
    what="$1"
    shift
    call "$@"
    remember
    [ "$status" = 403 ] || fail "${what}，没有因为没有权限被拒绝（状态码 ${status}）"
}

clean() {
    while read -r location; do
        call elastic DELETE "$location"
    done <written 2>/dev/null
}

check() {
    mark="fleet-check-$(od -An -v -N 8 -tx1 /dev/urandom | tr -d ' \n')"
    search="/$stream/_search?q=event:%22$mark%22"
    : >written
    trap clean EXIT
    trap 'exit 1' HUP INT TERM
    printf '{"@timestamp":"%s","event":"%s"}' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$mark" >probe.json

    call writer POST "/$stream/_doc" probe.json
    remember
    [ "$status" = 201 ] || fail "只写账号写不进 ${stream}（状态码 ${status}）"
    location=$(cat written)
    must "刷新 $stream" elastic POST "/$stream/_refresh"
    call reader GET "$search"
    if [ "$status" != 200 ] || ! flat | grep -qE '"total":\{"value":1[,}]'; then
        fail "只读账号读不到刚写进去的那一条（状态码 ${status}）"
    fi
    refused "只写账号读日志" writer GET "$search"
    refused "只写账号删日志" writer DELETE "$location"
    refused "只写账号写别的索引" writer POST "/${stream}_denied/_doc" probe.json
    refused "只读账号写日志" reader POST "/$stream/_doc" probe.json
    refused "只读账号删日志" reader DELETE "$location"
    call anonymous GET /
    [ "$status" = 401 ] || fail "没有登录也没有被拦住（状态码 ${status}）"
    call stranger GET /
    [ "$status" = 401 ] || fail "口令不对也没有被拦住（状态码 ${status}）"
    must "删掉探针" elastic DELETE "$location"
    : >written
    echo "写、读、删都正常，只写与只读账号越权的、口令不对的、没有登录的都被拒绝"
}

"${1:-initialize}"
