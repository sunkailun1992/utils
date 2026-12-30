#!/bin/sh
# 监控的核对：bootstrap.py check 在 elasticsearch-init 的容器里跑它，用镜像自带的 curl。
# 直接给采集器报一条日志、一条链路，再从日志库与 Jaeger 查回来，看名单外的字段有没有留下；没带令牌、令牌不对的上报要被拒绝；
# Prometheus 要抓得到采集器与模型网关，几张证书都量得到；Grafana 的三个数据源都要通。
# 9 个服务里几个抓得到指标、几个的日志进了库，RAG 引擎抓不抓得到，都只说出来，不算没通过：它们可以比中间件晚起。
# 探针日志当场删掉，删不掉就算没通过；链路 Jaeger 只留一天，不用删。
# 口令与令牌只写在内存盘上，不进命令行；出错只给状态码，因为响应体里可能带着口令。
set -eu
LC_ALL=C
export LC_ALL
umask 077

# 容器里用缺省值，只有用例会改这两样。
cd "${FLEET_WORK_DIR:-/run/init}"
attempts="${FLEET_ATTEMPTS:-60}"

collector=http://collector:4318
jaeger=http://jaeger:16686
prometheus=http://prometheus:9090
grafana=http://grafana:3000
stream="$(printf '%s' "${MW_HOME_ENV:?}" | tr - _)_runtime_log"
logs="http://elasticsearch:9200/$stream"

fail() {
    echo "$1" >&2
    exit 1
}

opened() { # 这个可选分组开着没有；写法与 prepare.sh 的相同
    case ",$(printf '%s' "${MW_PROFILES:?}" | tr -d ' \t')," in
        *",$1,"* | *,all,*) return 0 ;;
    esac
    return 1
}

printf 'header = "Authorization: Bearer %s"\n' "${OTLP_TOKEN:?}" >service
printf 'header = "Authorization: Bearer not-%s"\n' "$OTLP_TOKEN" >impostor
printf 'user = "elastic:%s"\n' "${ELASTIC_PASSWORD:?}" >elastic
printf 'user = "%s-log-reader:%s"\n' "$MW_HOME_ENV" "${LOG_READER_PASSWORD:?}" >reader
printf 'user = "admin:%s"\n' "${GRAFANA_PASSWORD:?}" >admin
: >anonymous

# 发一个请求。状态码在 $status 里；没有应答时是 000，curl 的退出码在 $code 里。响应体在 answer 里。
send() { # 用谁登录 curl 的其余参数…
    login="$1"
    shift
    : >answer
    code=0
    status=$(curl -sS --max-time 20 -K "$login" -o answer -w '%{http_code}' "$@" 2>/dev/null) || code=$?
}

said() {
    if [ "$code" = 0 ]; then
        echo "状态码 $status"
    else
        echo "没有应答，curl 退出码 $code"
    fi
}

post() { # 用谁登录 地址 正文文件
    send "$1" -X POST -H 'Content-Type: application/json' --data-binary "@$3" "$2"
}

flat() { tr -d ' \n' <answer; }

# 做到成了为止：报上去的过一两秒才查得到，刚起来的 Prometheus 要等它抓过一轮，证书一分钟才量一次。
retry() {
    left="$attempts"
    until "$@"; do
        left=$((left - 1))
        [ "$left" -gt 0 ] || return 1
        sleep 2
    done
}

# ---- 日志与链路

printf '{"resourceLogs":[]}' >no-logs.json
printf '{"resourceSpans":[]}' >no-traces.json
for who in anonymous impostor; do
    for kind in logs traces; do
        post "$who" "$collector/v1/$kind" "no-$kind.json"
        [ "$code" = 0 ] || fail "采集器没有应答（curl 退出码 ${code}）"
        [ "$status" = 401 ] || fail "没有带令牌或令牌不对的上报，采集器没有拒绝（$(said)）"
    done
done

random() { od -An -v -N "$1" -tx1 /dev/urandom | tr -d ' \n'; }
text() { printf '{"key":"%s","value":{"stringValue":"%s"}}' "$1" "$2"; }

mark="fleet-check-$(random 8)"
trace=$(random 16)
span=$(random 8)
now="$(date +%s)000000000"
from="\"resource\":{\"attributes\":[$(text service.name fleet-check)]}"
# 名单里的字段各带一个，名单外的也各带一个；正文一律不许留下。
{
    printf '{"resourceLogs":[{%s,"scopeLogs":[{"logRecords":[{' "$from"
    printf '"timeUnixNano":"%s","severityText":"INFO","traceId":"%s","spanId":"%s",' "$now" "$trace" "$span"
    printf '"body":{"stringValue":"%s-body"},"attributes":[%s,%s]' "$mark" "$(text event "$mark")" "$(text fleet_check "$mark-extra")"
    printf '}]}]}]}'
} >logs.json
{
    printf '{"resourceSpans":[{%s,"scopeSpans":[{"spans":[{' "$from"
    printf '"traceId":"%s","spanId":"%s","name":"fleet-check","kind":2,' "$trace" "$span"
    printf '"startTimeUnixNano":"%s","endTimeUnixNano":"%s",' "$now" "$now"
    printf '"attributes":[%s,%s]' "$(text http.request.method GET)" "$(text fleet.check "$mark-extra")"
    printf '}]}]}]}'
} >traces.json

remove() {
    send elastic -X POST "$logs/_delete_by_query?q=event:%22$mark%22&refresh=true&conflicts=proceed"
    [ "$status" = 200 ]
}
trap 'remove || :' EXIT
trap 'exit 1' HUP INT TERM

for kind in logs traces; do
    post service "$collector/v1/$kind" "$kind.json"
    [ "$status" = 200 ] || fail "带着令牌的上报，采集器没有收下（$(said)）"
done

find_log() {
    send reader "$logs/_search?q=event:%22$mark%22"
    [ "$status" = 200 ] && flat | grep -qF "\"event\":\"$mark\""
}
retry find_log || fail "报上去的日志，在日志库里查不到（$(said)）"
if flat | grep -qF "$mark-"; then
    fail "不在名单里的字段也进了日志库"
fi
remove || fail "探针日志没有删掉（$(said)）"
trap - EXIT

find_trace() {
    send anonymous "$jaeger/api/v3/traces/$trace"
    [ "$status" = 200 ] && flat | grep -qF '"fleet-check"'
}
retry find_trace || fail "报上去的链路，在 Jaeger 里查不到（$(said)）"
if flat | grep -qF "$mark-"; then
    fail "不在名单里的字段也进了 Jaeger"
fi

# ---- 指标与证书

ask() { # PromQL；查出来的数在 $number 里，没有就是空串
    send anonymous -G --data-urlencode "query=$1" "$prometheus/api/v1/query"
    number=$(flat | sed -n 's/.*"value":\[[0-9.]*,"\([^"]*\)"\].*/\1/p')
}
equals() { # PromQL 应该是几
    ask "$1"
    [ "$number" = "$2" ]
}

ask 'up{job="collector"}'
[ "$code" != 6 ] || fail "Prometheus 没有在跑：要先给它登记证书代理，见 README.identity.md"
retry equals 'up{job="collector"}' 1 || fail "Prometheus 抓不到采集器（$(said)）"
certificates=2
if opened storage; then
    certificates=3
fi
retry equals 'count(tlscheck_time_left_seconds)' "$certificates" ||
    fail "应该量得到 $certificates 张证书还剩多久，现在是 ${number:-0} 张"
if opened ai; then
    retry equals 'up{job="fleet-litellm"}' 1 || fail "Prometheus 抓不到模型网关的指标（$(said)）"
fi

# ---- 看板

for source in fleet-prometheus fleet-jaeger fleet-elasticsearch; do
    send admin "$grafana/api/datasources/uid/$source/health"
    case "$status" in
        200) flat | grep -qF '"status":"OK"' || fail "Grafana 说数据源 $source 不正常" ;;
        401) fail "Grafana 登录不上。在网页上改过 admin 的口令以后就以改过的为准，把那个口令写回 .env 的 MW_GRAFANA_PASSWORD" ;;
        *) fail "Grafana 连不上数据源 ${source}（$(said)）" ;;
    esac
done

# ---- 服务

ask 'sum(up{job=~"fleet-.+",job!~"fleet-(litellm|rag-engine)"})'
scraped="${number:-0}"
# 上面的探针直接报给采集器，服务的日志走的是另一段：服务写进文件，log-agent 去读。这一段通不通，只能看服务自己的日志。
{
    printf '{"size":0,"query":{"bool":{"filter":[{"range":{"@timestamp":{"gte":"now-1h"}}},'
    printf '{"terms":{"Resource.service.name":["gateway","user","message","report","ai","ai-agent","ai-memory","rag","mcp"]}}]}},'
    printf '"aggs":{"services":{"cardinality":{"field":"Resource.service.name"}}}}'
} >recent.json
post reader "$logs/_search" recent.json
[ "$status" = 200 ] || fail "数不出最近一小时有几个服务的日志进了库（$(said)）"
writing=$(flat | sed -n 's/.*"services":{"value":\([0-9]*\)}.*/\1/p')
hint=""
if [ "${writing:-0}" -lt "$scraped" ]; then
    hint="（先看服务 .env 的 FLEET_LOG_DIR 是不是 <数据根>/service-logs；一小时里没写过日志的也会这样）"
fi
engine=""
if opened engine; then
    ask 'up{job="fleet-rag-engine"}'
    if [ "$number" = 1 ]; then
        engine="；RAG 引擎的指标抓得到"
    else
        engine="；RAG 引擎的指标还抓不到（没起它就是这样，起法见 services/README.md）"
    fi
fi
echo "日志与链路都查得回来，名单外的字段没有留下，没带令牌的收不进来；量着 $certificates 张证书，Grafana 的三个数据源都通；9 个服务里抓得到指标的有 $scraped 个，最近一小时有日志进库的有 ${writing:-0} 个${hint}${engine}"
