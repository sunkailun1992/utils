#!/bin/sh
# bootstrap.py provision 在 broker 容器里执行：把标准输入描述的主题、消费组、账号与授权落到 broker。
#
# 每行一条，空行与 # 开头的行跳过：
#   topic <名字>
#   group <名字>
#   user <账号> <口令>
#   acl <账号> <资源> <动作>
# 资源写 Topic:<名字> 或 Group:<名字>，名字末尾带 * 表示前缀；动作写 Pub、Sub、Get 等，多个用逗号或空格隔开。
# 同一账号同一资源写了多行时，动作取并集。
#
# 可重复执行：先查一遍现状，只写缺的或不同的。已有主题与消费组的参数不改，多出来的账号、主题、授权不删。
# 输出每行是“类型 名字 状态”，状态有 created、updated、unchanged、failed，不含口令。
# 退出码：0 全部就绪；1 broker 连不上或有没写成功的；2 输入有问题，什么都没写。
set -eu
# 资源名里的 * 不能被当成文件名通配符展开。
set -f
. "${0%/*}/lib.sh"
broker="127.0.0.1:$ROCKETMQ_BROKER_PORT"

# 动作统一成固定写法与顺序，期望与现状才能直接比；有不认识的动作就返回空串。
normalize='
function normalize(text,    parts, count, i, wanted, result) {
    count = split(text, parts, /[ ,\t]+/)
    for (i = 1; i <= count; i++) if (parts[i] != "") wanted[tolower(parts[i])] = 1
    count = split("All Pub Sub Create Update Delete Get List", parts, " ")
    result = ""
    for (i = 1; i <= count; i++) if (tolower(parts[i]) in wanted) {
        result = result (result == "" ? "" : ",") parts[i]
        delete wanted[tolower(parts[i])]
    }
    for (i in wanted) return ""
    return result
}'

cat >"$work/input"
for name in topics groups users acls todo; do
    : >"$work/$name"
done

# 整份先校验再动手。报错只给行号与原因，不带原文，因为 user 行里有口令。
awk -v dir="$work" -v admin="$ROCKETMQ_ADMIN_USERNAME" "$normalize"'
function bad(reason) {
    print "第 " NR " 行：" reason > "/dev/stderr"
    failed = 1
}
function account(name) {
    return name ~ /^[A-Za-z0-9][A-Za-z0-9._-]*$/
}
{ sub(/\r$/, "") }
NF == 0 || $1 ~ /^#/ { next }
$1 == "topic" || $1 == "group" {
    if (NF != 2 || length($2) > 127 || $2 !~ /^[A-Za-z0-9%|_-]+$/) { bad("名字不合法"); next }
    if (($1, $2) in seen) next
    seen[$1, $2] = 1
    print $2 > (dir "/" $1 "s")
    next
}
$1 == "user" {
    if (NF != 3 || !account($2) || $3 !~ /^[A-Za-z0-9._~+\/=-]+$/) { bad("账号或口令不合法"); next }
    if ($2 == admin) { bad("不能改管理员账号"); next }
    if ($2 in password) {
        if (password[$2] "" != $3 "") bad("同一个账号写了两个口令")
        next
    }
    password[$2] = $3
    print $2, $3 > (dir "/users")
    print $3 >> (dir "/secrets")
    next
}
$1 == "acl" {
    if (NF < 4 || !account($2)) { bad("要写成 acl <账号> <资源> <动作>"); next }
    if ($2 == admin) { bad("不能改管理员账号"); next }
    colon = index($3, ":")
    kind = tolower(substr($3, 1, colon - 1))
    name = substr($3, colon + 1)
    if (kind == "topic") kind = "Topic"
    else if (kind == "group") kind = "Group"
    else { bad("资源要以 Topic: 或 Group: 开头"); next }
    if (name == "" || length(name) > 127 || name !~ /^[A-Za-z0-9%|_-]*[*]?$/) { bad("资源名不合法"); next }
    actions = $4
    for (i = 5; i <= NF; i++) actions = actions "," $i
    if (normalize(actions) == "") { bad("动作不合法"); next }
    key = $2 " " kind ":" name
    if (key in granted) actions = granted[key] "," actions
    else order[++total] = key
    granted[key] = actions
    next
}
{ bad("不认识的类型，只收 topic、group、user、acl") }
END {
    if (failed) exit 1
    for (i = 1; i <= total; i++) print order[i], normalize(granted[order[i]]) > (dir "/acls")
}' "$work/input" || exit 2

created=0
updated=0
unchanged=0
failed=0
report() {
    echo "$1 $2 $3"
    eval "$3=\$(($3 + 1))"
}

# 成功时每个子命令都会打印一句固定的话，没有这句话就算失败。
attempt() {
    expected="$1"
    shift
    mqadmin "$@" >"$work/output" 2>&1 || :
    grep -qF -- "$expected" "$work/output"
}

# 账号表里总有管理员自己这一行，看不到就是凭据不对或 broker 没就绪，后面都不用试。表里有明文口令，不打印。
mqadmin listUser -b "$broker" >"$work/have-users" 2>"$work/output" || :
if ! awk -v user="$ROCKETMQ_ADMIN_USERNAME" '$1 == user { found = 1 } END { exit !found }' "$work/have-users"; then
    echo "apply：用管理员凭据查不到 broker 上的账号" >&2
    reason "$work/output"
    exit 1
fi

# 导出的是带缩进的 JSON，压平后按键取名字；这些名字里不会有逗号、引号与花括号。
export_names() {
    if ! attempt "$2 success" exportMetadata -b "$broker" "$1" -f "$work/export"; then
        echo "apply：导出现有的主题或消费组失败" >&2
        reason "$work/output"
        exit 1
    fi
    tr -d ' \t\r\n' <"$work/export/$2" | tr ',{}' '\n\n\n' | sed -n "s/^\"$3\":\"\\(.*\\)\"\$/\\1/p"
}

if [ -s "$work/topics" ]; then
    export_names -t topic.json topicName >"$work/have-topics"
    while read -r name; do
        if grep -qxF -- "$name" "$work/have-topics"; then
            report topic "$name" unchanged
        elif attempt "create topic to $broker success" updateTopic -b "$broker" -t "$name" -r 8 -w 8; then
            report topic "$name" created
        else
            report topic "$name" failed
            reason "$work/output"
        fi
    done <"$work/topics"
fi

if [ -s "$work/groups" ]; then
    export_names -g subscriptionGroup.json groupName >"$work/have-groups"
    while read -r name; do
        if grep -qxF -- "$name" "$work/have-groups"; then
            report group "$name" unchanged
        # 这两个开关 broker 自动建组时是开的，命令行缺省却是关的，不写会建出与自动建组不同的消费组。
        elif attempt "create subscription group to $broker success" \
            updateSubGroup -b "$broker" -g "$name" -m true -d true; then
            report group "$name" created
        else
            report group "$name" failed
            reason "$work/output"
        fi
    done <"$work/groups"
fi

# 口令用 --password= 传：分成两个参数时，以 - 开头的口令会被当成另一个选项。
while read -r name password; do
    current=$(awk -v user="$name" '$1 "" == user "" { print $2 }' "$work/have-users")
    if [ "$current" = "$password" ]; then
        report user "$name" unchanged
        continue
    fi
    if [ -z "$current" ]; then
        status=created
        attempt "create user to $broker success" \
            createUser -b "$broker" -u "$name" "--password=$password" -t Normal || status=failed
    else
        status=updated
        attempt "update user to $broker success" \
            updateUser -b "$broker" -u "$name" "--password=$password" || status=failed
    fi
    report user "$name" "$status"
    [ "$status" != failed ] || reason "$work/output"
done <"$work/users"

if [ -s "$work/acls" ]; then
    # 一个授权都没有时这条命令什么也不打印，所以按有没有异常判断。
    mqadmin listAcl -b "$broker" >"$work/acl-table" 2>"$work/output" || :
    if grep -q Exception "$work/output"; then
        echo "apply：查现有授权失败" >&2
        reason "$work/output"
        exit 1
    fi
    awk "$normalize"'
    $1 ~ /^User:/ && tolower($NF) == "allow" {
        first = index($0, "[")
        last = index($0, "]")
        if (first && last > first) print substr($1, 6), $3, normalize(substr($0, first + 1, last - first - 1))
    }' "$work/acl-table" >"$work/have-acls"

    while read -r name resource actions; do
        if grep -qxF -- "$name $resource $actions" "$work/have-acls"; then
            report acl "$name $resource" unchanged
        elif awk -v user="$name" -v resource="$resource" \
            '$1 "" == user "" && $2 "" == resource "" { found = 1 } END { exit !found }' "$work/have-acls"; then
            echo "$name $actions updated $resource" >>"$work/todo"
        else
            echo "$name $actions created $resource" >>"$work/todo"
        fi
    done <"$work/acls"

    # 同一账号、同样动作的资源并成一次调用；broker 按资源整条替换，没有就新建，不影响别的资源。
    awk '{
        key = $1 " " $2 " " $3
        if (key in resources) resources[key] = resources[key] "," $4
        else { order[++total] = key; resources[key] = $4 }
    } END { for (i = 1; i <= total; i++) print order[i], resources[order[i]] }' "$work/todo" >"$work/batches"

    while read -r name actions status resources; do
        attempt "create acl to $broker success" \
            createAcl -b "$broker" -s "User:$name" -r "$resources" -a "$actions" -d Allow || status=failed
        for resource in $(echo "$resources" | tr ',' ' '); do
            report acl "$name $resource" "$status"
        done
        [ "$status" != failed ] || reason "$work/output"
    done <"$work/batches"
fi

echo "summary created=$created updated=$updated unchanged=$unchanged failed=$failed"
[ "$failed" -eq 0 ] || exit 1
