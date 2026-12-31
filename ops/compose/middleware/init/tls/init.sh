#!/bin/sh
# 一次性任务 tls-init：在数据根下备好 TLS 与身份要用的文件，见 README 的“TLS 与身份”。在 postgres 镜像里以 root 跑，只用 sh 与 openssl。
#
# 每次 up 都会跑，第二次起不改变任何东西：引导 CA、身份根、封印密钥、OpenBao 配置有了就不动；四张引导证书只在名字变了、
# 60 天内到期、不是当前引导 CA 签的或与私钥不配时重签；浏览器连的三处，放了正式证书就用它；公开材料与权威文件一致就不写。
# 输出只有名字与状态。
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
PUBLIC=${MW_PUBLIC_HOST:-}

# 官方镜像里的用户与组
KEYCLOAK_OWNER=1000:0
OPENBAO_OWNER=100:1000
RUSTFS_OWNER=10001:10001
# 管理后台的容器在服务目录里，用这个用户跑，见 compose.web.yaml
WEB_OWNER=101:101

IDENTITY=$DATA/tls/identity
OPERATOR=$DATA/openbao/operator
LISTENER=$DATA/openbao/tls
CA_CERT=$DATA/tls/bootstrap-ca.pem
CA_KEY=$DATA/tls/bootstrap-ca.key
OFFICIAL=$DATA/tls/public

say() { printf 'tls-init：%s\n' "$*"; }
warn() { printf 'tls-init：%s\n' "$*" >&2; }
die() {
  warn "$*"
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
# 浏览器另用一个域名的，它连的三处（登录页、对象存储、管理后台）两个名字都写进证书；OpenBao 只有服务连，不写。
case $PUBLIC in
  *[!A-Za-z0-9.-]*) die "MW_PUBLIC_HOST 只写域名，不带协议与端口" ;;
esac
BROWSER_SAN=$HOST_SAN
[ -z "$PUBLIC" ] || [ "$PUBLIC" = "$HOST" ] || BROWSER_SAN=$HOST_SAN,DNS:$PUBLIC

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
  # 镜像自己信任的公共 CA 不算数：刚拿走正式证书时，留在这里的就是它们签的
  elif ! openssl verify -CAfile "$CA_CERT" -no-CApath -no-CAstore -no_check_time "$certificate" >/dev/null 2>&1; then
    reason="不是当前引导 CA 签的"
  elif ! valid_for "$certificate" 5184000; then
    reason="60 天内到期"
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

# 正式证书由人放进 tls/public：cert.pem 是自己那张、后面接着中间证书，key.pem 是私钥，ca.pem 是这条链的根证书。
# 先核对再动手：换上才发现不对，登录页就打不开了。
official_trusted() { # openssl verify 另加的选项；不行时原因在 reason 里
  # 只认给的这张根证书，规则用严格的：引擎与核对脚本用的 Python 就是这么严
  checked=$(openssl verify "$@" -x509_strict -CAfile "$WORK/official-ca.pem" -no-CApath -no-CAstore -untrusted "$OFFICIAL/cert.pem" \
    -purpose sslserver -verify_hostname "$PUBLIC" "$OFFICIAL/cert.pem" 2>&1) && return 0
  reason=$(printf '%s\n' "$checked" | sed -n 's/^error .* depth lookup: *//p' | head -n 1)
  return 1
}

official_certificate() { # 没放返回 1；放了却用不了就停下，正在用的都没动
  given=
  for file in cert.pem key.pem ca.pem; do
    [ -e "$OFFICIAL/$file" ] || [ -L "$OFFICIAL/$file" ] || continue
    [ -s "$OFFICIAL/$file" ] || die "tls/public/$file 是空的，或者是软链接，指的地方在容器里看不到：要放文件本身"
    given="$given $file"
  done
  [ -n "$given" ] || return 1
  [ "$given" = " cert.pem key.pem ca.pem" ] || die "tls/public 里只有${given}：cert.pem key.pem ca.pem 三个都要"
  [ -n "$PUBLIC" ] || die "tls/public 里放了正式证书，MW_PUBLIC_HOST 却是空的：写上证书里的那个域名"
  # 几个组件认得的写法不同，统一成 PKCS#8
  openssl pkey -in "$OFFICIAL/key.pem" -passin pass: -out "$WORK/official.key" 2>/dev/null ||
    die "读不了 tls/public/key.pem：要 PEM 格式、没有口令的私钥"
  paired "$OFFICIAL/cert.pem" "$WORK/official.key" ||
    die "tls/public 的 cert.pem 与 key.pem 不是一对：cert.pem 里自己那张要放在最前面"
  [ "$(grep -c 'BEGIN CERTIFICATE' "$OFFICIAL/ca.pem")" = 1 ] || die "tls/public/ca.pem 只放一张：这条链的根证书"
  openssl x509 -in "$OFFICIAL/ca.pem" -out "$WORK/official-ca.pem" 2>/dev/null || die "读不了 tls/public/ca.pem：要 PEM 格式的证书"
  openssl x509 -in "$WORK/official-ca.pem" -noout -subject -nameopt multiline | grep -q commonName ||
    die "tls/public/ca.pem 的名字里没有 CN：各服务把它并入信任库时要用"
  # 一个域名都没写在这里时，openssl 会退回去看 CN，下面那条就查不出来
  openssl x509 -in "$OFFICIAL/cert.pem" -noout -ext subjectAltName 2>/dev/null | grep -q 'DNS:' ||
    die "tls/public/cert.pem 的 subjectAltName 里没有域名：只写在 CN 里的，浏览器不认"
  official_trusted -no_check_time ||
    die "tls/public 里的证书用不了（${reason}）：要签给 ${PUBLIC}，cert.pem 里后面接着中间证书，ca.pem 是这条链的根证书"
  official_trusted || {
    # 时间另外看。正在用的到期了没换，停下来只会更糟：整套 up 都跑不了，OpenBao 的监听证书也没人续
    cmp -s "$OFFICIAL/cert.pem" "$DATA/tls/keycloak/server.pem" || die "tls/public 里的证书用不了（${reason}）"
    warn "正在用的正式证书过期了（${reason}），登录页、对象存储与管理后台都打不开：把新的 cert.pem、key.pem 放进 tls/public 再跑一次"
  }
}

OPERATOR_OWNER=$(operator_owner)

ensure_dir "$DATA/tls" 0:0 0700
ensure_dir "$DATA/tls/keycloak" "$KEYCLOAK_OWNER" 0700
ensure_dir "$DATA/tls/openbao" 0:0 0700
ensure_dir "$DATA/tls/rustfs" "$RUSTFS_OWNER" 0700
ensure_dir "$DATA/tls/web" "$WEB_OWNER" 0700
ensure_dir "$OFFICIAL" 0:0 0700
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

official=
if official_certificate; then official=yes; fi

# 引导 CA：只签 Keycloak、RustFS 与管理后台的证书、OpenBao 首次启动的证书。证书最后写，有它就算建好了。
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

server_certificate openbao "openbao.$ENV_NAME.internal" \
  "DNS:openbao,DNS:openbao.$ENV_NAME.internal,DNS:localhost,IP:127.0.0.1,$HOST_SAN" 0:0
# 没开 storage、web 分组时也签，以后打开就能用。
if [ -n "$official" ]; then
  # 两个文件没法一起换，和重签时一样先私钥后证书
  put "$WORK/official.key" "$DATA/tls/keycloak/server.key" "$KEYCLOAK_OWNER" 0600
  put "$OFFICIAL/cert.pem" "$DATA/tls/keycloak/server.pem" "$KEYCLOAK_OWNER" 0644
  put "$WORK/official.key" "$DATA/tls/web/key.pem" "$WEB_OWNER" 0600
  put "$OFFICIAL/cert.pem" "$DATA/tls/web/cert.pem" "$WEB_OWNER" 0644
  say "登录页、对象存储与管理后台用 tls/public 里的正式证书"
else
  server_certificate keycloak keycloak "DNS:keycloak,DNS:localhost,IP:127.0.0.1,$BROWSER_SAN" "$KEYCLOAK_OWNER"
  server_certificate web admin-web "DNS:admin-web,DNS:localhost,IP:127.0.0.1,$BROWSER_SAN" "$WEB_OWNER" cert.pem key.pem
fi
# RustFS 只认这两个文件名。初始化时按容器名连它，所以这一张一直自己签；正式的另放进以域名为名的子目录，它按客户端要的名字选。
# 有一个子目录里的证书不对，它就整份都不换，所以换了域名或者拿走以后要清掉；只清自己放的，看里面有没有记号。
server_certificate rustfs rustfs "DNS:rustfs,DNS:localhost,IP:127.0.0.1,$BROWSER_SAN" "$RUSTFS_OWNER" rustfs_cert.pem rustfs_key.pem
for directory in "$DATA/tls/rustfs"/*/; do
  [ -f "$directory.tls-init" ] || continue
  [ -n "$official" ] && [ "$directory" = "$DATA/tls/rustfs/$PUBLIC/" ] || rm -rf "$directory"
done
if [ -n "$official" ]; then
  directory=$DATA/tls/rustfs/$PUBLIC
  ensure_dir "$directory" "$RUSTFS_OWNER" 0700
  : >"$WORK/mark"
  put "$WORK/mark" "$directory/.tls-init" "$RUSTFS_OWNER" 0600
  put "$WORK/official.key" "$directory/rustfs_key.pem" "$RUSTFS_OWNER" 0600
  put "$OFFICIAL/cert.pem" "$directory/rustfs_cert.pem" "$RUSTFS_OWNER" 0644
fi
# 它自己重读时，每个目录里的新证书要带着旧证书的全部名字，少一个就整份不收、一直用旧的，重启才换得上。所以把名字记下来：续期时名字没变，
# 这个文件就不动；它比容器新，bootstrap.py up 就先停掉 RustFS 再起。
for certificate in "$DATA/tls/rustfs"/rustfs_cert.pem "$DATA/tls/rustfs"/*/rustfs_cert.pem; do
  [ -f "$certificate" ] || continue
  printf '%s\n' "${certificate#"$DATA/tls/rustfs/"}"
  openssl x509 -in "$certificate" -noout -ext subjectAltName 2>/dev/null || :
done >"$WORK/rustfs-names.txt"
put "$WORK/rustfs-names.txt" "$DATA/public/rustfs-names.txt" 0:0 0644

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
# 用正式证书的，它的根证书接在引导 CA 后面，两个都信：Keycloak 一分钟内才换上，那一会儿照样连得上。拿走正式证书时反过来，这里当场就只剩
# 引导 CA，Keycloak 手上还是正式的那张，所以后面配置 Keycloak 那一步会等它换好。
ssl x509 -in "$IDENTITY/root.pem" -outform DER -out "$WORK/root.der"
openssl dgst -sha256 -r "$WORK/root.der" | cut -d' ' -f1 >"$WORK/trust-bundle.sha256"
grep -Eq '^[0-9a-f]{64}$' "$WORK/trust-bundle.sha256" || die "算不出信任包指纹"
cat "$CA_CERT" ${official:+"$WORK/official-ca.pem"} >"$WORK/public-ca.pem"
put "$WORK/public-ca.pem" "$DATA/public/bootstrap-ca.pem" 0:0 0644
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
