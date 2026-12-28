#!/usr/bin/env bash
# 流水线里装好 Java 之后、第一次跑 Gradle 之前执行：让 Gradle 先问 Maven Central 的镜像，镜像没有的文件再问 Maven Central。
# Maven Central 对 GitHub 的公用出口限流，靠重试等不过去；官方要求的是少向它要文件：https://central.sonatype.org/faq/429-error/
# 本机开发不用装。
#
# 环境变量 MAVEN_CENTRAL_MIRROR，各流水线都从同名的仓库变量取，改它不用改代码：
#   不设   用谷歌存储上的镜像（每天同步 12 次，不是谷歌官方支持的产品）
#   地址   换成自建的 Maven 仓库，https，以 / 结尾
#   off    不用镜像：gh variable set MAVEN_CENTRAL_MIRROR --body off
set -euo pipefail

mirror="${MAVEN_CENTRAL_MIRROR:-https://maven-central.storage-download.googleapis.com/maven2/}"
source_file="$(dirname "${BASH_SOURCE[0]}")/maven-central-mirror.init.gradle"
target_file="${GRADLE_USER_HOME:-${HOME}/.gradle}/init.d/maven-central-mirror.init.gradle"
rm -f "${target_file}"

if [[ "${mirror}" == off ]]; then
  echo "MAVEN_CENTRAL_MIRROR=off：不用镜像，直接问 Maven Central"
  exit 0
fi
# http 只放行本机，用例里的假仓库要用。
if [[ ! "${mirror}" =~ ^(https://|http://127\.0\.0\.1:)[A-Za-z0-9.:/_-]+/$ ]]; then
  echo "::error::MAVEN_CENTRAL_MIRROR 要写成以 / 结尾的 https 地址，或者 off"
  exit 1
fi

# 先探一次。镜像坏着还装上的话，这次构建会在约 4 分钟的重试之后失败。
# 只认状态码，不看 curl 的退出码：Retry-After 比 --retry-max-time 还长时，执行器上的 curl 不再重试，退出码却是 0。
status="$(curl --silent --show-error --location --output /dev/null --write-out '%{http_code}' --connect-timeout 5 --max-time 20 \
  --retry 2 --retry-max-time 30 "${mirror}junit/junit/4.13.2/junit-4.13.2.pom" || true)"
if [[ "${status}" != 200 ]]; then
  echo "::warning::Maven Central 的镜像连不上（状态码 ${status}），这次直接问 Maven Central"
  exit 0
fi

mkdir -p "$(dirname "${target_file}")"
sed "s|@MIRROR_URL@|${mirror}|" "${source_file}" > "${target_file}"
echo "Gradle 会先问 Maven Central 的镜像，镜像没有的再问 Maven Central"
