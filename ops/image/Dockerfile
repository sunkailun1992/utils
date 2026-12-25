# 9 个 Java 服务共用的镜像定义。只做装配：bootJar 与 OTel agent 文件先在外面构建好，按固定布局放进构建上下文。
#
#   application.jar                       服务的 bootJar（build/libs/<服务名>.jar），改成这个固定名字
#   otel/opentelemetry-javaagent-*.jar    ops/observability/agent-extension 的 runtimeChecksums 任务产物：
#   otel/fleet-privacy-extension-*.jar    把 build/runtime 目录原样拷成 otel/
#   otel/SHA256SUMS
#
# 这里不写地址、口令、证书与环境名；服务 jar 里的引导配置带着 Nacos 的缺省值，由部署时的变量盖掉。
# 运行时要给什么、有哪些要求，见同目录 README.md。

# 按多架构索引的摘要锁定，换摘要的步骤见 README.md。内网构建用 --build-arg BASE_IMAGE=… 换成内网仓库里的同一个镜像。
ARG BASE_IMAGE=eclipse-temurin:21-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7

# 第一阶段跑在构建机自己的架构上：核对 agent 文件，把 bootJar 拆成四层。产物与架构无关，这一阶段不进最终镜像。
FROM --platform=$BUILDPLATFORM ${BASE_IMAGE} AS unpack
WORKDIR /unpack
COPY otel/ otel/
# 官方 agent 的摘要，与 agent-extension/build.gradle 里的是同一个值；隐私扩展是自己编的，按随产物给出的 SHA256SUMS 核对。
ARG OTEL_AGENT_SHA256=e43a270df53c6f423e0ab157be9c27ccc01d5dc3232e162fe54777573db2f149
# 镜像里用不带版本的固定文件名，换 agent 版本时部署清单不用改。目录里多一个或少一个版本都会让 install 失败。
RUN set -eu; \
    cd otel; \
    sha256sum --check --strict SHA256SUMS; \
    for jar in *.jar; do grep -qF "  ${jar}" SHA256SUMS; done; \
    echo "${OTEL_AGENT_SHA256}  $(echo opentelemetry-javaagent-*.jar)" | sha256sum --check --strict -; \
    install -D -m 0644 opentelemetry-javaagent-*.jar ../agent/opentelemetry-javaagent.jar; \
    install -D -m 0644 fleet-privacy-extension-*.jar ../agent/fleet-privacy-extension.jar
COPY application.jar ./
RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted

# 第二阶段只有 COPY，没有 RUN：出别的架构的镜像不需要模拟器。
FROM ${BASE_IMAGE}
WORKDIR /application
# agent 与隐私扩展只是放在镜像里，缺省不启用，开不开由部署清单决定。
COPY --from=unpack /unpack/agent/ /opt/otel/
# 四层按变化频率从低到高排，改业务代码只影响最后一层。
COPY --from=unpack /unpack/extracted/dependencies/ ./
COPY --from=unpack /unpack/extracted/spring-boot-loader/ ./
COPY --from=unpack /unpack/extracted/snapshot-dependencies/ ./
COPY --from=unpack /unpack/extracted/application/ ./
# 写数字而不是用户名：Kubernetes 的 runAsNonRoot 只认数字，挂进来的身份目录也按这个 UID 给属主。
USER 10001:10001
# 不写 ENTRYPOINT，保留基础镜像自带的入口脚本：设了 USE_SYSTEM_CA_CERTS 时它把 /certificates 下以 crt 结尾的证书
# 并入 JVM 信任库，然后 exec 下面这条命令，停止信号直接到 JVM。启动的是解包后的 application.jar，不是原来的 bootJar。
CMD ["java", "-jar", "application.jar"]
