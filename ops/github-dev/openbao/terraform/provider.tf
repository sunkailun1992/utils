# 连接参数全部来自本机私有工具 bao_terraform.py 设的环境变量：VAULT_ADDR（https://<NAS>:18200）、VAULT_CACERT（离线根）、
# VAULT_TLS_SERVER_NAME（openbao.github-dev.internal，按服务器名校验）、VAULT_TOKEN（首次是 root token，之后是 terraform 这个 AppRole
# 登录得到的短期令牌）。直接用这个令牌、不另建子令牌：terraform 策略因此不需要 auth/token/create。
provider "vault" {
  skip_child_token = true
}
