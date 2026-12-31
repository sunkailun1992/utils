variable "realm" {
  description = "域名，就是环境名"
  type        = string

  validation {
    condition     = can(regex("^[a-z]([a-z0-9-]{0,30}[a-z0-9])?$", var.realm))
    error_message = "realm 要以小写字母开头，只含小写字母、数字与连字符，不以连字符结尾，最长 32 个字符。"
  }
}

variable "realm_display_name" {
  description = "登录页上显示的名称；不给就用域名"
  type        = string
  default     = null
}

variable "keycloak_url" {
  description = "Keycloak 对外地址（https://<主机>:<端口>），签发方地址由它拼出"
  type        = string
}

variable "root_ca_file" {
  description = "签 Keycloak HTTPS 证书的根证书的本机路径"
  type        = string
}

variable "admin_client_id" {
  description = "master 域管理客户端 ID"
  type        = string
}

variable "admin_client_secret" {
  description = "master 域管理客户端密钥"
  type        = string
  sensitive   = true
}

variable "gateway_redirect_uris" {
  description = "网关登录回调：<浏览器看到的来源>/login/oauth2/code/keycloak，至少一个"
  type        = list(string)

  validation {
    condition     = length(var.gateway_redirect_uris) > 0
    error_message = "gateway_redirect_uris 至少给一个：开授权码流程的客户端没有回调就建不了。"
  }
}

variable "gateway_post_logout_redirect_uris" {
  description = "登出后跳回的地址：<浏览器看到的来源>/"
  type        = list(string)
}

variable "gateway_web_origins" {
  description = "网关客户端允许的跨域来源；登录由网关在服务端完成，一般空着"
  type        = list(string)
  default     = []
}

variable "openbao_url" {
  description = "OpenBao 网页界面的地址（https://<主机>:<端口>），用于维护者登录 OpenBao 的回调"
  type        = string
}

variable "client_secrets" {
  description = "各机密客户端的密钥，键是本目录里的客户端资源名；没给的由 Keycloak 生成"
  type        = map(string)
  sensitive   = true
  default     = {}

  validation {
    condition     = length(setsubtract(keys(var.client_secrets), ["gateway", "ai", "rag", "prometheus", "user_admin", "openbao"])) == 0
    error_message = "client_secrets 的键只能是 gateway、ai、rag、prometheus、user_admin、openbao。"
  }
}

variable "strict_transport_security" {
  description = "登录页带的 Strict-Transport-Security（HSTS）；不给就用 Keycloak 的缺省值，空串是不发。它按主机名生效、不分端口，同一个主机名上还有 http 页面时要给空串"
  type        = string
  default     = null
}

variable "manage_master" {
  description = "管 master 域：建 terraform-admin 服务账号与人工管理员；关着时一直用引导管理客户端"
  type        = bool
  default     = true
}

variable "admin_username" {
  description = "人工管理员的用户名，manage_master 开着时要给"
  type        = string
  default     = ""
}

variable "admin_user_password" {
  description = "人工管理员的初始口令，manage_master 开着时要给"
  type        = string
  sensitive   = true
  default     = ""
}
