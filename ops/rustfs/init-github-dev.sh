#!/bin/sh
# RustFS 的 github-dev 初始化：建桶、应用策略、应用用户，再用应用凭据自查。可以重复执行。
#
# 在一次性容器里跑（镜像 rustfs/rc，自带 jq），由同目录的 run-init.sh 启动：
#   标准输入  orb-rustfs 的环境变量数组（docker inspect 的 {{json .Config.Env}}），只从里面取根凭据；
#   标准输出  只在生成了新的应用密钥时打印一行 {"accessKey":…,"secretKey":…}，由调用方写进 0600 的私有文件；
#   标准错误  每一步 PASS 或 FAIL，不含任何密钥。
# 工作目录要挂内存盘（/run/init），凭据不落盘；容器要用 --log-driver none，否则标准输出会留在日志文件里。
# 进程参数在宿主机的进程列表里看得到，所以密钥只走标准输入、环境变量和内存盘文件。
# 应用用户已经存在时不动它的密钥；要换新密钥（或上次的输出丢了），设 ROTATE_APP_SECRET=1 重跑。
set -eu
umask 077

ENDPOINT=${RUSTFS_ENDPOINT:-https://orb-rustfs:9000}
BUCKET=github-dev-files
APP_USER=github-dev-ai
POLICY=github-dev-files-rw
SOURCE=$(cd "$(dirname "$0")" && pwd)
export HOME=/run/init
cd "$HOME"

pass() { printf 'PASS %s\n' "$1" >&2; }
fail() { printf 'FAIL %s\n' "$1" >&2; exit 1; }

# 命令自己的输出只留在内存盘，这里只报通过与否
expect_ok() {
  label=$1; shift
  code=0; "$@" > out.txt 2>&1 || code=$?
  if [ "$code" -eq 0 ]; then pass "$label"; else fail "$label（rc 退出码 $code）"; fi
}

# rc 的退出码 4 是没有权限，3 是连不上，5 是找不到；后两种不能当成“被拒”
expect_denied() {
  label=$1; shift
  code=0; "$@" > out.txt 2>&1 || code=$?
  if [ "$code" -eq 4 ]; then pass "$label"; else fail "$label（rc 退出码 $code，应为 4）"; fi
}

random_text() { LC_ALL=C tr -dc "$1" < /dev/urandom | head -c "$2"; }

# 别名的凭据从 ALIAS_ACCESS、ALIAS_SECRET 两个环境变量取；空着就是匿名
import_alias() {
  jq -n --arg name "$1" --arg endpoint "$ENDPOINT" --arg ca "$SOURCE/rootCA.pem" '
    {name: $name, endpoint: $endpoint, region: "us-east-1", signature: "v4", bucket_lookup: "path", ca_bundle: $ca}
    + (if (env.ALIAS_SECRET // "") == "" then {anonymous: true}
       else {credentials: {access_key: env.ALIAS_ACCESS, secret_key: env.ALIAS_SECRET}} end)
    | {schema_version: 1, aliases: [.]}' > alias.json
  code=0; rc alias import --replace alias.json > out.txt 2>&1 || code=$?
  rm -f alias.json
  [ "$code" -eq 0 ] || fail "导入别名 $1（rc 退出码 $code）"
}

cat > env.json
ALIAS_ACCESS=$(jq -r '.[] | select(startswith("RUSTFS_ACCESS_KEY=")) | sub("^[^=]*="; "")' env.json)
ALIAS_SECRET=$(jq -r '.[] | select(startswith("RUSTFS_SECRET_KEY=")) | sub("^[^=]*="; "")' env.json)
rm -f env.json
[ -n "$ALIAS_ACCESS" ] && [ -n "$ALIAS_SECRET" ] || fail "标准输入里没有根凭据"
export ALIAS_ACCESS ALIAS_SECRET
import_alias root

expect_ok "桶 $BUCKET" rc bucket create --ignore-existing "root/$BUCKET"
expect_ok "策略 $POLICY" rc admin policy create root "$POLICY" "$SOURCE/app-policy.json"

APP_SECRET=
if ! rc admin user info root "$APP_USER" > out.txt 2>&1; then
  # 建用户的命令只能把密钥写在参数里：先给一个马上作废的随机值，真正的密钥在下面经环境变量设
  expect_ok "新建用户 $APP_USER" rc admin user add root "$APP_USER" "$(random_text 'A-Za-z0-9' 40)"
  ROTATE_APP_SECRET=1
fi
if [ "${ROTATE_APP_SECRET:-0}" = 1 ]; then
  APP_SECRET=$(random_text 'A-Za-z0-9' 40)
  export APP_SECRET
  expect_ok "设置应用密钥" rc admin user passwd root "$APP_USER" --password-from-env APP_SECRET
fi
expect_ok "策略绑定到 $APP_USER" rc admin policy attach root "$POLICY" --user "$APP_USER"

if [ -z "$APP_SECRET" ]; then
  pass "用户已存在，密钥没动；应用凭据不在手上，跳过自查"
  exit 0
fi

ALIAS_ACCESS=$APP_USER ALIAS_SECRET=$APP_SECRET import_alias app
ALIAS_ACCESS= ALIAS_SECRET= import_alias anonymous
mark=$(random_text 'a-z0-9' 12)
object=init-selfcheck-$mark.txt
sentinel=github-dev-sentinel-$mark
cleanup() {
  rc object remove "root/$BUCKET/$object" > /dev/null 2>&1 || true
  rc bucket remove --force "root/$sentinel" > /dev/null 2>&1 || true
}
trap cleanup EXIT
printf '%s' "$mark" > sample.txt

expect_ok "应用：写" rc object copy sample.txt "app/$BUCKET/$object"
rc object show "app/$BUCKET/$object" > read.txt 2> out.txt || fail "应用：读"
if [ "$(cat read.txt)" = "$mark" ]; then pass "应用：读"; else fail "应用：读回的内容不对"; fi
expect_ok "应用：列" rc object list "app/$BUCKET/"
expect_denied "匿名读被拒" rc object show "anonymous/$BUCKET/$object"
expect_ok "应用：删" rc object remove "app/$BUCKET/$object"
expect_denied "应用：建桶被拒" rc bucket create "app/github-dev-denied-$mark"
expect_ok "根：建临时哨兵桶" rc bucket create "root/$sentinel"
expect_ok "根：写哨兵对象" rc object copy sample.txt "root/$sentinel/$object"
expect_denied "应用：读别的桶被拒" rc object show "app/$sentinel/$object"
expect_denied "应用：列别的桶被拒" rc object list "app/$sentinel/"
expect_denied "应用：用户管理被拒" rc admin user list app
expect_ok "根：删哨兵桶" rc bucket remove --force "root/$sentinel"

jq -nc --arg user "$APP_USER" '{accessKey: $user, secretKey: env.APP_SECRET}'
