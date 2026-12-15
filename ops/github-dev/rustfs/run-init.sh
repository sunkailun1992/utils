#!/usr/bin/env bash
# 从维护者的 Mac 在 NAS 上跑一次 init-github-dev.sh。可以重复执行。
#   run-init.sh            建桶、策略、用户；用户已存在就不动它的密钥
#   run-init.sh rotate     另外给应用用户换新密钥
# 生成了新密钥时，标准输出是一行 {"accessKey":…,"secretKey":…}，要重定向到 0600 的私有文件；每步结果在标准错误。
# 根凭据从 orb-rustfs 的容器环境经管道交给初始化容器，不经过 Mac、不落盘；容器用完即删。
set -euo pipefail

NAS=${NAS_SSH:?请设置 NAS_SSH，例如 ~/.ssh/config 里 NAS 的主机别名}
# rustfs/rc v0.1.38
IMAGE=rustfs/rc@sha256:3c080aff53f0d3b06554fd08711d05c80be40bd7e56001874d7df5e18d5ec88a
case "${1:-}" in
  '') rotate=0 ;;
  rotate) rotate=1 ;;
  *) echo "用法：run-init.sh [rotate]" >&2; exit 2 ;;
esac
if [ -t 1 ]; then echo "标准输出可能是新密钥，请重定向到私有文件" >&2; exit 2; fi

cd "$(dirname "$0")"
tar --no-xattrs --no-mac-metadata -cf - init-github-dev.sh app-policy.json -C "$(mkcert -CAROOT)" rootCA.pem |
  ssh -o BatchMode=yes "$NAS" "
    set -eu
    docker() { sudo -n docker \"\$@\"; }
    id=\$(docker create -i --log-driver none --network orb_env_default --cap-drop ALL --security-opt no-new-privileges \
      --tmpfs /run/init:rw,noexec,nosuid,size=16m,mode=1777 -e ROTATE_APP_SECRET=$rotate --entrypoint sh $IMAGE /opt/init-github-dev.sh)
    trap 'docker rm -f \"\$id\" > /dev/null' EXIT
    docker cp - \"\$id:/opt\" > /dev/null
    docker inspect orb-rustfs --format '{{json .Config.Env}}' | docker start -ai \"\$id\"
  "
