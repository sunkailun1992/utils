# 由 init.sh 与 apply.sh 加载，不单独执行：带管理员凭据在本容器里调 mqadmin。
umask 077
LC_ALL=C
export LC_ALL
: "${ROCKETMQ_HOME:?}" "${NAMESRV_ADDR:?}" "${ROCKETMQ_BROKER_PORT:?}"
: "${ROCKETMQ_ADMIN_USERNAME:?}" "${ROCKETMQ_ADMIN_PASSWORD:?}"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
trap 'exit 1' HUP INT TERM

# mqadmin 只从 <rocketmq.home.dir>/conf/tools.yml 读凭据，写一份到临时目录，退出时连目录一起删。
mkdir "$work/conf"
printf 'accessKey: "%s"\nsecretKey: "%s"\n' "$ROCKETMQ_ADMIN_USERNAME" "$ROCKETMQ_ADMIN_PASSWORD" >"$work/conf/tools.yml"
printf '%s\n' "$ROCKETMQ_ADMIN_PASSWORD" >"$work/secrets"

# 不走镜像里的 mqadmin 脚本：它固定要 1 GB 堆，在 broker 容器里会顶到内存上限。
# 标准输入必须断开，否则会吃掉调用方正在逐行读的内容。
# 命令行格式不对时它以 1 退出，执行中抛异常却仍以 0 退出，所以调用方一律看输出文字判断成败。
mqadmin() {
    subcommand="$1"
    shift
    java -Xms32m -Xmx128m -cp "$ROCKETMQ_HOME/conf:$ROCKETMQ_HOME/lib/*" \
        "-Drocketmq.home.dir=$work" \
        "-Drmq.logback.configurationFile=$ROCKETMQ_HOME/conf/rmq.tools.logback.xml" \
        org.apache.rocketmq.tools.command.MQAdminStartup "$subcommand" -n "$NAMESRV_ADDR" "$@" </dev/null
}

# 打印失败原因的头几行；先把含任何一个口令的行整行去掉。
reason() {
    grep -E 'Exception|CODE' "$1" | grep -v -F -f "$work/secrets" | head -n 3 | sed 's/^/    /' >&2 || :
}
