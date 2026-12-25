#!/usr/bin/env bash
# 核对一个构建好的服务镜像。不连任何外部系统，不需要口令，CI 与本机都能跑（要 docker、jq、openssl）。
#   1. 镜像配置：数字用户 10001，基础镜像的入口脚本还在，启动的是解包后的 application.jar，没有带环境的变量。
#   2. 入口脚本：在“非 root、只读根文件系统、只有 /tmp 可写”下能把挂进来的 CA 并入 JVM 信任库；健康检查要用的 curl 还在。
#   3. 应用：解包后的类路径能把 Spring Boot 跑起来，而且连不上 Nacos 时报启动失败并退出，不会在没有配置的情况下起来。
# 用法：bash ops/image/check_image.sh <镜像>
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "用法：bash ops/image/check_image.sh <镜像>" >&2
  exit 2
fi

image="$1"
work="$(mktemp -d)"
container="fleet-image-check-$$"

cleanup() {
  docker rm --force "${container}" >/dev/null 2>&1 || true
  rm -rf "${work}"
}
trap cleanup EXIT

fail() {
  echo "镜像核对没通过：$1" >&2
  exit 1
}

# 与 ops/compose/services、ops/k8s/fleet 里同样的限制。
limits=(--read-only --tmpfs "/tmp:exec,mode=1777,size=256m" --cap-drop ALL --security-opt no-new-privileges)

config="$(docker image inspect --format '{{json .Config}}' "${image}")"
expect() {
  jq --exit-status "$2" <<<"${config}" >/dev/null || fail "$1"
}
expect "运行用户应当是 10001:10001" '.User == "10001:10001"'
expect "基础镜像自带的入口脚本不见了" '.Entrypoint == ["/__cacert_entrypoint.sh"]'
expect "启动命令应当是解包后的 application.jar" '.Cmd == ["java", "-jar", "application.jar"]'
expect "镜像里有带环境的变量或 JVM 参数" \
  '[.Env[] | select(test("^(APP_ENV|SPRING_|GITHUB_|FLEET_|AI_|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS)"))] | length == 0'

openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj "/CN=fleet-image-check" \
  -keyout "${work}/ca.key" -out "${work}/ca.crt" 2>/dev/null
chmod 0644 "${work}/ca.crt"
docker run --rm "${limits[@]}" --env USE_SYSTEM_CA_CERTS=1 \
  --volume "${work}/ca.crt:/certificates/fleet-extra-ca.crt:ro" "${image}" sh -c '
    set -eu
    [ "$(id -u)" = 10001 ]
    command -v curl >/dev/null
    keytool -list -v -keystore "${JRE_CACERTS_PATH}" -storepass changeit 2>/dev/null | grep -q "CN=fleet-image-check"
  ' || fail "非 root 加只读根文件系统下，入口脚本没有把额外的 CA 并入 JVM 信任库，或者镜像里没有 curl"

# 服务的引导配置里带着 Nacos 的缺省地址，这里换成容器里没有程序在听的端口：不换的话，在连得到那台 Nacos 的机器上核对，
# 会真的往测试环境起一个实例。
docker run --detach --name "${container}" "${limits[@]}" --memory 768m \
  --env APP_ENV=test --env GITHUB_NACOS_SERVER_ADDR=127.0.0.1:1 --env JAVA_TOOL_OPTIONS=-Duser.home=/tmp \
  "${image}" >/dev/null
for _ in $(seq 180); do
  [[ "$(docker inspect --format '{{.State.Running}}' "${container}")" == "true" ]] || break
  sleep 1
done
state="$(docker inspect --format '{{.State.Status}} {{.State.ExitCode}}' "${container}")"
docker logs "${container}" >"${work}/start.log" 2>&1
if [[ "${state}" == "exited 0" || "${state}" != exited\ * ]] \
  || ! grep -qE 'APPLICATION FAILED TO START|Application run failed' "${work}/start.log"; then
  tail -n 80 "${work}/start.log" >&2
  fail "连不上 Nacos 时，应用应当由 Spring Boot 报启动失败并以非 0 退出；现在的状态是 ${state}"
fi

echo "镜像核对通过：${image}"
