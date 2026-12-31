#!/bin/bash
# 核对向量库真的能用：建一个临时集合，写两个向量，查最近的那个，再把集合删掉。由 bootstrap.py check 在 qdrant 容器里跑，那里没有挂这个目录，
# 内容是当参数带进去的；镜像里也没有 curl，用 bash 自带的 /dev/tcp 发请求。它没有密钥，所以没有“该拒绝的”可核对。
set -eu
LC_ALL=C
port="${FLEET_CHECK_PORT:-6333}"  # 只有用例会另外给
collection=/collections/fleet-check  # 业务的集合都叫 <环境>_rag，撞不上

fail() {
    echo "$1" >&2
    exit 1
}

# ask 方法 路径 [正文]：应答的正文放进 answer，状态码不是 200 就算没成。写 1.0，应答就不分块。
ask() {
    exec 3<>"/dev/tcp/127.0.0.1/$port" || fail "连不上向量库"
    printf '%s %s HTTP/1.0\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: %s\r\n\r\n%s' "$1" "$2" "${#3}" "$3" >&3
    answer=$(cat <&3)
    exec 3>&-
    [[ "${answer%%$'\r'*}" == *" 200"* ]]
}

# 上一次中途断掉的先清掉；没有的话，删它也回 200。
ask DELETE "$collection" "" || fail "删不掉向量库里上次留下的临时集合"
ask PUT "$collection" '{"vectors": {"size": 4, "distance": "Cosine"}}' || fail "向量库建不了集合：看它的数据目录还写不写得进"
ask PUT "$collection/points?wait=true" '{"points": [{"id": 1, "vector": [1, 0, 0, 0]}, {"id": 2, "vector": [0, 1, 0, 0]}]}' || fail "向量写不进去"
ask POST "$collection/points/query" '{"query": [0.1, 0.9, 0, 0], "limit": 1}' || fail "向量库查不了"
[[ "$answer" == *'"id":2'* && "$answer" != *'"id":1'* ]] || fail "向量库查出来的不是最近的那个"
ask DELETE "$collection" "" || fail "写进向量库的删不掉"
! ask GET "$collection" "" || fail "向量库里的临时集合删了还在"
echo "写、查、删都正常"
