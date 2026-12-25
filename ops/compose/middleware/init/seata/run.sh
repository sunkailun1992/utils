#!/bin/sh
# 在前台跑 Seata。官方启动脚本把 Java 放到后台就返回，镜像缺省命令再用 tail -f 挂住容器：
# Java 退出了容器还在，停容器的信号也到不了 Java。这里在同一个 shell 里加载启动脚本，拿到 Java 的进程号，
# 把停止信号转给它；它退出时容器以同样的状态退出，由 restart 策略拉起。

# 容器里用缺省值，只有用例会改这个路径。
launcher="${SEATA_LAUNCHER:-/seata-server/bin/seata-server.sh}"

# 启动脚本要 bash，并且靠 $0 找安装目录，所以把它的路径当 $0 传进去。
exec bash -c '
. "$0"
child=$!
trap "kill -TERM $child 2>/dev/null" TERM INT
wait "$child"
status=$?
# 收到信号时 wait 会先返回，Java 还在做收尾，继续等到它真的退出。
while kill -0 "$child" 2>/dev/null; do
    wait "$child"
    status=$?
done
exit "$status"
' "$launcher"
