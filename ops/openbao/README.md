# OpenBao（服务身份签发方）

本文讲开发环境（NAS）那一套。从零搭一套新的用 `ops/compose/middleware`：初始化、PKI 与监听证书都由编排做，见那里 README 的“TLS 与身份”。两边共用本目录的 `terraform/`。

个人 GitHub 服务身份第一期（2026-12-02 部署）：NAS 上的 OpenBao 2.7.4（`orb-openbao`）给 8 个 Dubbo 服务签发 SPIFFE X.509 证书（`spiffe://github-dev/<服务名>`，24 小时），各服务凭当前证书续期，证书缺失或过期时用 AppRole 取证（utils 2.1.3 起的服务身份模块）。设计见 kellen-workspace `docs/superpowers/specs/2026-12-01-dubbo-service-identity-and-user-context-design.md` 第一期，实施见同仓库计划 `2026-12-01-phase1-service-identity-dubbo-mtls.md` 的 Task 13。

第二期（内部 HTTP mTLS，2026-12-03 起）在同一个 PKI 上加了四个身份，都是 24 小时、URI SAN 恰好 `spiffe://github-dev/<名字>`、DNS SAN 只许 `<名字>.github-dev.internal`、不许 IP SAN（同计划 `2026-12-03-phase2-internal-http-mtls.md` 的 Task 11）：

| 身份 | 用途 | 怎么取证 | 凭据在哪 |
|---|---|---|---|
| `gateway` | 服务端与客户端（出站 mTLS、管理端口 HTTPS） | 同 8 个服务：证书认证续期，缺失或过期时用 AppRole 签自己的 CSR（`pki/sign/gateway`） | 私有目录 `github-dev/gateway/approle.json` |
| `rag-engine` | 只当服务端（检索引擎的 Envoy 边车） | NAS 上的 OpenBao Agent 用 AppRole 登录，`pkiCert` 续签（`pki/issue/rag-engine`，私钥由 OpenBao 生成交给 Agent 写盘、不入库） | NAS 编排目录 `rag-engine/agent/auth/` |
| `prometheus` | 只当客户端（HTTPS 抓取） | 同上（`pki/issue/prometheus`） | NAS 编排目录 `prometheus/agent/auth/` |
| `dev-tools` | 只当客户端（本机 curl 与验证脚本，只在 dev 的白名单里） | 本机生成私钥，用 AppRole 签 CSR（`pki/sign/dev-tools`） | 私有目录 `github-dev/dev-tools/approle.json` |

两个 Agent 的 AppRole 令牌 1 小时、最长 4 小时（同 `orb-openbao-agent`），其余 5 分钟；各身份的策略只许签自己的角色。

| 宿主端口 | 给谁用 | 证书 |
|---|---|---|
| 18200 | 各服务、Terraform、私有工具 | 中间 CA 签，身份 `spiffe://github-dev/openbao`、DNS `openbao.github-dev.internal`，30 天，由 `orb-openbao-agent` 自动续签；按身份或服务器名、用离线根校验 |
| 18210 | 维护者的浏览器（网页界面 `/ui`） | 维护者本机 mkcert 签（NAS 地址与 `openbao.github-dev.internal`），约 2 年 3 个月手工重签一次 |

18200 的证书带 URI SAN，而中间 CA 的名字约束里有 URI。Chrome 的证书校验器（BoringSSL `pki/name_constraints.cc`）不支持 URI 名字约束，遇到这种叶子证书会整张拒绝，所以浏览器另走 18210。Java、Go、OpenSSL 都支持 URI 名字约束，不受影响。

## 文件

| 路径 | 内容 |
|---|---|
| `config/openbao.hcl.template` | 服务端配置：PostgreSQL 存储（连接串走环境变量 `BAO_PG_CONNECTION_URL`）、静态封印（密钥文件）、声明式文件审计、网页界面；把 `__SEAL_KEY_ID__` 换成封印密钥编号后，放到 NAS 的 `openbao/config/openbao.hcl` |
| `config/listener-bootstrap.hcl` | 首次启动（初始化、生成中间 CA 请求）用，只在容器回环地址开明文；有了 18200 的证书后删掉 |
| `config/listener-tls.hcl` | 18200（容器 8200）：读 Agent 写的 `tls/server.pem` 与 `server.key`；请求客户端证书但不在 TLS 层校验，交给证书认证 |
| `config/listener-ui.hcl` | 18210（容器 8210）：读 `tls-ui/` 的 mkcert 证书，不请求客户端证书 |
| `ca/root.cnf`、`ca/intermediate-ext.cnf` | 离线根证书，以及根给中间 CA 签名用的扩展（`pathlen:0`；名字约束 DNS `github-dev.internal`、URI `github-dev`） |
| `agent/agent.hcl` | `orb-openbao-agent`：AppRole 角色 `openbao` 登录，用 `pkiCert` 续签 18200 的证书，续好后给 OpenBao 发 SIGHUP |
| `compose.example.yaml` | NAS 私有编排里 `orb-openbao` 与 `orb-openbao-agent` 两段的原样 |
| `terraform/` | PKI 挂载与自动清理、13 个签发角色（8 个服务、`gateway`、`rag-engine`、`prometheus`、`dev-tools` 与 `openbao`）、证书认证与 AppRole 的角色、维护者 OIDC 登录、策略，可选的 Kubernetes 认证；各环境的差别都在 `variables.tf` |
| `apply_env.py` | 把 `terraform/` 应用到用 `ops/compose/middleware` 建的环境 |
| `enroll_service.py` | 给服务与证书代理登记 AppRole 凭据：服务的写成它认的身份目录，代理的是 `role_id`、`secret_id` 两个文件 |

私有值都不进 Git：NAS 地址、数据库连接串（`openbao/openbao.env`，0600）、封印密钥、恢复密钥、AppRole 凭据、根私钥与口令。

## NAS 上的目录（编排目录下的 `openbao/`）

| 目录 | 属主与权限 | 内容 |
|---|---|---|
| `config` | 0:1000 0750，文件 0640 | `openbao.hcl`、`listener-tls.hcl`、`listener-ui.hcl` |
| `seal` | 100:1000 0700 | 封印密钥 `<编号>.key`（32 字节，0600） |
| `tls` | 100:1000 0750 | `ca.pem`（离线根）；`server.pem`、`server.key`、`agent-cache.pem` 由 Agent 写 |
| `tls-ui` | 100:1000 0750 | `ui.pem`、`ui.key`（0600） |
| `audit` | 100:1000 0700 | 审计日志 |
| `agent/config` | 0:1000 0750 | `agent.hcl`（0640） |
| `agent/auth` | 100:1000 0700 | `role_id`、`secret_id`（0600） |
| `plugins` | 0:0 0755 | 空 |

NAS 上的免密 sudo 只放行 docker，文件操作用临时容器做。从 Mac 打包要设 `COPYFILE_DISABLE=1`，否则 `._*` 文件会进配置目录，OpenBao 起不来。

## 新环境部署

按顺序做。要口令的步骤由维护者在自己的终端里做，执行者不经手口令。

1. **镜像**：NAS 拉不到 Docker Hub 时，在 Mac 上用 crane 按清单摘要下载 linux/amd64 镜像，NAS 上 `docker load`，核对镜像 ID 后打标签 `openbao/openbao:2.7.4`（编排里 `pull_policy: never`）。
2. **数据库与封印密钥**：建库 `github_dev_openbao` 与同名属主角色（OpenBao 首次启动自动建表）。角色的连接上限要比模板里的 `max_parallel` 大，NAS 上是 10 和 8；反过来的话，每次启动都可能解封失败、反复重试。连接串写进 `openbao/openbao.env`（一行 `BAO_PG_CONNECTION_URL=…`，0600）。封印密钥是 32 字节随机数，写进 `seal/<编号>.key`；模板里的 `__SEAL_KEY_ID__` 换成同一个编号。
3. **首次启动与初始化**：配置目录放 `openbao.hcl` 与 `listener-bootstrap.hcl`，编排先不映射端口。在容器里 `bao operator init`（恢复密钥 5 份、门限 3），输出只写进 NAS 卷里的 0600 文件。静态封印会自动解封，恢复密钥只在 `generate-root`、`rekey` 时用。
4. **离线根与中间 CA**：容器里先 `bao secrets enable -max-lease-ttl=43800h pki`，再用 `pki/intermediate/generate/internal`（EC P-256，私钥不出库）取 CSR。然后维护者在自己的终端里用 openssl@3：

   ```bash
   openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -aes-256-cbc -out root-ca.key
   openssl req -new -x509 -config root.cnf -key root-ca.key -sha256 -days 3652 -out root-ca.pem
   openssl x509 -req -in intermediate.csr -CA root-ca.pem -CAkey root-ca.key -CAcreateserial \
     -extfile intermediate-ext.cnf -extensions v3_intermediate -sha256 -days 1826 -out intermediate.pem
   openssl verify -CAfile root-ca.pem intermediate.pem
   ```

   签好后用 `pki/intermediate/set-signed` 导入“中间 CA + 根”，把中间 CA 设为缺省签发者，并设 `leaf_not_after_behavior=err`。根私钥、初始化输出、封印密钥各存一份到 1Password 和外盘的 AES-256 加密映像（核对 SHA-256），然后删掉本机副本。
5. **18200 的证书**：建 `openbao` 角色，用 `pki/issue/openbao` 签首张服务器证书写进 `tls/`。配置目录换上 `listener-tls.hcl`、删掉 `listener-bootstrap.hcl`，编排映射 18200 后重建容器。
6. **Terraform 与管理登录**（见下一节）：
   - Keycloak 先用 `kc_terraform.py` 建 `github-openbao` 客户端与 `openbao-admin` 组，再 `export-secrets`。
   - OpenBao 首次用 root token apply：接管 pki 挂载与 `openbao` 角色，建其余配置。
   - 维护者加进 `openbao-admin` 组后，用 `check-oidc-admin` 核对管理登录。此后 Terraform 一律用这条管理登录运行，不留专用的长期凭据。
   - `revoke-root` 吊销 root token，再删掉 NAS 上的初始化输出。
7. **Agent 与浏览器端口**：
   - `agent/agent.hcl` 放进 `agent/config/`。Agent 的 `role_id`、`secret_id` 用管理令牌在 NAS 的临时容器（`orb_env_default` 网络、uid 100）里生成，直接写进 `agent/auth/`，不经过本机。
   - 在 Mac 上用 mkcert 签浏览器端口的证书，放进 `tls-ui/` 后删掉本机副本：

     ```bash
     mkcert -ecdsa -cert-file ui.pem -key-file ui.key <NAS 地址> openbao.github-dev.internal
     ```

   - `listener-ui.hcl` 放进配置目录。
   - 编排换成 `compose.example.yaml` 的两段，先 `up -d --no-deps orb-openbao`，等它 healthy 后再 `up -d --no-deps orb-openbao-agent`。

## Terraform

不在本目录直接跑 `terraform`，按环境是怎么建的分两条路。登录方式各有一个开关：`enable_approle`、`enable_oidc_admin` 缺省开，`enable_kubernetes_auth` 缺省关。

用 `ops/compose/middleware` 建的环境跑 `apply_env.py`：连接信息取自编排目录的 `.env` 与它导出的信任包，管理令牌取自初始化产出；产出挪走以后用环境变量 `BAO_TOKEN` 给一个管理员令牌。`--plan-only` 只看有没有变更，有就以 3 退出。

```bash
python3 ops/openbao/apply_env.py --env <主环境> --env-file <环境参数文件> --middleware-dir <编排目录> --state-dir <仓库外的状态目录>
```

服务跑在 Kubernetes 里时再加 `--kubernetes-auth --kubernetes-host <API 地址> --kubernetes-ca-file <CA> --token-reviewer-jwt-file <令牌> --kubernetes-namespace <命名空间>`。开过之后每次都要带，要关掉就写 `--no-kubernetes-auth`；两样都没写会以 2 停下，不会悄悄关掉。

开发环境（NAS）用本机私有工具 `~/.config/kellen-github/tools/bao_terraform.py`。它从私有 env 组装 `VAULT_ADDR`（`https://<NAS>:18200`）、`VAULT_CACERT`（离线根）、`VAULT_TLS_SERVER_NAME=openbao.github-dev.internal` 与 `TF_VAR_*`，只对本进程把 `NO_PROXY` 设为 NAS 主机，状态放在 `~/.config/kellen-github/phase1/openbao-terraform/`（0700）。

- `python3 -I bao_terraform.py init`、`plan -detailed-exitcode`（0 为无差异）、`apply`：每次运行先经 Keycloak 管理登录（同下一条），令牌只在工具进程内存里，跑完吊销。
  - 管理登录拿的是 `admin` 策略：能改策略与认证方式，就等同管理员。所以不留 Terraform 专用的长期凭据。
  - 2026-12-02 补审后删掉了原来的 AppRole `terraform`：它能写策略、认证方式与整个 `pki/*`（可签任意服务身份），`secret_id` 又永不过期，实际是一份长期有效的管理员凭据。
- `check-oidc-admin`：维护者经 Keycloak 登录（与 `bao login -method=oidc` 相同的本机回调 `http://localhost:8250/oidc/callback`，浏览器只在后台打开 Keycloak 登录页），核对拿到 `admin` 后吊销令牌。登记工具与 Agent 的凭据也用这条管理登录。
- PKI 角色的写入是整份覆盖。改角色只改 Terraform，不要用 `bao write` 改单个参数。
- `pki` 挂载设了 `prevent_destroy`：中间 CA 私钥只在这个挂载里，重建就得重做离线仪式。
- 审计设备写在 `openbao.hcl` 里。OpenBao 2.x 用接口建审计设备要开 `unsafe_allow_api_audit_creation`，这里不开。

## 管理入口

- 网页界面：浏览器打开 `https://<NAS>:18210/ui`，登录方式选 OIDC、角色留空（缺省 `admin`），在弹出的 Keycloak 窗口里登录。只有 Keycloak `github-dev` 域 `openbao-admin` 组的成员能登录（`bound_claims`），拿 `admin` 策略；域里其余账号（含业务用户）登录即被拒。
- 脚本：`bao_terraform.py`、`bao_enroll.py` 都用管理登录（同上）。
- root token 已吊销。紧急时用恢复密钥（1Password 与外盘加密映像）在容器里 `bao operator generate-root` 临时生成一个，用完立即吊销。

## 服务登记与作废

用 `ops/compose/middleware` 建的环境跑 `enroll_service.py`，服务与证书代理都用它。还登录得上的凭据原样留着，没有的、OpenBao 明确说无效的才换，加 `--rotate` 是都换。换的做法与下面的私有工具相同：新凭据登录核对过才作废旧的，每个身份只留一份。`--owner` 写服务容器的用户，不是自己时要用 root 跑。

```bash
sudo python3 ops/openbao/enroll_service.py --trust-domain <环境> --service user --identity-root <身份根目录> \
  --addr https://<主机>:8200 --ca-file <数据根>/public/trust-bundle.pem \
  --token-file <数据根>/openbao/operator/root-token --owner 10001:10001
```

证书代理怎么登记，见 [README.identity.md](../compose/middleware/README.identity.md) 的“Terraform 与身份登记”。

开发环境用私有工具 `~/.config/kellen-github/tools/bao_enroll.py`，管理登录同上（浏览器只在后台打开 Chrome 的 Keycloak 登录页，不抢前台）：

- `python3 -I bao_enroll.py <服务名>...`（或 `--all`）：
  - 给服务生成新的 `secret_id`（dev 不过期、不限次数），连同 `role_id` 写进私有目录 `~/.config/kellen-github/pki/github-dev/<服务名>/approle.json`（0600，目录 0700）。
  - 用新凭据登录核对一次，再作废该服务其余的 `secret_id`，每个服务只留一份有效凭据。
  - 同时把离线根写成 `github-dev/bundle.pem`，输出根证书 DER 的 SHA-256，也就是各服务的 `FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`。
  - 私有目录可以用 `FLEET_SECURITY_IDENTITY_DIRECTORY` 覆盖，各服务读的也是它。
- `--revoke <服务名>...`：作废该服务的全部 `secret_id`，删掉本机的 `approle.json`。
  - 已签出的证书仍有效到期（最长 24 小时）。
  - 证书过期也切不断已建立的连接：TLS 只在握手时核对证书，各服务的连接建好后会一直用下去（消费端换证书只对新连接生效）。怀疑私钥泄露时，作废凭据后还要重启与该服务相连的服务（不清楚就全部重启），才能立刻切断。
  - 要退役一个身份，还得在 Terraform 里去掉它的签发角色、证书认证角色和 AppRole。
- `gateway` 与 `dev-tools` 同上（`--all` 含 gateway，不含 dev-tools 与两个 Agent）：dev-tools 的凭据也在私有目录 `github-dev/dev-tools/approle.json`。
- `python3 -I bao_enroll.py rag-engine prometheus`：两个 Agent 的凭据只放 NAS，不经过本机。
  - `role_id` 与 `secret_id` 都用响应包装取出（单次可用、2 分钟），只把两个包装令牌经 ssh 的标准输入交给 NAS 上的临时容器（OpenBao 镜像、`orb_env_default` 网络，按服务器名加离线根连 `orb-openbao:8200`）。管理令牌不出本机。
  - 容器解包后直接写进编排目录下的 `<名字>/agent/auth/role_id`、`secret_id`（`agent` 目录 0:1000 0750，`auth` 目录 100:1000 0700，文件 0600），用新凭据登录核对一次，再作废登记前已有的 `secret_id`。
  - `--revoke` 同样作废全部 `secret_id`，并在 NAS 上删掉这两个文件。
- 只输出“已写入”、登录核对拿到的策略和信任包指纹，不输出凭据。
- 核对：`python3 -I bao_role_check.py`（不要管理登录）。四个第二期身份各用自己的凭据签一张 5 分钟的本角色证书，应为 200，且 URI SAN 与用途符合；用它的令牌签另一个身份的角色应为 403；带 IP SAN 应为 400。Agent 的两项在 NAS 的临时容器里做，私钥不出容器。只输出状态码、序列号前 16 位与用途。

## 备份

- 私有工具 `bao_backup.py`：
  - 在 orb-postgres 容器里以 postgres 本地身份 `pg_dump -Fc` 导出 `github_dev_openbao`，经 ssh 流式写到仓库之外的私有备份目录（0700）。
  - 文件按新加坡时间命名，旁边写同名 `.sha256`，保留最近 30 份。
  - 外置盘没挂载就报错退出，不改存到别处。
- LaunchAgent `com.kellen.github.openbao-backup` 每天 03:20 跑一次，Mac 睡着错过的会在唤醒后补跑。日志在 `~/Library/Logs/com.kellen.github.openbao-backup.log`；手动跑一次：`launchctl kickstart gui/$(id -u)/com.kellen.github.openbao-backup`。
- 备份里是 OpenBao 加密后的数据，没有封印密钥（在 1Password 和外盘加密映像里）就恢复不了。

## 恢复

12-02 演练过一次，用 1Password 里的封印密钥加外置盘的最新备份，结论记在实施台账里。步骤：

1. 取最新的备份，用同名 `.sha256` 核对。
2. 起 PostgreSQL（用与 orb-postgres 相同的镜像），建同名角色 `github_dev_openbao` 和归它的库，再用超级用户 `pg_restore --exit-on-error` 导入。不要带 `--no-owner`：表会归超级用户，OpenBao 用自己的角色连就读不了。
3. 从 1Password 取封印密钥：`op read --out-file`，秘密引用要用库、条目、附件的 ID（`op` 的秘密引用不认中文库名）。核对 SHA-256 后放到 OpenBao 的 `seal/<编号>.key`（0600，uid 100）。
4. 起 OpenBao，配置同 `openbao.hcl`（静态封印的编号不变）。`/openbao/audit` 必须可写：审计设备也存在库里，打不开审计文件的话，OpenBao 会在解封后重新封印（日志报 `failed to setup audit table`）。
5. `bao status` 应为已解封。用管理登录读 `pki/roles/<服务名>`，结果应与 Terraform 配置一致（`bao_terraform.py plan` 为 0）。
6. 正式恢复后，再按“证书续签与恢复”一节核对 18200 的证书和 Agent。

演练时要隔离：用 `docker network create --internal` 建的网络，不映射端口，不挂生产目录（升级演练只读挂载，见下一节），审计目录用 tmpfs。演练完删掉临时容器、卷、网络和密钥副本。

## 升级

官方不保证旧程序能打开新程序写过的库，所以退回要连库一起换。小版本也照下面做。

1. 新镜像按“新环境部署”第 1 步放进 NAS，旧镜像留着。
2. 在 NAS 上隔离演练：
   - 临时库归同名角色 `github_dev_openbao`，连接上限设成和正式的一样，不然启动时撞上限的问题演练不出来。导入最新备份时保留属主（不带 `--no-owner`），OpenBao 用这个角色连接。
   - 封印密钥、服务端配置、证书目录和 Agent 凭据从生产目录只读挂载，不复制。
   - 新版本打开备份，三个 Agent 的凭据各登录、签发一次；再按第 6 步盖回备份，换旧版本打开。
3. 备份编排文件，改 `orb-openbao`、`orb-openbao-agent`、`orb-rag-engine-agent`、`prometheus-openbao-agent` 四处镜像标签，`compose config -q` 通过。
4. 依次停 `orb-openbao-agent`、`orb-openbao`，停好以后再备份一次库，然后 `up -d --no-deps orb-openbao`。`bao status` 应为新版本、已解封。停的这段时间新的外部请求回 503（签事务令牌要现调 OpenBao），起来后自动恢复，各服务不用重启。
5. 用 `up -d --no-deps` 依次重建三个 Agent，再跑角色核对。
6. 要退回时：
   - 停 `orb-openbao-agent`、`orb-openbao`，镜像标签改回旧版本。
   - 用 `pg_restore -U postgres -d github_dev_openbao --clean --if-exists --single-transaction` 盖回第 4 步那份备份。不能带 `--no-owner`，否则表归 postgres，OpenBao 读不了。
   - 按第 4、5 步起旧版本，再重启 user：它手里的令牌不在旧库里。
   - 只适合当场退。隔得越久，丢掉的签发记录、新登记的凭据和钥轮换越多。

## 证书续签与恢复

- **18200**：Agent 用 `pkiCert` 以 `tls/agent-cache.pem` 为缓存，在证书寿命的后段自动重签。它写好 `server.pem`（叶子在前、中间 CA 在后）与 `server.key` 后，给 PID 1 发 SIGHUP（PID 1 是 OpenBao 容器的 dumb-init，会转给 `bao server`），OpenBao 不重启。
  - 看续签：`docker logs orb-openbao-agent`。
  - 看序列号与到期：`openssl s_client -connect <NAS>:18200 -servername openbao.github-dev.internal -CAfile <离线根>`。
- **18210**：mkcert 证书到期前，在 Mac 上用上面的命令重签，放进 `tls-ui/` 后执行 `docker kill --signal=HUP orb-openbao`。
- **重建 orb-openbao 后**：Agent 和它共用进程命名空间，指向的还是旧容器，会停下且起不来（日志报 `failed to join PID namespace: No such container`）。接着执行 `up -d --no-deps orb-openbao-agent`，compose 发现引用的容器变了，会自己重建 Agent（12-02 实测）。Agent 从缓存取回证书，不会重签。
- **18200 的证书丢了或过期了**：Agent 是按 18200 的证书校验 OpenBao 的，这时续不上。恢复步骤：
  1. 维护者从 18210 的网页界面登录，用 `pki` 的 `openbao` 角色签一张证书（身份与 DNS 名同上）。
  2. 把证书和私钥写进 `tls/server.pem`（叶子在前）与 `server.key`，然后 SIGHUP。
  3. 删掉 `tls/agent-cache.pem`，重启 Agent。
