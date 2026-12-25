variable "trust_domain" {
  description = "SPIFFE 信任域，就是环境名；各身份、DNS 名与说明文字都由它派生"
  type        = string

  validation {
    condition     = can(regex("^[a-z]([a-z0-9-]{0,30}[a-z0-9])?$", var.trust_domain))
    error_message = "trust_domain 要以小写字母开头，只含小写字母、数字与连字符，不以连字符结尾，最长 32 个字符。"
  }
}

variable "root_ca_pem_file" {
  description = "身份根证书（公开）的本机路径：各服务的证书认证角色信任它"
  type        = string
}

variable "namespace" {
  description = "OpenBao 的命名空间；空串是根命名空间"
  type        = string
  default     = ""
}

variable "adopt_bootstrap_pki" {
  description = "接管初始化时已经建好的 pki 挂载与 openbao 角色；两样都还没有、要由 Terraform 新建时关掉"
  type        = bool
  default     = true
}

variable "enable_approle" {
  description = "AppRole 登录：服务首次取证与证书过期后重新取证，以及续签服务器证书的 Agent"
  type        = bool
  default     = true
}

variable "enable_oidc_admin" {
  description = "维护者经 Keycloak（OIDC）登录；开着时下面四项都要给"
  type        = bool
  default     = true
}

variable "admin_ui_url" {
  description = "维护者打开网页界面用的地址（https://<主机>:<端口>），用于登录回调"
  type        = string
  default     = ""
}

variable "keycloak_issuer" {
  description = "本环境 Keycloak 域的签发方地址（https://<主机>:<端口>/realms/<环境名>）"
  type        = string
  default     = ""
}

variable "keycloak_ca_pem_file" {
  description = "签 Keycloak HTTPS 证书的根证书的本机路径：OpenBao 取 OIDC 发现文档时信任它"
  type        = string
  default     = ""
}

variable "oidc_client_secret" {
  description = "Keycloak 客户端 github-openbao 的密钥"
  type        = string
  sensitive   = true
  default     = ""
}

variable "enable_kubernetes_auth" {
  description = "Kubernetes 认证：集群里的服务用投射令牌首次取证；开着时下面四项都要给"
  type        = bool
  default     = false
}

variable "kubernetes_host" {
  description = "集群 API 的地址（https://<主机>:<端口>），OpenBao 要连得上，主机要在 API 证书的名字里"
  type        = string
  default     = ""
}

variable "kubernetes_ca_pem_file" {
  description = "签集群 API 证书的 CA 的本机路径"
  type        = string
  default     = ""
}

variable "kubernetes_token_reviewer_jwt" {
  description = "调 TokenReview 用的令牌，它的 ServiceAccount 要绑 system:auth-delegator"
  type        = string
  sensitive   = true
  default     = ""
}

variable "kubernetes_namespace" {
  description = "服务所在的命名空间，只认这一个"
  type        = string
  default     = ""
}
