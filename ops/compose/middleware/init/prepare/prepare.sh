#!/bin/sh
# 一次性任务：核对参数，建各中间件的数据与配置目录并改属主，把 Redis、RocketMQ、Kibana、模型网关与监控的配置放进配置目录。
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
plain() { # 键；值留在 $value 里
    eval "value=\${$1:-}"
    case "$value" in
        *[!A-Za-z0-9._~+/=-]*) fail "$1 有不允许的字符，只收字母、数字和 . _ ~ + / = -；用 bootstrap.py init 生成" ;;
    esac
}
for key in \
    MW_POSTGRES_SUPERUSER_PASSWORD MW_REDIS_PASSWORD \
    MW_NACOS_AUTH_TOKEN MW_NACOS_IDENTITY_KEY MW_NACOS_IDENTITY_VALUE MW_NACOS_ADMIN_PASSWORD \
    MW_ROCKETMQ_ADMIN_PASSWORD MW_KEYCLOAK_DB_PASSWORD MW_OPENBAO_DB_PASSWORD; do
    plain "$key"
    [ -n "$value" ] || fail "$key 没有值，用 bootstrap.py init 生成 .env"
done
# 可选分组的：没开的分组可以没有值。开了却没有值，bootstrap.py 在起之前就报。
for key in \
    MW_NEO4J_PASSWORD MW_RUSTFS_ROOT_PASSWORD MW_RUSTFS_APP_PASSWORD \
    MW_ELASTICSEARCH_PASSWORD MW_ELASTICSEARCH_WRITER_PASSWORD MW_ELASTICSEARCH_READER_PASSWORD \
    MW_KIBANA_PASSWORD MW_KIBANA_ENCRYPTION_SECRET \
    MW_LITELLM_DB_PASSWORD MW_LITELLM_MASTER_SECRET MW_LITELLM_SALT_SECRET MW_LITELLM_UI_PASSWORD \
    MW_LITELLM_AGENT_SECRET MW_LITELLM_RAG_VECTOR_SECRET MW_LITELLM_RAG_ENGINE_SECRET \
    MW_LITELLM_CATALOG_SECRET MW_LITELLM_METRICS_SECRET \
    MW_GRAFANA_PASSWORD MW_OTLP_TOKEN MW_ACTUATOR_TOKEN MW_KEYCLOAK_PROMETHEUS_SECRET; do
    plain "$key"
done
# 这几样太短，组件自己不收，起来之后才在它的日志里说。
long_enough() { # 键 最少几个字符；没有值的不管
    eval "value=\${$1:-}"
    [ -z "$value" ] || [ "${#value}" -ge "$2" ] || fail "$1 太短，至少要 $2 个字符"
}
long_enough MW_NEO4J_PASSWORD 8
long_enough MW_RUSTFS_ROOT_PASSWORD 8
long_enough MW_RUSTFS_APP_PASSWORD 8
long_enough MW_KIBANA_ENCRYPTION_SECRET 32
# 网关要求访问密钥连同前面的 sk- 至少 16 个字符。
for key in \
    MW_LITELLM_AGENT_SECRET MW_LITELLM_RAG_VECTOR_SECRET MW_LITELLM_RAG_ENGINE_SECRET \
    MW_LITELLM_CATALOG_SECRET MW_LITELLM_METRICS_SECRET; do
    long_enough "$key" 13
done
case "${MW_NEO4J_PASSWORD:-}" in
    */*) fail "MW_NEO4J_PASSWORD 不能有 /：Neo4j 的镜像拿它分开账号与口令" ;;
esac
case "${MW_LITELLM_DB_PASSWORD:-}" in
    */*) fail "MW_LITELLM_DB_PASSWORD 不能有 /：它要写进连接串，在那里 / 是主机名结束的地方" ;;
esac
[ "${#MW_NACOS_AUTH_TOKEN}" -ge 43 ] || fail "MW_NACOS_AUTH_TOKEN 太短：原文至少 32 字节，再做 Base64"

host="${MW_ADVERTISE_HOST:-}"
case "$host" in
    "" | 0.0.0.0) fail "MW_ADVERTISE_HOST 要写服务访问这台机器用的主机名或 IPv4 地址" ;;
    *[!A-Za-z0-9.-]*) fail "MW_ADVERTISE_HOST 只写主机名或 IPv4 地址，不带协议与端口" ;;
    localhost | 127.*) echo "prepare：注意，MW_ADVERTISE_HOST 是回环地址，别的机器和容器里的服务都连不上" >&2 ;;
esac
# broker 与 Seata 在容器里也要解析它。只写在宿主机 hosts 文件里的名字，容器里解析不到。
getent ahosts "$host" >/dev/null || fail "容器里解析不了 MW_ADVERTISE_HOST，改用 IPv4 地址或 DNS 里有的名字"
case "${MW_PUBLIC_HOST:-}" in
    *[!A-Za-z0-9.-]*) fail "MW_PUBLIC_HOST 只写域名，不带协议与端口" ;;
esac

port="${MW_ROCKETMQ_BROKER_PORT:-}"
case "$port" in
    "" | *[!0-9]*) fail "MW_ROCKETMQ_BROKER_PORT 不是端口号" ;;
esac
# broker 还占用这个端口加 1 与减 2 的两个端口，所以两头都要留余量。
{ [ "$port" -ge 1026 ] && [ "$port" -le 65000 ]; } || fail "MW_ROCKETMQ_BROKER_PORT 要在 1026 到 65000 之间"

# provision 在 broker 容器里以 uid 3000 执行 init/rocketmq 下的脚本，只能靠“其他用户”的读权限。
unreadable=$(find "$init_root/rocketmq" \( -type f ! -perm -004 \) -o \( -type d ! -perm -005 \))
[ -z "$unreadable" ] || fail "init/rocketmq 有其他用户读不到的文件，在编排目录执行 chmod -R a+rX init 后再起"

# 开着的可选分组，两头都带逗号，好按“,名字,”找。写法对不对，bootstrap.py 已经核对过。
FLEET_GROUPS=",$(printf '%s' "${MW_PROFILES:-}" | tr -d ' \t'),"
# 运行日志的数据流，写法与 init/elasticsearch/init.sh 的相同。
FLEET_LOG_STREAM="$(printf '%s' "${MW_HOME_ENV:-}" | tr - _)_runtime_log"
# 浏览器用的主机名，也是登录令牌的签发地址用的那个。Keycloak 的证书换不换成正式的，里面都有它。
FLEET_PUBLIC_HOST="${MW_PUBLIC_HOST:-$host}"
export FLEET_GROUPS FLEET_LOG_STREAM FLEET_PUBLIC_HOST

opened() { # 这个可选分组开着没有
    case "$FLEET_GROUPS" in
        *",$1,"* | *,all,*) return 0 ;;
    esac
    return 1
}

own_dir() { # 数据根里的目录 属主 权限（缺省只有属主进得去）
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
    chmod "${3:-0700}" "$directory"
}

# 模板里写 @键名@，值从环境变量来；有一个键没有值就整份失败。
# “#@if 分组”到“#@end”之间的行，开着那个分组才留下，标记自己不留；两个标记各占一行，不能套。
substitute='
BEGIN { keep = 1 }
/^ *#@if [a-z-]+$/ { keep = index(ENVIRON["FLEET_GROUPS"], "," $2 ",") || index(ENVIRON["FLEET_GROUPS"], ",all,"); next }
/^ *#@end$/ { keep = 1; next }
!keep { next }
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

# 属主是各镜像自己的运行用户：postgres 与 redis 都是 999，rocketmq 是 3000，neo4j 是 7474，rustfs 是 10001，
# elasticsearch 与 kibana 是 1000，litellm 是 65534，两个采集器与 jaeger 是 10001（9 个服务也是，service-logs 由它们写），
# grafana 是 472，证书代理是 100、组 1000，其余以 root 运行。prometheus 是 65534，主组用证书代理的。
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
own_dir neo4j/data 7474:7474
own_dir neo4j/logs 7474:7474
own_dir rustfs/data 10001:10001
own_dir elasticsearch/data 1000:0
own_dir kibana/data 1000:0
own_dir kibana/config 1000:0
own_dir litellm/config 65534:65534
own_dir litellm/init 0:0
own_dir collector/config 10001:10001
own_dir collector/secrets 10001:10001
own_dir log-agent/config 10001:10001
own_dir log-agent/state 10001:10001
own_dir service-logs 10001:10001
own_dir jaeger/config 10001:10001
own_dir jaeger/data 10001:10001
own_dir prometheus/config 65534:1000
own_dir prometheus/secrets 65534:1000
own_dir prometheus/data 65534:1000
own_dir prometheus/agent 100:1000
# 证书代理往这里写，Prometheus 靠组读。
own_dir prometheus/certs 100:1000 0750
own_dir grafana/data 472:0
# 父目录也要单独列：不列，它就是 root 的，Grafana 进不去。
own_dir grafana/provisioning 472:0
own_dir grafana/provisioning/datasources 472:0
own_dir grafana/provisioning/dashboards 472:0
own_dir grafana/provisioning/alerting 472:0
own_dir grafana/dashboards 472:0

render redis/redis.conf.template redis/config/redis.conf 999:999
render rocketmq/broker.conf.template rocketmq-broker/config/broker.conf 3000:3000
render kibana/kibana.yml kibana/config/kibana.yml 1000:0
render litellm/config.yaml litellm/config/config.yaml 65534:65534
render litellm/fleet_safe_logger.py litellm/config/fleet_safe_logger.py 65534:65534

# 监控的配置里有令牌，也要按开着的分组取舍，所以没开就不放。
if opened monitoring; then
    render observability/otlp_token collector/secrets/otlp_token 10001:10001
    render observability/collector.yaml collector/config/collector.yaml 10001:10001
    render observability/collector.local.yaml collector/config/collector.local.yaml 10001:10001
    render observability/collector-agent.yaml log-agent/config/collector-agent.yaml 10001:10001
    render observability/collector-agent.local.yaml log-agent/config/collector-agent.local.yaml 10001:10001
    render observability/jaeger.yaml jaeger/config/jaeger.yaml 10001:10001
    # 令牌与规则在前：Prometheus 看见配置变了就重读，那时它们要已经在了。
    render observability/actuator_token prometheus/secrets/actuator_token 65534:1000
    if opened ai; then
        render observability/litellm_metrics_token prometheus/secrets/litellm_metrics_token 65534:1000
    fi
    if opened engine; then
        render observability/prometheus_client_secret prometheus/secrets/prometheus_client_secret 65534:1000
    fi
    render observability/alerts.yaml prometheus/config/alerts.yaml 65534:1000
    render observability/prometheus.yml prometheus/config/prometheus.yml 65534:1000
    render observability/prometheus-agent.hcl prometheus/agent/agent.hcl 100:1000
    render observability/grafana/datasources.yaml grafana/provisioning/datasources/fleet.yaml 472:0
    render observability/grafana/dashboards.yaml grafana/provisioning/dashboards/fleet.yaml 472:0
    render observability/grafana/alerting.yaml grafana/provisioning/alerting/fleet.yaml 472:0
    render observability/grafana/fleet.json grafana/dashboards/fleet.json 472:0
fi
