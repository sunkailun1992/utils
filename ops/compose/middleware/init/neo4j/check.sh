#!/bin/sh
# 核对图库真的能用：写、读、删一个探针节点，APOC 放行的恰好是编排里写的那几个，口令不对进不去。
# 由 bootstrap.py check 在 neo4j 容器里以 root 跑；输出只有结果，没有口令。
set -eu
LC_ALL=C
export LC_ALL

fail() {
    echo "$1" >&2
    exit 1
}

# cypher-shell 自己从这两个环境变量取账号，口令不进命令行。
: "${NEO4J_AUTH:?}"
NEO4J_USERNAME="${NEO4J_AUTH%%/*}"
NEO4J_PASSWORD="${NEO4J_AUTH#*/}"
export NEO4J_USERNAME NEO4J_PASSWORD

# 第一句先清掉上一次中途断掉留下的探针。
round_trip() {
    cypher-shell --format plain <<'CYPHER'
MATCH (probe:FleetCheck) DELETE probe;
CREATE (:FleetCheck {mark: 'written'});
MATCH (probe:FleetCheck {mark: 'written'}) RETURN 'found=' + count(probe) AS answer;
MATCH (probe:FleetCheck) DELETE probe;
MATCH (probe:FleetCheck) RETURN 'left=' + count(probe) AS answer;
CYPHER
}

# 光列出名字不够：没写进 unrestricted 的过程列得出来，跑的时候才报 sandboxed，所以真的调一次。
apoc() {
    cypher-shell --format plain <<'CYPHER'
CALL apoc.meta.data({sample: 10}) YIELD label RETURN 'meta=' + count(label) AS answer;
SHOW PROCEDURES YIELD name WHERE name STARTS WITH 'apoc.' RETURN name;
SHOW FUNCTIONS YIELD name WHERE name STARTS WITH 'apoc.' RETURN name;
CYPHER
}

answers=$(round_trip) || fail "图库登录不上，或执行不了写入。MW_NEO4J_PASSWORD 只在第一次建库时写进去，之后改 .env 不会改它"
case "$answers" in
    *'"found=1"'*'"left=0"'*) ;;
    *) fail "写进图库的节点读不回来，或删不掉" ;;
esac

listed=$(apoc) || fail "APOC 用不了：插件没有装上，或过程没有放行"
loaded=$(printf '%s\n' "$listed" | sed -n 's/^"\(apoc\.[^"]*\)"$/\1/p' | sort -u)
allowed=$(printf '%s\n' "$NEO4J_dbms_security_procedures_allowlist" | tr ',' '\n' | sort -u)
[ "$loaded" = "$allowed" ] || fail "APOC 实际放行的与编排里的名单不同"

code=0
refusal=$(NEO4J_PASSWORD="not-$NEO4J_PASSWORD" cypher-shell 'RETURN 1' </dev/null 2>&1 >/dev/null) || code=$?
[ "$code" != 0 ] || fail "口令不对也能登录图库，认证没有生效"
# 连不上之类的也以非 0 退出，不能当成拒绝。
case "$refusal" in
    *"unauthorized due to authentication failure"*) ;;
    *) fail "故意给错口令时，图库报的是别的错，看不出认证有没有生效" ;;
esac
echo "写、读、删都正常，APOC 只放行名单里的，口令不对会被拒绝"
