variable "nas_host" {
  description = "NAS 的服务地址（IP），来自本机私有 env；用于维护者经网页界面（18210）OIDC 登录的回调地址"
  type        = string
}

variable "root_ca_pem_file" {
  description = "离线根证书（公开）的本机路径：各服务证书认证角色信任它"
  type        = string
}

variable "keycloak_issuer" {
  description = "Keycloak github-dev 域的签发方地址（https://<NAS>:18443/realms/github-dev），来自本机私有 env"
  type        = string
}

variable "keycloak_ca_pem_file" {
  description = "Keycloak 的 HTTPS 证书由 mkcert 签发：OpenBao 取 OIDC 发现文档时信任的根（mkcert -CAROOT 下的 rootCA.pem）"
  type        = string
}

variable "oidc_client_secret" {
  description = "Keycloak 客户端 github-openbao 的密钥，来自本机私有 env"
  type        = string
  sensitive   = true
}
