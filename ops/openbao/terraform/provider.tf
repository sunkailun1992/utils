# 连接参数全部来自本机私有工具 bao_terraform.py 设的环境变量：VAULT_ADDR（https://<NAS>:18200）、VAULT_CACERT（离线根）、
# VAULT_TLS_SERVER_NAME（openbao.github-dev.internal，按服务器名校验）、VAULT_TOKEN（首次是 root token，之后是维护者经 Keycloak 管理登录
# 得到的短期令牌，只在工具进程内存里、跑完吊销）。直接用这个令牌、不另建子令牌。
provider "vault" {
  skip_child_token = true
}
