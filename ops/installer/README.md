# 安装镜像

只装了 Docker 的服务器，用它一条命令从零装好一套环境：起好中间件，配好 Keycloak 与 OpenBao，发布 Nacos 里的全部配置，裁出各服务的环境变量，登记好服务身份。它是 [`fresh_environment.py`](../scripts/fresh_environment.py) 连同要用的工具（JDK、Python、ruby、Terraform、Docker 命令行）做成的一个镜像，服务器上不用仓库检出，也不用装这些工具。

## 装

```bash
docker run --rm --network host \
  -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet:/srv/fleet \
  "ghcr.io/<属主>/fleet-installer:<版本>" \
  --work-dir /srv/fleet --env "<环境名>" --host-type linux --advertise-host "<主机>"
```

x86_64 与 ARM 的服务器都行。Docker 要 20.10.10 以上：更早的版本会拦下新系统建线程用的系统调用 `clone3`，这个镜像里的 Java 起不来。流水线里实跑的是较新的版本。NAS 写 `--host-type nas`，工作目录换成数据卷上的目录；登录账号不在 docker 组里的，命令前面加 `sudo`。

三个开关都要带，后两个写错了会在动手之前停下并说明：

- `--network host`：按这台机器的地址连 Nacos、Keycloak、OpenBao，与别的机器连它们走同一条路。
- `-v /var/run/docker.sock:/var/run/docker.sock`：起中间件用的就是这台机器的 Docker。
- 工作目录从宿主机挂进来，里外写同一个路径：它里面的目录还要由 Docker 按宿主机的路径挂给中间件。目录不用先建，第一次会建好并设成只有 root 能进。

`--advertise-host`、`--public-host`、`--profiles`、`--set` 这些参数怎么写，装完以后工作目录里有什么，见[命令行工具与参数文件](../compose/middleware/README.tooling.md)的“第一次装”。之后起 9 个服务与管理后台，见[服务的编排](../compose/services/README.md)。

## 装好以后

哪些要你填、换 IP 或端口时改哪里、加可选分组和升级时跟着做什么，见[装好以后要调整什么](../compose/middleware/README.adjust.md)，服务器上是 `<工作目录>/middleware/README.adjust.md`。

看状态、停容器这些，用 `middleware` 加 [`bootstrap.py`](../compose/middleware/README.tooling.md) 的子命令：

```bash
docker run --rm --network host \
  -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet:/srv/fleet \
  "ghcr.io/<属主>/fleet-installer:<版本>" middleware --work-dir /srv/fleet status
```

- 装到一半失败了、按 Ctrl-C 停了，修好以后重跑；改了 `middleware/.env` 或环境参数文件，也是重跑。重跑只要 `--work-dir`，已经做好的不动。开着 OpenBao 的 Kubernetes 认证的，那几个参数还要给，漏了会停下来说明。
- 换新版本的安装镜像也是重跑：部署目录里的脚本与编排换成新的，参数文件、数据与 Terraform 状态不动。先看那一页的“每次升级要调整什么”。
- 吊销并删掉了 OpenBao 的 root token 的，重跑时要给一个管理员令牌：放进当前 shell 的环境变量 `BAO_TOKEN`，命令里加 `-e BAO_TOKEN`。命令前面要加 `sudo` 的，先 `sudo -s` 再放：`sudo` 会清掉环境变量。
- 命令里的路径都是容器里的，要给它读写的文件放在工作目录里。
- 镜像仓库要登录的，先在宿主机上 `docker login`，再加 `-v "$HOME/.docker/config.json:/root/.docker/config.json:ro"`，只挂这一个文件：整个目录挂进来，会用上宿主机自己的插件与连接设置。凭据助手是宿主机上的程序，容器里用不了，登录文件里要直接有 `auths`。

## 镜像里有什么

| 路径 | 内容 |
|---|---|
| `/opt/fleet/ops` | 仓库 `ops/` 里装环境要用的目录，名单在 `Dockerfile.dockerignore` |
| `/opt/nacos-sdk` | Nacos 的官方 SDK 与它的依赖，`sync_nacos.py` 用 |
| `/opt/terraform/providers` | 两个 Terraform 模块的插件，版本以各自的锁文件为准；`offline.tfrc` 规定只从这里取 |

它自己不联网取东西，要联网的只有拉中间件的镜像。

## 构建与发布

在仓库根构建：

```bash
docker build --file ops/installer/Dockerfile --tag fleet-installer:dev .
```

`.github/workflows/middleware-rehearsal.yml` 在每个分支上，用 x86_64 与 ARM 的机器各做一遍：构建镜像，照上面的命令从零装，再跑一遍核对没有变更，给图库、对象存储与日志库各做一次真实读写，填上模型网关的上游密钥重跑一次、把每个模型各调一遍（上游是一个假的模型服务），带上监控真起一个服务（user）、把它的链路、日志与指标都查回来，带上管理后台与网关、照浏览器的路打开一遍，再换成正式证书、换回自己签的各走一遍，放错了的要在动容器之前停下，x86_64 的再起 RAG 引擎、照 rag 走的路核对一遍，看 OpenBao 的监听证书自己续签，重启 Docker 看整套自己回来。还会弄坏证书代理的凭据，看重跑一次修不修得好。全部通过以后，`main` 上的那一次发布 `ghcr.io/<属主>/fleet-installer`，版本标签在签好来源证明、读回核对以后才指过去。标签、物料清单与来源证明的做法同[服务镜像](../image/README.md)的“发布与核对”，核对来源证明时签名的工作流是 `middleware-rehearsal.yml`。

`VERSION` 是镜像的版本号，用法变了（参数、可选分组、要挂什么、工作目录里的布局），或者已经装好的环境升级时要跟着调整什么，就升，同时在[装好以后要调整什么](../compose/middleware/README.adjust.md)的“每次升级要调整什么”写一条；没写，用例不过。

换基础镜像：查到新的多架构摘要，改 `Dockerfile` 开头的三行。

- `docker` 命令行有最低接口版本，太新的连不上旧的 Docker：29.0.0 要 1.44（Docker 25），29.10.2 是 1.40（Docker 19.03）。换版本前看 moby 源码 `client/client.go` 里的 `MinAPIVersion`。
- `hashicorp/terraform` 的版本与流水线里 `setup-terraform` 的要一样，有用例核对。

## 已知边界

- 挂了 docker.sock 的容器等于有这台机器的 root。只用自己仓库发布的镜像，装之前核对来源证明。
- 只装到“服务可以起了”为止，9 个服务、RAG 引擎与管理后台要另外起。
- 不能上网的服务器还没有一条命令的装法：中间件的镜像要先导入。
- 不支持 rootless Docker 与 Podman。
