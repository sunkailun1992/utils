#!/bin/sh
# 对象存储的初始化与核对，用镜像自带的 rc。
# 不带参数：建主环境的桶、只限这一个桶的策略与应用账号，已有的不动，应用账号的口令跟着 .env 走。
# check：用应用账号写、读、列、删各一次，再确认越权的、口令不对的都做不成；用到的临时桶与对象当场删掉，删不掉就算没通过。
# 口令只写在内存盘上，不进命令行；输出只有名字与结果。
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
# 容器里用缺省值，只有用例会改。rc 的别名文件放在 HOME 下。
HOME="${FLEET_WORK_DIR:-/run/init}"
export HOME
cd "$HOME"

bucket="${MW_HOME_ENV:?}-files"
account="${MW_HOME_ENV}-ai"
policy="${MW_HOME_ENV}-files-rw"

fail() {
    echo "$1" >&2
    exit 1
}

run() { # 在做什么 命令…
    what="$1"
    shift
    "$@" >/dev/null || fail "${what}没有成功（rc 退出码 $?）"
}

random() { # 几个字节；输出两倍长的十六进制
    od -An -v -N "$1" -tx1 /dev/urandom | tr -d ' \n'
}

server() { # 别名 身份
    printf '{"name":"%s","endpoint":"%s","region":"us-east-1","signature":"v4","bucket_lookup":"path","ca_bundle":"%s",%s}' \
        "$1" "${RUSTFS_ENDPOINT:?}" "${RUSTFS_CA_FILE:?}" "$2"
}

keys() { # 账号 口令
    printf '"credentials":{"access_key":"%s","secret_key":"%s"}' "$1" "$2"
}

{
    printf '{"schema_version":1,"aliases":['
    server root "$(keys "${RUSTFS_ROOT_USER:?}" "${RUSTFS_ROOT_PASSWORD:?}")"
    printf ','
    server app "$(keys "$account" "${RUSTFS_APP_PASSWORD:?}")"
    printf ','
    server stranger "$(keys "$account" "not-$RUSTFS_APP_PASSWORD")"
    printf ','
    server anonymous '"anonymous":true'
    printf ']}'
} >servers.json
run "登记服务器地址" rc alias import --replace servers.json
rm -f servers.json

set_password() {
    run "设 $account 的口令" rc admin user passwd root "$account" --password-from-env RUSTFS_APP_PASSWORD
}

initialize() {
    run "建桶 $bucket" rc bucket create --ignore-existing "root/$bucket"
    sed "s/@BUCKET@/$bucket/g" "$here/app-policy.json" >policy.json
    run "写策略 $policy" rc admin policy create root "$policy" policy.json
    code=0
    rc admin user info root "$account" >/dev/null 2>&1 || code=$?
    case "$code" in
        0) ;;
        5)
            # rc 建账号时口令只能写在命令行上：先给一个随机的，马上换成从环境变量取的那个。
            run "建账号 $account" rc admin user add root "$account" "$(random 20)"
            set_password
            ;;
        *) fail "查不了账号 ${account}（rc 退出码 ${code}）" ;;
    esac
    run "给 $account 挂策略" rc admin policy attach root "$policy" --user "$account"
    code=0
    rc object list "app/$bucket/" >/dev/null 2>&1 || code=$?
    case "$code" in
        0) ;;
        4)
            # 口令不对也是这个退出码：.env 里换过口令。
            set_password
            run "用 $account 列桶 $bucket" rc object list "app/$bucket/"
            ;;
        *) fail "用 $account 列不了桶 ${bucket}（rc 退出码 ${code}）" ;;
    esac
    echo "桶 $bucket 与应用账号 $account 都在"
}

# 越权的事要被拒绝。rc 的退出码 4 才是没有权限，连不上、找不到之类的都不算数。
refused() { # 谁做什么 命令…
    what="$1"
    shift
    code=0
    "$@" >/dev/null 2>&1 || code=$?
    case "$code" in
        4) ;;
        0) fail "${what}，没有被拒绝" ;;
        *) fail "${what}，本该因为没有权限被拒绝，却是别的错（rc 退出码 ${code}）" ;;
    esac
}

clean() {
    rc object remove "root/$bucket/$mark" >/dev/null 2>&1 || :
    for name in "$spare" "$spare-denied"; do
        rc bucket remove --force "root/$name" >/dev/null 2>&1 || :
    done
}

check() {
    mark="fleet-check-$(random 8)"
    spare="${MW_HOME_ENV}-check-$(random 4)"
    trap clean EXIT
    trap 'exit 1' HUP INT TERM
    printf '%s' "$mark" >probe

    run "应用账号写 $bucket" rc object copy ./probe "app/$bucket/$mark"
    [ "$(rc object show "app/$bucket/$mark")" = "$mark" ] || fail "应用账号写进 $bucket 的对象读不回来"
    run "应用账号列 $bucket" rc object list "app/$bucket/"
    refused "匿名读 $bucket 里的对象" rc object show "anonymous/$bucket/$mark"
    run "应用账号删 $bucket 里的对象" rc object remove "app/$bucket/$mark"

    refused "应用账号建桶" rc bucket create "app/$spare-denied"
    run "管理员建临时桶" rc bucket create "root/$spare"
    run "管理员写临时桶" rc object copy ./probe "root/$spare/$mark"
    refused "应用账号读别的桶" rc object show "app/$spare/$mark"
    refused "应用账号列别的桶" rc object list "app/$spare/"
    refused "应用账号写别的桶" rc object copy ./probe "app/$spare/$mark"
    refused "应用账号删别的桶里的对象" rc object remove "app/$spare/$mark"
    refused "应用账号管账号" rc admin user list app
    refused "口令不对时列 $bucket" rc object list "stranger/$bucket/"
    run "删临时桶" rc bucket remove --force "root/$spare"
    echo "写、读、列、删都正常，应用账号只碰得到 ${bucket}，口令不对的与匿名的都进不去"
}

"${1:-initialize}"
