# TLS 与身份

`tls-init`、`keycloak`、`openbao`、`openbao-init`、`openbao-agent` 五个服务，以及起来之后的两套 Terraform 与身份登记。监控的 `prometheus-agent`、RAG 引擎的 `rag-engine-agent`（容器在服务那边）与 `openbao-agent` 是同一种证书代理，登记也在这一页。整套编排见 [README.md](README.md)，命令行工具与参数文件见 [README.tooling.md](README.tooling.md)。

命令里的约定：

- `docker compose` 都在部署目录里跑，NAS 上前面加 `sudo -n`。离线导入过镜像的机器，会新建容器的 `docker compose up`、`docker compose run` 要再加 `-f compose.yaml -f compose.images.yaml`，不然会去拉镜像。
- `DATA` 是 `.env` 里的 `MW_DATA_ROOT`，例如 `DATA=/srv/fleet-mw`。文中 `tls/`、`openbao/`、`public/` 开头的路径都在它下面。

## 两套信任

| 根 | 签什么 | 谁信任它 | 私钥在哪 |
|---|---|---|---|
| 引导 CA，`public/bootstrap-ca.pem`，10 年 | Keycloak、RustFS 与管理后台的 HTTPS 证书，OpenBao 第一次启动用的证书（825 天，剩 60 天内跑 `up` 会重签） | 各服务的 JVM，OpenBao（读 Keycloak 的发现文档时），Terraform | 留在服务器：`tls/bootstrap-ca.key` |
| 身份根，`public/trust-bundle.pem`，10 年 | 中间 CA（5 年）；中间 CA 在 OpenBao 的 `pki` 挂载里，签各服务的证书、OpenBao 的监听证书、RAG 引擎入口的证书和 Prometheus 的客户端证书 | 各服务（按信任包和它的指纹核对），访问 OpenBao 的工具 | 交给操作者：`openbao/operator/identity-root.key` |

信任域就是 `MW_HOME_ENV`：服务的身份是 `spiffe://<主环境>/<服务>`，OpenBao 自己是 `spiffe://<主环境>/openbao`。中间 CA 的名字约束只许 `<主环境>.internal` 的 DNS 名与 `<主环境>` 的 URI，签不出别的环境的身份。

Keycloak 每分钟、RustFS 每 30 秒看一次证书文件，管理后台每次握手现读，到期重签后都不用重启。证书里的名字变了（换地址、换域名，放上或拿走正式证书），RustFS 自己重读时不收，`up` 会先停掉它再起，那几秒对象存储不可用。

浏览器连的三处（Keycloak、RustFS、管理后台）可以换成正式证书，做法见[装好以后要调整什么](README.adjust.md)的“换成正式证书”。换上以后，它的根证书接在 `public/bootstrap-ca.pem` 后面，两张都信；RustFS 在容器之间仍用引导 CA 签的那一张，按客户端要的名字选。OpenBao 不换，浏览器不连它。

## 第一次 `up` 做了什么

1. `tls-init` 建引导 CA，给 Keycloak、OpenBao、RustFS 与管理后台各签一张证书；建身份根与中间 CA；生成 OpenBao 的封印密钥与配置；把公开材料放进 `public/`。
2. Keycloak 与 OpenBao 启动。Keycloak 在空库里建 master 域和引导管理客户端 `fleet-bootstrap`。
3. `openbao-init` 初始化 OpenBao（静态封印，之后重启自己解封），核对审计已打开，把中间 CA 导进 PKI 并删掉它的私钥文件，再把监听证书换成 PKI 签的，发 SIGHUP 让 OpenBao 重读，不重启。

两个任务每次 `up` 都会再跑，已经做过的不重做。动别的容器之前，`up` 会先把 `tls-init` 和核对参数的 `prepare` 单独跑一遍：参数不对、放进去的正式证书用不了，就停在那里，正在跑的照旧。看它们说了什么：`docker compose logs tls-init openbao-init`。

数据根下的产出：

| 路径 | 内容 | 属主与权限 |
|---|---|---|
| `tls/bootstrap-ca.key`、`tls/bootstrap-ca.pem` | 引导 CA | root，目录 0700 |
| `tls/keycloak/`、`tls/openbao/`、`tls/rustfs/`、`tls/web/` | 正在用的四张证书；没开对象存储、管理后台也先签好。换了正式证书的，它在 `tls/rustfs/` 里多一个以域名为名的目录 | 1000:0、root、10001:10001 与 101:101，0700 |
| `tls/public/` | 由你放正式证书的地方：`cert.pem`、`key.pem`、`ca.pem`，缺省是空的 | root，0700 |
| `tls/identity/` | 中间 CA 与身份根的证书、主环境名 | root，0700 |
| `openbao/config/openbao.hcl` | 服务端配置，第一次由 `init/openbao/openbao.hcl.template` 生成，之后不覆盖 | 0:1000，0750 |
| `openbao/run/` | OpenBao 的启动脚本与 `openbao-agent` 的配置，每次 `up` 照 `init/openbao/` 更新，两个容器重启以后才用上新的 | 0:1000，0750 |
| `openbao/seal/<主环境>-1.key` | 封印密钥 | 100:1000，0700 |
| `openbao/tls/` | 正在用的监听证书，与核对它用的 CA | 100:1000，0750 |
| `openbao/audit/audit.log` | 审计日志 | 100:1000，0700 |
| `openbao/operator/` | 给操作者的产出，见下一节 | 操作者，0700 |
| `openbao/state/` | 续签监听证书用的令牌；证书剩不到 10 天时还有一个记号 | root，0700 |
| `agents/<名字>/` | 证书代理登录 OpenBao 的凭据，登记时由 `enroll_service.py` 写 | 100:1000，0700 |
| `public/` | `bootstrap-ca.pem`、`trust-bundle.pem`、`trust-bundle.sha256`；`rustfs-names.txt` 记着 RustFS 的证书里有哪些名字，`up` 看它决定要不要重启 RustFS | root，0755 |

操作者是数据根的属主；数据根归 root 时，是部署目录的属主。`trust-bundle.sha256` 是身份根证书 DER 的 SHA-256，也就是各服务的 `FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`。

## 操作者要保管什么

| 文件 | 用途 | 怎么处理 |
|---|---|---|
| `openbao/operator/identity-root.key` | 身份根的私钥，5 年内给中间 CA 续期时才用 | 挪到离线的地方，服务器上删掉 |
| `openbao/operator/init.json` | 5 份恢复密钥，凑够 3 份能生成新的 root token | 挪走，分开保管，服务器上删掉 |
| `openbao/operator/root-token` | 跑 Terraform、登记身份，每次重跑 `fresh_environment.py` 都要用 | 留在原处，只有操作者读得到。封印密钥也在这台机器上，拿到它就能解开整个库，所以留着令牌不多给出什么。要更严就吊销并删掉（两样都做，文件还在就一直用它），以后重跑时用环境变量 `BAO_TOKEN` 给一个管理员令牌 |
| `openbao/seal/<主环境>-1.key` | 封印密钥，OpenBao 每次启动都要读 | 留在原处，另存一份。丢了它，库里的数据就解不开，恢复密钥也不行 |
| `tls/bootstrap-ca.key` | 引导 CA 的私钥，重签证书时用 | 留在原处，另存一份 |

吊销 root token：

```bash
docker compose exec -T openbao \
  sh -c 'read -r BAO_TOKEN && export BAO_TOKEN && bao token revoke -self' < "$DATA/openbao/operator/root-token"
rm "$DATA/openbao/operator/root-token"
```

## Terraform 与身份登记

`ops/scripts/fresh_environment.py` 会依次跑两套 Terraform，状态在它工作目录的 `tf/keycloak` 与 `tf/openbao`。单独跑时先 Keycloak 后 OpenBao，因为 OpenBao 配维护者登录时要读 Keycloak 的发现文档。都在这台服务器的仓库检出里跑，要 Terraform 1.14 以上；第一次要能下载 provider，内网用 `TF_CLI_CONFIG_FILE` 指到 provider 的镜像源。

```bash
MW="<部署目录>"
STATE="<状态目录>"    # 仓库外，每个环境一份
python3 ops/keycloak/apply_env.py --env "<环境名>" --env-file "<参数文件>" --middleware-dir "$MW" --state-dir "$STATE/keycloak"
python3 ops/openbao/apply_env.py --env "<主环境>" --env-file "<参数文件>" --middleware-dir "$MW" --state-dir "$STATE/openbao"
```

- 状态目录每次都用同一个，里面有客户端密钥，别丢。换成空目录，Terraform 会当成新环境再建一遍，撞上已有的就失败。
- 地址、凭据与密钥取自 `.env`、`public/`、`openbao/operator/root-token` 和环境参数文件，不用另外给。root token 已经吊销时，用环境变量 `BAO_TOKEN` 给一个管理员令牌。
- 给了公开域名的，跑第一条的机器要解析得到它；解析不到，就在 `/etc/hosts` 里指到这台服务器。
- 加 `--plan-only` 只看有没有变更。退出码：0 成功或没有变更，1 Terraform 失败，2 参数或参数文件有问题，3 `--plan-only` 时有变更。细节在状态目录的 `terraform.log`。
- `env-file` 会生成 `GITHUB_KEYCLOAK_OPENBAO_CLIENT_SECRET`，所以维护者登录缺省开着。这时 OpenBao 要读 Keycloak 的发现文档，它的容器得能连回本机的 Keycloak 端口：给了公开域名的，编排已经把它指到这台机器自己；没给的走 `MW_ADVERTISE_HOST`。参数文件里没有这个键就不开。

维护者登录要有一个在 `openbao-admin` 组里的 Keycloak 账号：安装命令的 `--admin` 建的第一个管理员已经在里面，别的账号在 Keycloak 控制台里加进组。在装了 `bao` 的机器上：

```bash
export BAO_ADDR="https://<主机>:8200" BAO_CACERT="<信任包>" BAO_TLS_SERVER_NAME="openbao.<主环境>.internal"
bao login -method=oidc
```

接着登记身份。用 root 跑的 `fresh_environment.py` 已经登记好，不用再做。

先登记 OpenBao 自己的证书代理，然后跑一次 `up` 把它起来。`bootstrap.py` 看到 `agents/openbao/` 在，以后每次都带上它；监听证书由它续签，不用再靠定期跑 `up`：

```bash
sudo python3 ops/openbao/enroll_service.py --trust-domain "<主环境>" \
  --agent openbao --agent-root "$DATA/agents" --agent-owner 100:1000 \
  --addr "https://<主机>:8200" --ca-file "$DATA/public/trust-bundle.pem" \
  --token-file "$DATA/openbao/operator/root-token"
(cd "$MW" && python3 bootstrap.py up)
```

开着分组 `monitoring` 的，上面 `--agent openbao` 改成 `--agent openbao prometheus`：有了 `agents/prometheus/`，`up` 才带上 Prometheus 和替它取证书的 `prometheus-agent`。开着 `engine` 的，后面再加 `rag-engine`：`agents/rag-engine/` 就是[服务的编排](../services/README.md)里要填的 `FLEET_RAG_ENGINE_AGENT_DIR`。

服务直接跑在服务器上时，给每个服务登记首次取证用的凭据，可以和上面并成一条命令：

```bash
sudo python3 ops/openbao/enroll_service.py --trust-domain "<主环境>" \
  --service gateway user message report mcp ai ai-agent ai-memory rag --identity-root /srv/fleet/identity \
  --addr "https://<主机>:8200" --ca-file "$DATA/public/trust-bundle.pem" \
  --token-file "$DATA/openbao/operator/root-token" --owner 10001:10001
```

它写出 `<身份根目录>/<主环境>/bundle.pem` 与 `<身份根目录>/<主环境>/<服务>/approle.json`。`--owner` 是服务镜像里的用户。之后怎么起服务见 [`ops/compose/services`](../services/README.md)。

再跑一次时，还登录得上的凭据原样留着，只校正属主与权限；没有的、OpenBao 明确说无效的才换。加 `--rotate` 是不管能不能用都换。换的时候，旧的在新文件写好之后才作废，已签出的证书不受影响。管理员令牌也可以不给文件，放在环境变量 `BAO_TOKEN` 里；`sudo` 会清掉环境变量，这时先 `sudo -s`，在里面放好变量再跑。

服务跑在 Kubernetes 里时不用登记服务，凭投射的 ServiceAccount 令牌取证；证书代理照样登记。要准备什么、`openbao/apply_env.py` 多给哪几个参数，见 [chart 说明](../../k8s/fleet/README.md)的“OpenBao 的 Kubernetes 认证”。开过之后每次跑都要带同样的参数，要关掉就写 `--no-kubernetes-auth`，都没写会停下来说明；`fresh_environment.py` 也一样。

## 平时要做的事

- OpenBao 的监听证书只有 30 天。它过期以后各服务续不了自己的证书，而服务证书只有 24 小时，一天之内服务之间的调用会全断。
  - 登记过证书代理的主机：`openbao-agent` 自己续签，平时不用管。正常在剩 76 到 80 小时的时候换；剩不到 72 小时还没换，就是它没在续了。它登录不上或续不了都会退出、反复重启，`python3 bootstrap.py status` 看得出来。
  - 没登记的主机：只在跑 `up` 时续签（剩不到 10 天就换），**每周至少跑一次 `python3 bootstrap.py up`**，建议放进定时任务。`up` 不会重启没有变化的容器。
- 看监听证书什么时候到期。容器的健康检查不看证书，过期了也显示健康：

  ```bash
  openssl s_client -connect "<主机>:8200" -servername "openbao.<主环境>.internal" -CAfile "$DATA/public/trust-bundle.pem" \
    </dev/null 2>/dev/null | openssl x509 -noout -enddate
  ```

- 备份，要带哪几样见“搬迁与恢复”。
- 轮转审计日志。它只增不减，而审计写不进去时 OpenBao 会停止响应所有请求，所以别让磁盘写满：

  ```bash
  sudo mv "$DATA/openbao/audit/audit.log" "$DATA/openbao/audit/audit.log.1"
  docker compose kill -s HUP openbao
  ```

## 换对外地址或端口

步骤见 [README.tooling.md](README.tooling.md) 的“换地址或端口”。这几个服务会发生的事：

- 引导 CA 不变，四张引导证书在 `up` 时按新名字重签，各服务的 JVM 不用换信任。
- Keycloak 容器重建，签发方地址变成新的。之前签出的令牌全部失效，所有人要重新登录；服务在拿到新的签发方地址之前，校验不过新令牌。
- OpenBao 的监听证书里没有机器的地址，不用换；已签出的服务证书继续有效。只改 `MW_OPENBAO_PORT` 也会让 OpenBao 容器重建，它自己解封。

## 换私有值

| 换什么 | 做法 |
|---|---|
| `MW_KEYCLOAK_DB_PASSWORD`、`MW_OPENBAO_DB_PASSWORD` | 改 `.env` 再跑 `up`：`postgres-init` 把库里的角色口令改成新的，两个容器随着重建 |
| `MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET` | 先在 Keycloak 里换，再改 `.env`，见下 |
| 封印密钥 | 新钥（64 位十六进制、不带换行）放进 `openbao/seal/`，属主 100:1000、权限 0600；按 `openbao/config/openbao.hcl` 里的注释把旧钥移到 `previous_*`、新钥写进 `current_*`，重启 OpenBao。旧钥留着，旧备份还要它解 |
| 服务与证书代理的 AppRole 凭据 | 照登记时的命令再跑一次 `enroll_service.py`，加 `--rotate` |
| Keycloak 各客户端的密钥 | 见 [README.tooling.md](README.tooling.md) 的“换私有值” |

Keycloak 只在空库里建引导客户端，之后改 `.env` 不会改到它。有人工管理员的话，在控制台 master 域的客户端 `fleet-bootstrap` 里重新生成密钥；没有就走管理接口（没有实跑过）：

1. 用现在的密钥取令牌：`POST /realms/master/protocol/openid-connect/token`，`grant_type=client_credentials`，`client_id=fleet-bootstrap`。
2. 带着令牌 `GET /admin/realms/master/clients?clientId=fleet-bootstrap`，记下返回的 `id`。
3. `POST /admin/realms/master/clients/<id>/client-secret`：旧密钥当场作废，返回的 `value` 是新的。
4. 把它写进 `.env` 的 `MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET`，跑 `up`。

现在的密钥已经丢了，就先建一个临时管理员（见“进 Keycloak 控制台”），再到控制台里换。

## 搬迁与恢复

要带四样东西，平时备份的也是它们：

- `keycloak`、`openbao` 两个库的导出。
- 数据根的 `tls/`、`openbao/` 与 `agents/`（没登记证书代理就没有它），连同数字属主与权限。封印密钥在 `openbao/seal/` 里，和库的导出分开保管，放在一起等于没加密。
- `.env` 里的 `MW_HOME_ENV` 与 `MW_KEYCLOAK_BOOTSTRAP_CLIENT_SECRET`，新机器的 `.env` 要写成一样的。
- 两个 Terraform 状态目录。

旧机器上，先停掉这两个服务再导：

```bash
umask 077
docker compose stop keycloak openbao
for name in keycloak openbao; do
  docker compose exec -T postgres pg_dump -U postgres -Fc "$name" > "$name.dump"
done
sudo tar -C "$DATA" --numeric-owner -cpf identity.tar tls openbao agents    # 没有 agents 就去掉它
```

新机器上，`init` 之后、第一次 `up` 之前导入：

```bash
sudo install -d -o "$(id -un)" "$DATA"
sudo tar -C "$DATA" --numeric-owner -xpf identity.tar
docker compose up -d postgres-init     # 只起 PostgreSQL，建两个空库
docker compose logs postgres-init      # 看到 keycloak 与 openbao 都“已设口令”再往下做
for name in keycloak openbao; do
  docker compose exec -T postgres pg_restore -U postgres --exit-on-error --no-owner --role="$name" -d "$name" < "$name.dump"
done
python3 bootstrap.py up
```

再从 [README.tooling.md](README.tooling.md)“换地址或端口”的第 3 步接着做，做完把这三份文件删掉，里面有私钥。信任包没有变，服务的身份目录照样能用。

新机器已经 `up` 过的，先停掉这两个服务（开着监控的，连同 `prometheus` 与 `prometheus-agent`），删掉这两个库和数据根的 `tls/`、`openbao/`、`agents/`、`prometheus/certs/`，再照上面导入。从 NAS 现网那一套搬过来不能照做：库名、封印密钥编号、监听配置与管理客户端都不同。

这一节照两边的脚本与官方文档写成，没有实跑过。

## 出了问题

| 情况 | 怎么办 |
|---|---|
| 第一次初始化中途断了 | 再跑一次 `up`，会接着做 |
| 停机以后监听证书过期了（登记过证书代理的主机停 3 天以上就可能）：`openbao-agent` 反复重启，日志里是证书过期，各服务取不到证书 | 跑一次 `up`：先放回引导证书，再换成 PKI 签的 |
| `openbao-init` 说续签令牌失效，或没有可用的令牌（隔了 32 天以上没跑 `up`，或者从更早的备份恢复，都会这样） | 把一个管理员令牌写进 `openbao/operator/root-token`（0600），跑一次 `up`，它会建新的续签令牌；然后删掉这个文件 |
| `openbao-agent`、`prometheus-agent` 或 `rag-engine-agent` 反复重启，日志里是登录被拒 | 凭据失效了：照登记时的命令再跑一次 `enroll_service.py`，或者重跑一次 `fresh_environment.py` |
| 手上没有管理员令牌 | 维护者登录通的话，`bao login -method=oidc` 就能拿到；监听证书已经过期时，`up` 放回的是引导证书，登录要把 `BAO_CACERT` 换成 `public/bootstrap-ca.pem`。登录不通就用恢复密钥生成 root token，见下 |
| 引导 CA 的私钥丢了 | 从备份放回。没有备份就删掉 `tls/bootstrap-ca.pem` 再跑 `up`，会建新的引导 CA；之后重跑 Terraform、重新裁出服务的环境变量、重启服务 |
| 封印密钥丢了且没有备份，或初始化产出丢了还没做完初始化 | 只能重建 OpenBao，见下 |

### 用恢复密钥生成 root token

2.7.4 的 `bao operator generate-root` 走的是要令牌的新接口，手上没有令牌就用不了，要临时放开旧接口：

1. 在 `openbao/config/openbao.hcl` 的 `listener "tcp"` 里加一行 `disable_unauthed_generate_root_endpoints = false`，再 `docker compose restart openbao`。
2. 按官方的 [`/sys/generate-root`](https://openbao.org/docs/api/system/generate-root/) 接口走一遍：`attempt` 返回 `nonce` 与只出现这一次的 `otp`；把 3 份恢复密钥连同 `nonce` 逐份交给 `update`；最后一次返回的 `encoded_token` 解 base64 后与 `otp` 逐字节异或，就是 root token。
3. 去掉那一行，再重启一次。令牌用完吊销。

放开期间，连得上 8200 的人都能发起或取消这种尝试，做完马上关掉。这几步没有实跑过。

### 重建 OpenBao

所有服务身份与续签凭据都作废，事务令牌的签名钥也会换。审计日志也在要删的目录里，要留就先拷走。

```bash
docker compose --profile identity --profile monitoring-identity rm --stop --force \
  openbao openbao-agent prometheus prometheus-agent
docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U postgres -c 'DROP DATABASE openbao'
sudo rm -rf "${DATA:?}/tls/identity" "${DATA:?}/openbao" "${DATA:?}/agents" "${DATA:?}/prometheus/certs" \
  "${DATA:?}"/public/trust-bundle.*
python3 bootstrap.py up
```

`up` 会补建空库，再走一遍第一次的初始化。然后删掉 OpenBao 的 Terraform 状态目录，重跑 `openbao/apply_env.py`，重新登记证书代理与每个服务，重新裁出服务的环境变量（信任包与指纹都变了），重启服务，最后再跑一次 `up` 把证书代理起来。没有实跑过。

## 进 Keycloak 控制台

没有建人工管理员，master 域里只有引导管理客户端 `fleet-bootstrap`。它在 Keycloak 里标着“临时”，但不会自己过期，Terraform 一直用它，别删。要进控制台，按官方做法建一个临时管理员：

```bash
docker compose stop keycloak
docker compose run --rm --no-deps keycloak bootstrap-admin user     # 按提示给用户名与口令
python3 bootstrap.py up
```

在控制台建好正式的管理员后，把临时的那个删掉。没有实跑过。

## 换成预构建的 Keycloak 镜像

官方镜像在新建容器后第一次启动时会先做一次构建，启动会慢一些，换来不用自己维护镜像。嫌慢就自己构建一份：

```dockerfile
FROM quay.io/keycloak/keycloak:26.8.2 AS builder
ENV KC_DB=postgres KC_HEALTH_ENABLED=true
RUN /opt/keycloak/bin/kc.sh build

FROM quay.io/keycloak/keycloak:26.8.2
COPY --from=builder /opt/keycloak/ /opt/keycloak/
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
```

再在 `.env` 里写 `MW_KEYCLOAK_IMAGE=<镜像>`，跑 `up`。`KC_DB` 与 `KC_HEALTH_ENABLED` 是构建选项，与编排里的一致，启动时就不再构建。

## 已知边界

- **OpenBao 只能给主环境用。** 同一台机器上再加环境时，库、Nacos 命名空间、Keycloak 域都分得开，OpenBao 不行：它的监听证书由主环境的身份根签，而各服务只信自己环境的一张根，还要求对方是 `spiffe://<自己的环境>/openbao`。第二个环境怎么信任它，这一轮没有解决，要用就给它另起一套中间件。
- 主环境名不能原地改，要换就另起一个数据根。
- Chrome 不支持带 URI 的名字约束，会整张拒绝 8200 的证书，所以 OpenBao 的网页界面用不了 Chrome，用上面的命令行登录。
- 中间 CA 5 年到期，要用离线的身份根重签一次，还没有写成脚本。
- Keycloak 与 OpenBao 都是单节点。

## 与 NAS 现网的差别

镜像、端口、挂载点与环境变量键名的逐项对照在 [README.md](README.md) 的“与 NAS 现网对照”，这里只列做法上的不同：

| 项 | 这套编排 | NAS 现网 |
|---|---|---|
| Keycloak 启动 | 官方镜像，`start` | 预构建的镜像，`start --optimized` |
| Keycloak 证书 | 引导 CA 签，825 天，自动重签 | mkcert 签 |
| Terraform 登录 Keycloak | 一直用引导管理客户端，不管 master 域 | `terraform-admin`，引导客户端已删；人工管理员也由 Terraform 建 |
| OpenBao 配置 | 一份 `openbao.hcl`，监听也在里面 | `openbao.hcl`、`listener-tls.hcl`、`listener-ui.hcl` |
| OpenBao 的库口令 | 走 `PGPASSWORD`，不进连接串 | 在 `openbao.env` 的连接串里 |
| 身份根与中间 CA | `tls-init` 在服务器上生成，中间 CA 导入后删私钥 | 根由维护者离线生成；中间 CA 的私钥在 OpenBao 里生成 |
| 监听证书续签 | 登记过就由常驻的 `openbao-agent`，它只写文件，OpenBao 见到文件变了自己重读；没登记的靠 `openbao-init`，每次 `up` 看一次 | 常驻的 `orb-openbao-agent`，与 OpenBao 共用进程命名空间，自己发 SIGHUP |
| 给浏览器的入口 | 没有 | 18210，mkcert 证书 |
| OpenBao 健康检查 | 10 秒一次、可失败 6 次；没初始化也算健康、不核对证书，因为 `openbao-init` 等它健康才起来 | 30 秒一次、可失败 5 次；核对证书 |

## 官方出处

- Keycloak：[容器镜像](https://www.keycloak.org/server/containers)、[全部配置项](https://www.keycloak.org/server/all-config)、[HTTPS 与证书重读](https://www.keycloak.org/server/enabletls)、[对外地址](https://www.keycloak.org/server/hostname)、[健康检查](https://www.keycloak.org/observability/health)、[引导与恢复管理员](https://www.keycloak.org/server/bootstrap-admin-recovery)、[管理接口](https://www.keycloak.org/docs-api/latest/rest-api/index.html)
- OpenBao：[静态封印](https://openbao.org/docs/configuration/seal/static/)、[封印与恢复密钥](https://openbao.org/docs/concepts/seal/)、[PostgreSQL 存储](https://openbao.org/docs/configuration/storage/postgresql/)、[监听参数](https://openbao.org/docs/configuration/listener/tcp/)、[声明式审计](https://openbao.org/docs/configuration/audit/)、[审计设备](https://openbao.org/docs/audit/)与[文件轮转](https://openbao.org/docs/audit/file/)、[PKI 接口](https://openbao.org/docs/api/secret/pki/)、[`bao status` 的退出码](https://openbao.org/docs/commands/status/)、[生成 root token](https://openbao.org/docs/api/system/generate-root/)、[Kubernetes 认证](https://openbao.org/docs/auth/kubernetes/)
