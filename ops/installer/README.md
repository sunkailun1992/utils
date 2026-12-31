# 安装镜像

只装了 Docker 的服务器，用它一条命令从零装到能登录后台：起好中间件，配好 Keycloak 与 OpenBao，发布 Nacos 里的全部配置，登记好服务身份，起好 9 个服务、RAG 引擎与管理后台，建好第一个管理员，最后自己核对一遍。它是 [`fresh_environment.py`](../scripts/fresh_environment.py) 连同要用的工具（JDK、Python、ruby、Terraform、Docker 命令行）做成的一个镜像，服务器上不用仓库检出，也不用装这些工具。

## 装

```bash
docker run --rm --network host \
  -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet:/srv/fleet \
  "ghcr.io/<属主>/fleet-installer:<版本>" \
  --work-dir /srv/fleet --env "<环境名>" --host-type linux --advertise-host "<主机>" \
  --profiles all --images latest --admin "<登录名>"
```

装完会说后台的地址、临时口令写在哪个文件、开着哪些端口，还有哪些要你填。流水线的机器上，连拉镜像不到 10 分钟。最后三个参数管装多少：

- `--profiles`：开哪些可选分组，几个用逗号分隔，`all` 是全部，不写就只有核心的。RAG 引擎只有 x86_64 的镜像，ARM 的服务器不能写 `all`，要逐个写。各组是什么、要多少内存，见[中间件说明](../compose/middleware/README.md)的“可选分组登记表”。
- `--images latest`：连 9 个服务一起起，开了 `engine`、`web` 的也连它们，用镜像仓库里版本号最大的。用了哪些记在工作目录的 `images.env`，以后重跑照它，不会自己升级。要用指定的版本，就照它的写法写一份清单放进工作目录，参数写成 `--images <文件>`。不写这个参数，就只装到中间件与配置。
- `--admin`：建第一个管理员，他能管整个平台，也能管 OpenBao。临时口令写进 `<工作目录>/admin/<登录名>.txt`，第一次登录要改。登录名用小写字母、数字、点、下划线与连字符，3 个字符以上。以后的账号在后台建。

x86_64 与 ARM 的服务器都行。Docker 要 20.10.10 以上：更早的版本会拦下新系统建线程用的系统调用 `clone3`，这个镜像里的 Java 起不来。流水线里实跑的是较新的版本。NAS 写 `--host-type nas`，工作目录换成数据卷上的目录；登录账号不在 docker 组里的，命令前面加 `sudo`。

三个开关都要带，后两个写错了会在动手之前停下并说明：

- `--network host`：按这台机器的地址连 Nacos、Keycloak、OpenBao，与别的机器连它们走同一条路。
- `-v /var/run/docker.sock:/var/run/docker.sock`：起中间件用的就是这台机器的 Docker。
- 工作目录从宿主机挂进来，里外写同一个路径：它里面的目录还要由 Docker 按宿主机的路径挂给中间件。目录不用先建，第一次会建好并设成只有 root 能进。

`--advertise-host`、`--public-host`、`--profiles`、`--set` 这些参数怎么写，装完以后工作目录里有什么，见[命令行工具与参数文件](../compose/middleware/README.tooling.md)的“第一次装”。9 个服务要放在别的机器上、跑在集群里，或者想自己起的，不写 `--images` 与 `--admin`，装完照[服务的编排](../compose/services/README.md)或 [chart 说明](../k8s/fleet/README.md)起。

## 装好以后

哪些要你填、换 IP 或端口时改哪里、加可选分组和升级时跟着做什么，见[装好以后要调整什么](../compose/middleware/README.adjust.md)，服务器上是 `<工作目录>/middleware/README.adjust.md`。

看状态、停容器这些，用 `middleware` 加 [`bootstrap.py`](../compose/middleware/README.tooling.md) 的子命令：

```bash
docker run --rm --network host \
  -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet:/srv/fleet \
  "ghcr.io/<属主>/fleet-installer:<版本>" middleware --work-dir /srv/fleet status
```

- 装到一半失败了、按 Ctrl-C 停了，修好以后重跑；改了 `middleware/.env` 或环境参数文件，也是重跑。重跑只要 `--work-dir`，已经做好的不动。开着 OpenBao 的 Kubernetes 认证的，那几个参数还要给，漏了会停下来说明；升级时停下的，要再带上 `--upgrade`。
- 要用的端口被服务器上别的程序占着（管理后台用的 443 最常见），会停下来说是哪一个：停掉它，或者在 `middleware/.env` 里换一个 `MW_*_PORT`，再重跑。
- 换新版本的安装镜像也是重跑：部署目录里的脚本与编排换成新的，参数文件、数据与 Terraform 状态不动。先看那一页的“每次升级要调整什么”。
- 9 个服务、RAG 引擎与管理后台要升级，重跑时加 `--upgrade`，会说换了哪些。只换一个的，改 `images.env` 里那一行再重跑；退回旧版本也是改它，数据库的表结构不会跟着退。
- 重跑时，用到新值的服务会重建，到新容器就绪为止不可用；没变的不动。
- 看 9 个服务的状态与日志，在 `<工作目录>/services` 里用 `docker compose ps`、`docker compose logs`。没有装 Compose 插件的服务器，借安装镜像里的：

  ```bash
  docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet:/srv/fleet -w /srv/fleet/services \
    --entrypoint docker "ghcr.io/<属主>/fleet-installer:<版本>" compose ps
  ```

- 吊销并删掉了 OpenBao 的 root token 的，重跑时要给一个管理员令牌：放进当前 shell 的环境变量 `BAO_TOKEN`，命令里加 `-e BAO_TOKEN`。命令前面要加 `sudo` 的，先 `sudo -s` 再放：`sudo` 会清掉环境变量。
- 命令里的路径都是容器里的，要给它读写的文件放在工作目录里。
- 镜像仓库要登录的，9 个服务的镜像没有公开的也算，先在宿主机上 `docker login`，再加 `-v "$HOME/.docker/config.json:/root/.docker/config.json:ro"`，只挂这一个文件：整个目录挂进来，会用上宿主机自己的插件与连接设置。凭据助手是宿主机上的程序，容器里用不了，登录文件里要直接有 `auths`。

## 不能上网的服务器

在能上网、装了 Docker 的机器上，把整套镜像存成一个目录，安装镜像自己也在里面：

```bash
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet-offline:/srv/fleet-offline \
  "ghcr.io/<属主>/fleet-installer:<版本>" images save --out /srv/fleet-offline --platform linux/amd64
```

`--platform` 写那台服务器的，ARM 是 `linux/arm64`，不写就是跑命令的这台机器的。存的是全部可选分组要用的，一共约 9 GB，9 个服务用最新的版本；要指定版本，加 `--images <文件>`，那个文件也要挂进容器。在流水线那种 4 核、16 GB 的机器上，存一份约 6 分钟，到了服务器上从它装到能登录约 11 分钟。

把整个目录拷到服务器上，先导入安装镜像，再照开头那条命令装，`--images` 写这个目录，并且把它挂进去：

```bash
docker load --input /srv/fleet-offline/fleet-installer.tar
```

```bash
docker run --rm --network host \
  -v /var/run/docker.sock:/var/run/docker.sock -v /srv/fleet:/srv/fleet -v /srv/fleet-offline:/srv/fleet-offline:ro \
  "ghcr.io/<属主>/fleet-installer:<版本>" \
  --work-dir /srv/fleet --env "<环境名>" --host-type linux --advertise-host "<主机>" \
  --profiles all --images /srv/fleet-offline --admin "<登录名>"
```

- 每个镜像导入之前核对内容，导入以后再读回来核对一遍，对不上的不用。
- 导入好以后，平时重跑还是只带 `--work-dir`，那个目录也不用再挂。没导完就停了的，重跑时还要挂着它；后来加开分组的，要挂着它、再带上 `--images`，所以那个目录先别删。什么时候要带它，见[装好以后要调整什么](../compose/middleware/README.adjust.md)的“不能上网的服务器”。
- 升级：用新版本的安装镜像重新存一份、导入它，再带上 `--images` 重跑。
- 千问、DeepSeek 与 Google 的模型在外面。服务器一点也连不出去的，对话和知识库用不了，别的照常；内网有自己的模型网关的，把 `MW_QWEN_BASE_URL`、`MW_DEEPSEEK_BASE_URL` 指过去，见[装好以后要调整什么](../compose/middleware/README.adjust.md)的“服务器参数文件里”。

## 镜像里有什么

| 路径 | 内容 |
|---|---|
| `/opt/fleet/ops` | 仓库 `ops/` 里装环境要用的目录，名单在 `Dockerfile.dockerignore` |
| `/opt/nacos-sdk` | Nacos 的官方 SDK 与它的依赖，`sync_nacos.py` 用 |
| `/opt/terraform/providers` | 两个 Terraform 模块的插件，版本以各自的锁文件为准；`offline.tfrc` 规定只从这里取 |

它自己不联网取东西。要联网的是拉镜像，还有写了 `--images latest`、`--upgrade` 时去镜像仓库查最新的版本。

## 构建与发布

在仓库根构建：

```bash
docker build --file ops/installer/Dockerfile --build-arg FLEET_IMAGE_REGISTRY="ghcr.io/<属主>" --tag fleet-installer:dev .
```

`FLEET_IMAGE_REGISTRY` 是 9 个服务、RAG 引擎与管理后台的镜像放在哪里，全小写。不给也构建得出来，只是 `--images latest`、`--upgrade` 与 `images save` 用不了。

`.github/workflows/middleware-rehearsal.yml` 在每个分支上分两路演练它：

- 一条命令装到能用（x86_64，有网与断网各一遍）：照开头那条命令从零装，9 个服务、RAG 引擎与管理后台都由它起，拿第一个管理员照浏览器的走法登录、改掉临时口令；再跑一遍，没有一个容器重启；换一个端口、加开一组、填上模型的密钥再重跑，然后真的用一遍：对话，传一份表格，等它处理完，检索、看图谱，再问一句只有那份表格里才有答案的。上游是一个假的模型服务。断网的那一遍先把镜像存成一个目录、删光本机的，再拦下 root 的进程与容器往外的连接，只留内网和云主机自己的 DNS，然后从那个目录装；用完以后换成监控、Kibana 那一批分组再装一次，两批一起开，执行器的内存放不下。从头到尾，安装镜像自己或者哪个容器往外连过一次，就算没过。
- 逐样核对（x86_64 与 ARM 各一遍）：构建镜像，不带 9 个服务从零装，再跑一遍核对没有变更，给图库、对象存储与日志库各做一次真实读写，填上模型网关的上游密钥重跑一次、把每个模型各调一遍（上游是一个假的模型服务），带上监控真起一个服务（user）、把它的链路、日志与指标都查回来，带上管理后台与网关、照浏览器的路打开一遍，再换成正式证书、换回自己签的各走一遍，放错了的要在动容器之前停下，x86_64 的再起 RAG 引擎、照 rag 走的路核对一遍，看 OpenBao 的监听证书自己续签，重启 Docker 看整套自己回来。还会弄坏证书代理的凭据，看重跑一次修不修得好。

全部通过以后，`main` 上的那一次发布 `ghcr.io/<属主>/fleet-installer`，版本标签在签好来源证明、读回核对以后才指过去。标签、物料清单与来源证明的做法同[服务镜像](../image/README.md)的“发布与核对”，核对来源证明时签名的工作流是 `middleware-rehearsal.yml`。

`VERSION` 是镜像的版本号，用法变了（参数、可选分组、要挂什么、工作目录里的布局），或者已经装好的环境升级时要跟着调整什么，就升，同时在[装好以后要调整什么](../compose/middleware/README.adjust.md)的“每次升级要调整什么”写一条；没写，用例不过。

换基础镜像：查到新的多架构摘要，改 `Dockerfile` 开头的三行。

- `docker` 命令行有最低接口版本，太新的连不上旧的 Docker：29.0.0 要 1.44（Docker 25），29.10.2 是 1.40（Docker 19.03）。换版本前看 moby 源码 `client/client.go` 里的 `MinAPIVersion`。
- `hashicorp/terraform` 的版本与流水线里 `setup-terraform` 的要一样，有用例核对。

## 已知边界

- 挂了 docker.sock 的容器等于有这台机器的 root。只用自己仓库发布的镜像，装之前核对来源证明。
- 一台服务器一套环境，`--images` 起的服务和中间件在同一台机器上。
- “不能上网的服务器”那一节，流水线里只在 x86_64 的机器上从头走过；ARM 的只有用例，没有实跑过。
- 不支持 rootless Docker 与 Podman。
