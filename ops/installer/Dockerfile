# 一键安装的镜像：服务器上只要有 Docker，就能从零装好整套环境。用法、构建与换基础镜像的步骤见 README.md。
#
# 构建上下文是仓库根，放得进来的只有 Dockerfile.dockerignore 点名的那些。装的时候要用的依赖（Nacos 的官方 SDK、Terraform 的
# 插件）都在构建时备好，这个镜像自己不联网取东西。
#
# 三个基础镜像按多架构索引的摘要锁定；换成内网镜像站时用构建参数，连摘要一起给。
ARG BASE_IMAGE=eclipse-temurin:21-jdk-noble@sha256:94b1944cddd1829ecf6adec6f7b0dd9eb8727320d91309cf053ee9429baf5630
ARG DOCKER_IMAGE=docker:29.10.2-cli@sha256:cc8dfc3346c62e18fef4a763004e6a4a09edbe23c2796b5a531bc416fea27439
ARG TERRAFORM_IMAGE=hashicorp/terraform:1.17.3@sha256:6d6999dfef9c3b8c2e2b34bd13cd8c5f856b17565933d505c62add4893891a0f

# 两个备料阶段都用构建机自己的架构：jar 不分架构，Terraform 的插件按目标架构下载。
FROM --platform=$BUILDPLATFORM ${BASE_IMAGE} AS nacos-sdk
# 依赖先问 Maven Central 的镜像，取值见 ops/ci/use_maven_mirror.sh；被限流时多等几次，与流水线同一个写法。
ARG MAVEN_CENTRAL_MIRROR=""
ENV GRADLE_OPTS="-Dorg.gradle.internal.repository.max.tentatives=8 -Dorg.gradle.internal.repository.initial.backoff=2000"
WORKDIR /build
COPY gradlew ./
COPY gradle/ gradle/
COPY ops/ci/ ops/ci/
COPY ops/tools/nacos-sync/ ops/tools/nacos-sync/
RUN bash ops/ci/use_maven_mirror.sh \
    && sh ./gradlew -q -p ops/tools/nacos-sync copyNacosSdk --no-daemon

FROM --platform=$BUILDPLATFORM ${TERRAFORM_IMAGE} AS providers
ARG TARGETARCH
COPY ops/keycloak/terraform/ /modules/keycloak/
COPY ops/openbao/terraform/ /modules/openbao/
# 版本以各模块的锁文件为准。
RUN for module in keycloak openbao; do \
        terraform -chdir="/modules/${module}" providers mirror -platform="linux_${TARGETARCH}" /providers || exit 1; \
    done

FROM ${DOCKER_IMAGE} AS docker-cli
FROM ${TERRAFORM_IMAGE} AS terraform

FROM ${BASE_IMAGE}
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3 ruby tini \
    && rm -rf /var/lib/apt/lists/*
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/
COPY --from=docker-cli /usr/local/libexec/docker/cli-plugins/docker-compose /usr/local/libexec/docker/cli-plugins/
COPY --from=terraform /bin/terraform /usr/local/bin/
COPY --from=providers /providers/ /opt/terraform/providers/
COPY --from=nacos-sdk /build/ops/tools/nacos-sync/build/nacos-sdk/ /opt/nacos-sdk/
COPY ops/ /opt/fleet/ops/
# 9 个服务、RAG 引擎与管理后台的镜像在哪里，写成 镜像仓库/属主，全小写。
ARG FLEET_IMAGE_REGISTRY=""
# 容器里已经是 root，调 Docker 不用 sudo（NAS 的样例缺省带着它）。/etc/hosts 是容器自己的一份副本，公开域名写在这里指到服务器。
ENV FLEET_DOCKER=docker DOCKER_HOST=unix:///var/run/docker.sock FLEET_NACOS_CLASSPATH=/opt/nacos-sdk/* TF_CLI_CONFIG_FILE=/opt/fleet/ops/installer/offline.tfrc FLEET_HOSTS_FILE=/etc/hosts FLEET_IMAGE_REGISTRY=${FLEET_IMAGE_REGISTRY}
# docker run 只把 Ctrl-C 转给 1 号进程。tini -g 转给整个进程组，与在终端里直接跑一样：terraform 做完手上的、写好状态再退。
ENTRYPOINT ["tini", "-g", "--", "python3", "/opt/fleet/ops/installer/entrypoint.py"]
