#!/bin/sh
# 一次性任务 tls-init：在数据根下备好 TLS 与身份要用的文件，见 README 的“TLS 与身份”。在 postgres 镜像里以 root 跑，只用 sh 与 openssl。
#
# 每次 up 都会跑，第二次起不改变任何东西：引导 CA、身份根、封印密钥、OpenBao 配置有了就不动；三张引导证书只在名字变了、
# 60 天内到期、不是当前引导 CA 签的或与私钥不配时重签；公开材料与权威文件一致就不写。输出只有名字与状态。
set -eu
umask 077
# 字符范围按字节比较，不受语言环境影响
LC_ALL=C
export LC_ALL

# 两个目录可以换，供测试用
DATA=${FLEET_DATA_DIR:-/fleet-data}
INIT=${FLEET_INIT_DIR:-/fleet-init}
ENV_NAME=${MW_HOME_ENV:-}
HOST=${MW_ADVERTISE_HOST:-}

# 官方镜像里的用户与组
KEYCLOAK_OWNER=1000:0
OPENBAO_OWNER=100:1000
RUSTFS_OWNER=10001:10001

IDENTITY=$DATA/tls/identity
OPERATOR=$DATA/openbao/operator
LISTENER=$DATA/openbao/tls
CA_CERT=$DATA/tls/bootstrap-ca.pem
CA_KEY=$DATA/tls/bootstrap-ca.key

say() { printf 'tls-init：%s\n' "$*"; }
die() {
  printf 'tls-init：%s\n' "$*" >&2
  exit 1
}

# 环境名的规则与 ops/scripts/fleet_environment.py 相同：它同时是信任域和 DNS 标签。
case $ENV_NAME in
  '' | *[!a-z0-9-]*) die "MW_HOME_ENV 不是合规的环境名" ;;
esac
printf '%s\n' "$ENV_NAME" | grep -Eq '^[a-z]([a-z0-9-]{0,30}[a-z0-9])?$' || die "MW_HOME_ENV 不是合规的环境名"

# 对外地址写进证书：IPv4 写成 IP SAN，其余当主机名。IPv6 字面量在各组件的地址写法里都要加方括号，不支持，用主机名代替。
case $HOST in
  '') die "MW_ADVERTISE_HOST 是空的" ;;
  *:*) die "MW_ADVERTISE_HOST 不支持 IPv6 字面量，也不要带端口；给主机名或 IPv4 地址" ;;
  *[!A-Za-z0-9.-]*) die "MW_ADVERTISE_HOST 不是主机名或 IPv4 地址" ;;
esac
if printf '%s\n' "$HOST" | grep -Eq '^[0-9]{1,3}(\.[0-9]{1,3}){3}$'; then
  HOST_SAN=IP:$HOST
else
  HOST_SAN=DNS:$HOST
fi

# 换主环境名等于换一个 OpenBao：信任域、中间 CA 的名字约束、已签出的身份全都跟着它，这里不支持原地改。
if [ -f "$IDENTITY/root.pem" ] && [ "$(cat "$IDENTITY/home-env")" != "$ENV_NAME" ]; then
  die "这份数据是给主环境 $(cat "$IDENTITY/home-env") 建的，MW_HOME_ENV 不能改成 ${ENV_NAME}；要换就另起一个数据根"
fi

own() { # 路径 属主 权限
  chown "$2" "$1"
  chmod "$3" "$1"
}

ensure_dir() { # 目录 属主 权限
  [ -d "$1" ] || mkdir "$1"
  own "$1" "$2" "$3"
}

# 内容不同才写：先写同目录的临时文件再改名，正在读它的进程不会读到半份。属主与权限每次都校正。
put() { # 来源 目标 属主 权限
  if [ -f "$2" ] && cmp -s "$1" "$2"; then
    own "$2" "$3" "$4"
    return 0
  fi
  cp "$1" "$2.part"
  own "$2.part" "$3" "$4"
  mv -f "$2.part" "$2"
}

# openssl 平时的提示不输出，失败时才放出来。
ssl() {
  openssl "$@" >/dev/null 2>"$WORK/openssl.log" || {
    cat "$WORK/openssl.log" >&2
    die "openssl $1 失败"
  }
}

new_key() { ssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$1"; }

render() { # 模板 [CN] [SAN]
  sed -e "s|__ENV__|$ENV_NAME|g" -e "s|__CN__|${2:-}|g" -e "s|__SAN__|${3:-}|g" "$INIT/tls/$1"
}

sign() { # 请求 CA证书 CA私钥 天数 配置 扩展段 产出
  ssl x509 -req -in "$1" -CA "$2" -CAkey "$3" -set_serial "0x$(openssl rand -hex 16)" -sha256 -days "$4" \
    -extfile "$5" -extensions "$6" -out "$7"
}

# 证书与私钥是一对：两边的公钥一样。
paired() { # 证书 私钥
  [ -f "$1" ] && [ -f "$2" ] || return 1
  of_certificate=$(openssl x509 -in "$1" -noout -pubkey 2>/dev/null) || return 1
  of_key=$(openssl pkey -in "$2" -pubout 2>/dev/null) || return 1
  [ "$of_certificate" = "$of_key" ]
}

valid_for() { openssl x509 -in "$1" -noout -checkend "$2" >/dev/null 2>&1; } # 证书 秒数

# 初始化产出归操作者，免得他要 root 才读得到：数据根是谁建的就归谁；数据根归 root 时看部署目录是谁的。
operator_owner() {
  for candidate in "$DATA" "$INIT/openbao"; do
    owner=$(stat -c '%u:%g' "$candidate")
    case $owner in
      0:*) ;;
      *)
        printf '%s\n' "$owner"
        return 0
        ;;
    esac
  done
  printf '0:0\n'
}

server_certificate() { # 目录名 CN SAN 属主 [证书文件名 私钥文件名]
  dir=$DATA/tls/$1
  certificate=$dir/${5:-server.pem}
  key=$dir/${6:-server.key}
  reason=
  if ! paired "$certificate" "$key"; then
    reason="还没有，或与私钥不配"
  elif [ "$(cat "$dir/san.txt" 2>/dev/null || :)" != "$3" ]; then
    reason="名字变了"
  elif ! valid_for "$certificate" 5184000; then
    reason="60 天内到期"
  elif ! openssl verify -CAfile "$CA_CERT" "$certificate" >/dev/null 2>&1; then
    reason="不是当前引导 CA 签的"
  fi
  if [ -z "$reason" ]; then
    own "$key" "$4" 0600
    own "$certificate" "$4" 0644
    say "$1 的引导证书不用换"
    return 0
  fi
  render server.cnf "$2" "$3" >"$WORK/server.cnf"
  new_key "$WORK/server.key"
  ssl req -new -key "$WORK/server.key" -sha256 -config "$WORK/server.cnf" -out "$WORK/server.csr"
  sign "$WORK/server.csr" "$CA_CERT" "$CA_KEY" 825 "$WORK/server.cnf" v3_server "$WORK/server.pem"
  printf '%s\n' "$3" >"$WORK/san.txt"
  put "$WORK/server.key" "$key" "$4" 0600
  put "$WORK/server.pem" "$certificate" "$4" 0644
  put "$WORK/san.txt" "$dir/san.txt" "$4" 0644
  say "$1 的引导证书已签（${reason}）"
}

OPERATOR_OWNER=$(operator_owner)

ensure_dir "$DATA/tls" 0:0 0700
ensure_dir "$DATA/tls/keycloak" "$KEYCLOAK_OWNER" 0700
ensure_dir "$DATA/tls/openbao" 0:0 0700
ensure_dir "$DATA/tls/rustfs" "$RUSTFS_OWNER" 0700
ensure_dir "$IDENTITY" 0:0 0700
ensure_dir "$DATA/openbao" 0:0 0755
ensure_dir "$DATA/openbao/config" 0:1000 0750
ensure_dir "$DATA/openbao/seal" "$OPENBAO_OWNER" 0700
ensure_dir "$LISTENER" "$OPENBAO_OWNER" 0750
ensure_dir "$DATA/openbao/audit" "$OPENBAO_OWNER" 0700
ensure_dir "$DATA/openbao/plugins" 0:0 0755
ensure_dir "$DATA/openbao/run" 0:1000 0750
ensure_dir "$OPERATOR" "$OPERATOR_OWNER" 0700
ensure_dir "$DATA/openbao/state" 0:0 0700
ensure_dir "$DATA/public" 0:0 0755

WORK=$DATA/tls/.work
rm -rf "$WORK"
mkdir "$WORK"
trap 'rm -rf "$WORK"' EXIT
trap 'exit 1' HUP INT TERM

# 引导 CA：只签 Keycloak 与 RustFS 的证书、OpenBao 首次启动的证书。证书最后写，有它就算建好了。
if [ -f "$CA_CERT" ]; then
  [ -f "$CA_KEY" ] || die "有 tls/bootstrap-ca.pem 却没有它的私钥：从备份放回 tls/bootstrap-ca.key；" \
    "没有备份就删掉证书重跑，会建一个新的引导 CA，之后要重新发布环境配置并重启服务"
  say "引导 CA 已有"
else
  render bootstrap-ca.cnf >"$WORK/bootstrap-ca.cnf"
  new_key "$WORK/bootstrap-ca.key"
  ssl req -x509 -new -key "$WORK/bootstrap-ca.key" -sha256 -days 3652 -config "$WORK/bootstrap-ca.cnf" \
    -out "$WORK/bootstrap-ca.pem"
  put "$WORK/bootstrap-ca.key" "$CA_KEY" 0:0 0600
  put "$WORK/bootstrap-ca.pem" "$CA_CERT" 0:0 0644
  say "引导 CA 已建"
fi

server_certificate keycloak keycloak "DNS:keycloak,DNS:localhost,IP:127.0.0.1,$HOST_SAN" "$KEYCLOAK_OWNER"
server_certificate openbao "openbao.$ENV_NAME.internal" \
  "DNS:openbao,DNS:openbao.$ENV_NAME.internal,DNS:localhost,IP:127.0.0.1,$HOST_SAN" 0:0
# RustFS 只认这两个文件名。没开 storage 分组时也签，以后打开就能用。
server_certificate rustfs rustfs "DNS:rustfs,DNS:localhost,IP:127.0.0.1,$HOST_SAN" "$RUSTFS_OWNER" rustfs_cert.pem rustfs_key.pem

# 身份根与中间 CA：根的私钥交给操作者保管，中间 CA 的私钥由 openbao-init 导进 OpenBao 后删掉。
# 根证书最后写，有它就算建好了，之后绝不重建：各服务只信这一张根。
if [ -f "$IDENTITY/root.pem" ]; then
  say "身份根已有"
else
  render identity-root.cnf >"$WORK/identity-root.cnf"
  render identity-intermediate.cnf >"$WORK/identity-intermediate.cnf"
  new_key "$WORK/identity-root.key"
  ssl req -x509 -new -key "$WORK/identity-root.key" -sha256 -days 3652 -config "$WORK/identity-root.cnf" \
    -out "$WORK/identity-root.pem"
  new_key "$WORK/intermediate.key"
  ssl req -new -key "$WORK/intermediate.key" -sha256 -config "$WORK/identity-intermediate.cnf" -out "$WORK/intermediate.csr"
  sign "$WORK/intermediate.csr" "$WORK/identity-root.pem" "$WORK/identity-root.key" 1826 \
    "$WORK/identity-intermediate.cnf" v3_intermediate "$WORK/intermediate.pem"
  ssl verify -CAfile "$WORK/identity-root.pem" "$WORK/intermediate.pem"
  printf '%s\n' "$ENV_NAME" >"$WORK/home-env"
  put "$WORK/identity-root.key" "$OPERATOR/identity-root.key" "$OPERATOR_OWNER" 0600
  put "$WORK/identity-root.pem" "$OPERATOR/identity-root.pem" "$OPERATOR_OWNER" 0644
  put "$WORK/intermediate.key" "$IDENTITY/intermediate.key" 0:0 0600
  put "$WORK/intermediate.pem" "$IDENTITY/intermediate.pem" 0:0 0644
  put "$WORK/home-env" "$IDENTITY/home-env" 0:0 0644
  put "$WORK/identity-root.pem" "$IDENTITY/root.pem" 0:0 0644
  say "身份根与中间 CA 已建，信任域 $ENV_NAME"
fi

# 公开材料：给 JVM 的引导 CA、只有一张根的信任包、信任包指纹（根证书 DER 的 SHA-256，fleet-identity 按它核对）。
ssl x509 -in "$IDENTITY/root.pem" -outform DER -out "$WORK/root.der"
openssl dgst -sha256 -r "$WORK/root.der" | cut -d' ' -f1 >"$WORK/trust-bundle.sha256"
grep -Eq '^[0-9a-f]{64}$' "$WORK/trust-bundle.sha256" || die "算不出信任包指纹"
put "$CA_CERT" "$DATA/public/bootstrap-ca.pem" 0:0 0644
put "$IDENTITY/root.pem" "$DATA/public/trust-bundle.pem" 0:0 0644
put "$WORK/trust-bundle.sha256" "$DATA/public/trust-bundle.sha256" 0:0 0644

# 容器里的 bao 命令与 openbao-init 核对监听证书用的 CA：引导证书与 PKI 签的都要认，换证书前后都连得上。
cat "$CA_CERT" "$IDENTITY/root.pem" >"$WORK/listener-ca.pem"
put "$WORK/listener-ca.pem" "$LISTENER/ca.pem" "$OPENBAO_OWNER" 0644

# 监听证书：首次用引导证书起来，之后由 openbao-init 换成 PKI 签的，登记过 openbao-agent 的主机上再由它续签。
# 没有、过期或与私钥不配时放回引导证书，openbao-init 再接着换。
if paired "$LISTENER/server.pem" "$LISTENER/server.key" && valid_for "$LISTENER/server.pem" 0; then
  own "$LISTENER/server.key" "$OPENBAO_OWNER" 0600
  own "$LISTENER/server.pem" "$OPENBAO_OWNER" 0644
  say "OpenBao 的监听证书在位"
else
  put "$DATA/tls/openbao/server.key" "$LISTENER/server.key" "$OPENBAO_OWNER" 0600
  put "$DATA/tls/openbao/server.pem" "$LISTENER/server.pem" "$OPENBAO_OWNER" 0644
  say "OpenBao 的监听先用引导证书"
fi
# 剩不到 10 天就留个记号，openbao-init 见到就续签：OpenBao 的镜像里没有 openssl，它自己看不了证书。
if valid_for "$LISTENER/server.pem" 864000; then
  rm -f "$DATA/openbao/state/listener-due"
else
  : >"$DATA/openbao/state/listener-due"
fi

# OpenBao 与 openbao-agent 要读的脚本和配置，镜像用户的组读得到。
put "$INIT/openbao/serve.sh" "$DATA/openbao/run/serve.sh" 0:1000 0640
put "$INIT/openbao/agent.hcl" "$DATA/openbao/run/agent.hcl" 0:1000 0640

# 封印密钥与服务端配置一起建。密钥写成 64 位十六进制、不带换行（static 封印按文件长度认格式）。
# 已有的配置不覆盖：换封印密钥要改它，盖回去 OpenBao 就解不开封了。
CONFIG=$DATA/openbao/config/openbao.hcl
SEAL_KEY_ID=$ENV_NAME-1
sed -e "s|__ENV__|$ENV_NAME|g" -e "s|__SEAL_KEY_ID__|$SEAL_KEY_ID|g" "$INIT/openbao/openbao.hcl.template" >"$WORK/openbao.hcl"
if [ ! -f "$CONFIG" ]; then
  if [ ! -s "$DATA/openbao/seal/$SEAL_KEY_ID.key" ]; then
    seal_key=$(openssl rand -hex 32)
    printf '%s' "$seal_key" >"$WORK/seal.key"
    put "$WORK/seal.key" "$DATA/openbao/seal/$SEAL_KEY_ID.key" "$OPENBAO_OWNER" 0600
  fi
  put "$WORK/openbao.hcl" "$CONFIG" 0:1000 0640
  say "OpenBao 的封印密钥与配置已建"
else
  current=$(sed -n 's|^[[:space:]]*current_key[[:space:]]*=[[:space:]]*"file:///openbao/seal/\([^"/]*\)".*$|\1|p' "$CONFIG")
  if [ -n "$current" ] && [ ! -s "$DATA/openbao/seal/$current" ]; then
    die "封印密钥 openbao/seal/$current 不见了：从备份放回，没有它库里的数据解不开"
  fi
  if cmp -s "$WORK/openbao.hcl" "$CONFIG"; then
    own "$CONFIG" 0:1000 0640
    say "OpenBao 的封印密钥与配置已有"
  else
    say "openbao/config/openbao.hcl 与模板不同，保留现有的"
  fi
fi
