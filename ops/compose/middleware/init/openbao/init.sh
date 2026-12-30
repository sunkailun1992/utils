#!/bin/sh
# 一次性任务 openbao-init：初始化 OpenBao、核对审计、把主环境的中间 CA 放进 PKI，再把监听证书换成 PKI 签的 spiffe://<主环境>/openbao。
# 说明见 README 的“TLS 与身份”。之后的角色、策略、认证方式由 ops/openbao/terraform 管。
#
# 在 OpenBao 镜像里以 root 跑，只用 busybox 与 bao；与 openbao 共用进程命名空间，换好证书后给它的 PID 1 发 SIGHUP
# （dumb-init 转给 bao server，重读证书与审计配置、不重启）。
# 每次 up 都会跑：监听证书剩余超过 10 天就不动，不到 10 天（tls-init 留了记号）就续签；有 openbao-agent 的主机上平时由它续签，
# 这里没有可用的令牌也不要紧。每一步先看做过没有，中途断了重跑即可。输出只有名字与状态。
set -eu
umask 077

# 这几个可以换，供测试用
DATA=${FLEET_DATA_DIR:-/fleet-data}
OPENBAO_PID=${FLEET_OPENBAO_PID:-1}
WAIT_SECONDS=${FLEET_WAIT_SECONDS:-300}

ENV_NAME=${MW_HOME_ENV:?缺少 MW_HOME_ENV}
OPENBAO_OWNER=100:1000

IDENTITY=$DATA/tls/identity
OPERATOR=$DATA/openbao/operator
LISTENER=$DATA/openbao/tls
STATE=$DATA/openbao/state
# tls-init 留的记号：监听证书剩不到 10 天
DUE=$STATE/listener-due

SERVER_NAME=openbao.$ENV_NAME.internal
export BAO_TLS_SERVER_NAME="$SERVER_NAME"
export BAO_CACERT="$LISTENER/ca.pem"

say() { printf 'openbao-init：%s\n' "$*"; }
die() {
  printf 'openbao-init：%s\n' "$*" >&2
  exit 1
}
now() { date +%s; }

# 每秒试一次，直到成功或到时限。
wait_until() { # 秒数 命令
  limit=$(($(now) + $1))
  until "$2"; do
    [ "$(now)" -lt "$limit" ] || return 1
    sleep 1
  done
}

# bao status 退出 0 是已解封，2 是封着（没初始化也算，看输出里的 initialized），1 是连不上或出错。
# 不用 bao operator init -status：它连不上时也退出 2，与没初始化分不开。
NUDGED=no
reachable() {
  code=0
  answer=$(bao status -format=json 2>&1) || code=$?
  case $code/$answer in
    [02]/*'"initialized": true'*) INITIALIZED=yes ;;
    [02]/*'"initialized": false'*) INITIALIZED=no ;;
    1/*x509:*)
      # 监听起来了、证书却过不了校验：进程手里还是过期的那张。tls-init 已经把引导证书放回去了，让它重读一次
      [ "$NUDGED" = yes ] || kill -HUP "$OPENBAO_PID"
      NUDGED=yes
      return 1
      ;;
    *) return 1 ;;
  esac
}
unsealed() { bao status >/dev/null 2>&1; }
# 只信身份根也连得上，说明监听已经是 PKI 签的证书。
on_identity_certificate() { BAO_CACERT="$IDENTITY/root.pem" bao status >/dev/null 2>&1; }
audited() { bao audit list -format=json 2>/dev/null | grep -q '"file/"'; }
# openbao-agent 签过证书就有它的缓存：这台主机上由它续签。
has_agent() { [ -s "$LISTENER/agent-cache.pem" ]; }

# 依次试几个令牌文件，用第一个有效的。
use_token() {
  for TOKEN_FILE in "$@"; do
    [ -s "$TOKEN_FILE" ] || continue
    BAO_TOKEN=$(cat "$TOKEN_FILE")
    export BAO_TOKEN
    if bao token lookup >/dev/null 2>&1; then return 0; fi
  done
  unset BAO_TOKEN
  return 1
}

# 从 bao -format=json 的输出里取一个顶格字段；字符串里的 \n 留给 printf %b。
text_field() { printf '%s\n' "$REPLY_JSON" | sed -n "s/^[[:space:]]*\"$1\": \"\(.*\)\",*\$/\1/p"; }

ensure_pki() {
  mounts=$(bao secrets list -format=json)
  case $mounts in
    *'"pki/"'*) ;;
    *)
      # 说明与期限同 ops/openbao/terraform/pki.tf，Terraform 接管时没有差异
      bao secrets enable -description="$ENV_NAME workload identities (intermediate CA signed by the offline root)" \
        -max-lease-ttl=43800h pki >/dev/null
      say "PKI 已挂载"
      ;;
  esac
  if ! bao list pki/issuers >/dev/null 2>&1; then
    cat "$IDENTITY/intermediate.pem" "$IDENTITY/intermediate.key" | bao write pki/config/ca pem_bundle=- >/dev/null
    say "中间 CA 已导入"
  fi
  if ! bao read pki/roles/openbao >/dev/null 2>&1; then
    # 参数同 ops/openbao/terraform/pki.tf 的 openbao 角色，改一处要改两处（有用例核对）
    bao write pki/roles/openbao \
      issuer_ref=default \
      allowed_uri_sans="spiffe://$ENV_NAME/openbao" \
      allowed_domains="openbao,$SERVER_NAME" \
      allow_bare_domains=true \
      allow_subdomains=false \
      allow_glob_domains=false \
      allow_any_name=false \
      allow_localhost=false \
      allow_ip_sans=false \
      enforce_hostnames=true \
      key_type=ec \
      key_bits=256 \
      ttl=2592000 \
      max_ttl=2592000 \
      server_flag=true \
      client_flag=false \
      code_signing_flag=false \
      email_protection_flag=false \
      no_store=false \
      require_cn=true \
      use_csr_common_name=false \
      use_csr_sans=false >/dev/null
    say "PKI 角色 openbao 已建"
  fi
}

# 签一张 30 天的监听证书换上去，让 OpenBao 重读，再确认换成了。
renew_listener() {
  REPLY_JSON=$(bao write -format=json pki/issue/openbao common_name="$SERVER_NAME" \
    uri_sans="spiffe://$ENV_NAME/openbao" ttl=720h)
  certificate=$(text_field certificate)
  private_key=$(text_field private_key)
  [ -n "$certificate" ] && [ -n "$private_key" ] || die "pki/issue/openbao 的返回里缺证书或私钥"
  # 叶子在前、中间 CA 在后
  {
    printf '%b\n' "$certificate"
    cat "$IDENTITY/intermediate.pem"
  } >"$LISTENER/server.pem.part"
  printf '%b\n' "$private_key" >"$LISTENER/server.key.part"
  chown "$OPENBAO_OWNER" "$LISTENER/server.pem.part" "$LISTENER/server.key.part"
  chmod 0644 "$LISTENER/server.pem.part"
  chmod 0600 "$LISTENER/server.key.part"
  mv -f "$LISTENER/server.key.part" "$LISTENER/server.key"
  mv -f "$LISTENER/server.pem.part" "$LISTENER/server.pem"
  kill -HUP "$OPENBAO_PID"
  wait_until 60 on_identity_certificate || die "换上 PKI 签的监听证书后仍连不上：看 openbao 容器的日志"
  rm -f "$DUE"
  say "监听证书已换成 PKI 签的 spiffe://$ENV_NAME/openbao，30 天"
}

# 续签用的令牌：只有策略 openbao-issue，周期 768 小时（系统上限），每次 up 顺延。
ensure_renew_token() {
  if [ "$TOKEN_FILE" = "$STATE/renew-token" ]; then
    bao token renew >/dev/null 2>&1 || say "续签令牌顺延不了，下次续签前要换一个"
    return 0
  fi
  # 策略正文同 ops/openbao/terraform/policies.tf
  printf '%s' 'path "pki/issue/openbao" { capabilities = ["update"] }' | bao policy write openbao-issue - >/dev/null
  bao token create -orphan -policy=openbao-issue -period=768h -display-name=openbao-init -field=token >"$STATE/renew-token.part"
  mv -f "$STATE/renew-token.part" "$STATE/renew-token"
  say "续签令牌已建"
}

wait_until "$WAIT_SECONDS" reachable || die "一直连不上 OpenBao：看 openbao 容器的日志"

# 中间 CA 的私钥还在，说明首次初始化没做完。
if [ ! -e "$IDENTITY/intermediate.key" ]; then
  [ "$INITIALIZED" = yes ] || die "OpenBao 的库是空的，中间 CA 的私钥却已经用过并删除：这不是原来那个库，先恢复库；真要从头来见 README"
  wait_until "$WAIT_SECONDS" unsealed || die "OpenBao 没有自动解封：看 openbao 容器的日志"
  if [ ! -e "$DUE" ] && on_identity_certificate; then
    if use_token "$STATE/renew-token" "$OPERATOR/root-token"; then
      ensure_renew_token
    elif ! has_agent; then
      say "续签令牌失效了：监听证书剩不到 10 天时要用它续签，在那之前按 README 换一个"
    fi
    say "已初始化，监听证书不用换"
    exit 0
  fi
  if ! use_token "$STATE/renew-token" "$OPERATOR/root-token"; then
    # 有代理的主机上几个月没跑 up，续签令牌就失效了。证书过期过的话，tls-init 刚放回引导证书，代理又连得上了，等它换好
    if has_agent && wait_until "$WAIT_SECONDS" on_identity_certificate; then
      say "这里没有可用的令牌，监听证书留给 openbao-agent 续签"
      exit 0
    fi
    die "监听证书要续签，却没有可用的令牌：" \
      "把一个管理员令牌写进数据根的 openbao/operator/root-token（0600）再跑一次 up，" \
      "失效的 openbao/state/renew-token 会换成新的；跑完删掉 root-token"
  fi
  renew_listener
  ensure_renew_token
  exit 0
fi

if [ "$INITIALIZED" = no ]; then
  [ ! -s "$OPERATOR/init.json" ] || die "OpenBao 的库是空的，openbao/operator/init.json 却还在：确认那份初始化产出不再需要，挪走后重跑"
  rm -f "$OPERATOR/root-token"
  bao operator init -recovery-shares=5 -recovery-threshold=3 -format=json >"$OPERATOR/init.json"
  say "OpenBao 已初始化"
fi
# 产出的属主跟着目录，目录由 tls-init 设成操作者的
operator=$(stat -c '%u:%g' "$OPERATOR")
if [ ! -s "$OPERATOR/root-token" ]; then
  [ -s "$OPERATOR/init.json" ] || die "OpenBao 已初始化，openbao/operator 里却没有 init.json：产出丢了，清空它的库再重跑"
  chown "$operator" "$OPERATOR/init.json"
  REPLY_JSON=$(cat "$OPERATOR/init.json")
  root_token=$(text_field root_token)
  [ -n "$root_token" ] || die "openbao/operator/init.json 里没有 root_token"
  printf '%s\n' "$root_token" >"$OPERATOR/root-token.part"
  chown "$operator" "$OPERATOR/root-token.part"
  mv -f "$OPERATOR/root-token.part" "$OPERATOR/root-token"
fi

wait_until "$WAIT_SECONDS" unsealed || die "OpenBao 没有自动解封：看 openbao 容器的日志"
use_token "$OPERATOR/root-token" || die "openbao/operator/root-token 无效，首次初始化还没做完：用恢复密钥生成一个新的放进去，再重跑"

# 声明式审计在启动与收到 SIGHUP 时应用；启动时库还没初始化，这里补一次。
if ! audited; then
  kill -HUP "$OPENBAO_PID"
  wait_until 60 audited || die "审计没有打开：看 openbao 容器的日志，数据根的 openbao/audit 要能写"
fi
say "审计已打开"

ensure_pki
renew_listener
ensure_renew_token
rm -f "$IDENTITY/intermediate.key"
say "首次初始化完成。openbao/operator 里的产出与 openbao/seal 里的封印密钥要另存一份，保管办法见 README"
