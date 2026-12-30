#!/bin/sh
# openbao 服务的入口：照官方镜像的方式启动，另外盯着监听证书，文件换过就发 SIGHUP 让 OpenBao 重读，不重启。
# 换证书的是 openbao-agent、openbao-init 或 tls-init，它们写好文件就行。代理不直接发信号：那要共用进程命名空间，
# 而主机重启时 Docker 不管这种先后，代理先起就会失败，之后也不再试。
#
# 由 tls-init 放进数据根的 openbao/run/，不直接从 init/ 绑进来：OpenBao 镜像不以 root 运行，在只认主组的 NAS 上读不到那里。
set -u

LISTENER=${FLEET_LISTENER_DIR:-/openbao/tls} # 可以换，供测试用

# 证书与私钥一起看：代理是先后写这两个文件的。
listener() { cat "$LISTENER/server.pem" "$LISTENER/server.key"; }

# 赶在 OpenBao 读证书之前记下，之后的每一次变化都看得到。exec 之后进程号不变，信号发给它就到得了 OpenBao。
server=$$
loaded=$(listener)
(
  seen=$loaded
  while :; do
    sleep 10
    current=$(listener) || continue
    # 连着两次一样才算写完
    if [ "$current" != "$loaded" ] && [ "$current" = "$seen" ]; then
      echo "openbao-serve：监听证书换过了，让 OpenBao 重读"
      kill -HUP "$server"
      loaded=$current
    fi
    seen=$current
  done
) &

exec docker-entrypoint.sh "$@"
