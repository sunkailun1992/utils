#!/bin/sh
# 一次性任务：建 Keycloak 与 OpenBao 自己的角色和同名库。已经就绪时不改任何东西，可反复执行。
# 业务库按环境建，不在这里，由 bootstrap.py provision 建。口令只走环境变量，不进命令行参数，也不打印。
set -eu
here="${0%/*}"

# 口令只在数据目录为空、第一次初始化时写进去，之后改 .env 不会改它，所以先单独核对并说清楚。
if ! psql -X -q -w -c "SELECT 1" >/dev/null; then
    echo "postgres-init：超级用户登录不上。数据目录如果是以前建的，MW_POSTGRES_SUPERUSER_PASSWORD 要写当时的口令；" >&2
    echo "postgres-init：要换口令，按 README.md 的“换口令”先在容器里改，再改 .env。" >&2
    exit 1
fi

# 真的建了东西才会打印 CREATE ROLE、CREATE DATABASE、REVOKE，都就绪时没有输出。
psql -X -w -v ON_ERROR_STOP=1 -f "$here/instance.sql"

# 角色名与库名相同。能用 .env 里的口令登录就不动，登录不上才改成它。
ensure_password() {
    role="$1"
    password="$2"
    if PGUSER="$role" PGPASSWORD="$password" PGDATABASE="$role" psql -X -q -w -c "SELECT 1" >/dev/null 2>&1; then
        echo "$role 未变"
        return
    fi
    FLEET_ROLE="$role" FLEET_ROLE_PASSWORD="$password" \
        psql -X -q -w -v ON_ERROR_STOP=1 -v VERBOSITY=terse -f "$here/password.sql"
    if ! PGUSER="$role" PGPASSWORD="$password" PGDATABASE="$role" psql -X -q -w -c "SELECT 1" >/dev/null; then
        echo "postgres-init：$role 改过口令后仍登录不上" >&2
        exit 1
    fi
    echo "$role 已设口令"
}

ensure_password keycloak "${KEYCLOAK_DB_PASSWORD:?}"
ensure_password openbao "${OPENBAO_DB_PASSWORD:?}"
