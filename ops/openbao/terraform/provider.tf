# 连接参数全部来自环境变量，由 ops/openbao/apply_env.py 或本机私有工具 bao_terraform.py 设好：VAULT_ADDR、VAULT_CACERT（身份根）、
# VAULT_TLS_SERVER_NAME（openbao.<信任域>.internal，按服务器名校验）、VAULT_TOKEN（首次是 root token，之后是维护者经 Keycloak 管理登录
# 得到的短期令牌）。直接用这个令牌、不另建子令牌。
provider "vault" {
  skip_child_token = true
  # 空串就是根命名空间
  namespace = var.namespace == "" ? null : var.namespace
}
