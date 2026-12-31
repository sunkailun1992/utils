# 域里的客户端：网关 BFF、服务间调用方与只作受众的资源方。机密客户端的密钥由 client_secrets 给，没给的由 Keycloak 生成、经 terraform output 取出。
# client_secret 本来就是敏感属性，计划与输出都不显示；用 nonsensitive 去掉变量多带的那层标记，免得已有状态多出一次只改标记的更新。

# 网关 BFF：机密客户端，授权码加 PKCE；回调与登出地址是各环境自己的登录入口（开发环境是本机网关与 admin-web 开发服务器）。
resource "keycloak_openid_client" "gateway" {
  realm_id                        = keycloak_realm.this.id
  client_id                       = "github-gateway"
  name                            = "GitHub 网关（BFF）"
  access_type                     = "CONFIDENTIAL"
  client_secret                   = nonsensitive(lookup(var.client_secrets, "gateway", null))
  standard_flow_enabled           = true
  implicit_flow_enabled           = false
  direct_access_grants_enabled    = false
  service_accounts_enabled        = false
  pkce_code_challenge_method      = "S256"
  valid_redirect_uris             = var.gateway_redirect_uris
  valid_post_logout_redirect_uris = var.gateway_post_logout_redirect_uris
  web_origins                     = var.gateway_web_origins
  frontchannel_logout_enabled     = false
  full_scope_allowed              = false
}

# 网关的作用域：默认带 github-api（受众与 user_id）；BFF 不需要离线令牌等可选作用域。
resource "keycloak_client_scope_assignments" "gateway" {
  realm_id        = keycloak_realm.this.id
  client_id       = keycloak_openid_client.gateway.id
  default_scopes  = ["basic", "acr", "profile", "email", "roles", "web-origins", keycloak_openid_client_scope.github_api.name]
  optional_scopes = []
}

# ai：调 ai-agent 时用 RFC 8693 标准令牌交换，把用户令牌换成受众 github-ai-agent、azp 为 github-ai 的令牌。
resource "keycloak_openid_client" "ai" {
  realm_id                        = keycloak_realm.this.id
  client_id                       = "github-ai"
  name                            = "GitHub AI 服务"
  access_type                     = "CONFIDENTIAL"
  client_secret                   = nonsensitive(lookup(var.client_secrets, "ai", null))
  standard_flow_enabled           = false
  implicit_flow_enabled           = false
  direct_access_grants_enabled    = false
  service_accounts_enabled        = true
  standard_token_exchange_enabled = true
  full_scope_allowed              = false
}

resource "keycloak_openid_audience_protocol_mapper" "ai_agent_audience" {
  realm_id                 = keycloak_realm.this.id
  client_id                = keycloak_openid_client.ai.id
  name                     = "aud-github-ai-agent"
  included_client_audience = keycloak_openid_client.ai_agent.client_id
  add_to_access_token      = true
  add_to_id_token          = false
}

# 交换出的 ai-agent 令牌按 github-ai 自己的映射器生成：github-ai 不分配 github-api 作用域（否则受众会扩大到所有后端），
# 只在客户端上挂 user_id 映射器，让 ai-agent 认得出是哪个用户。只写访问令牌。
resource "keycloak_openid_user_attribute_protocol_mapper" "ai_user_id" {
  realm_id            = keycloak_realm.this.id
  client_id           = keycloak_openid_client.ai.id
  name                = "user_id"
  user_attribute      = "user_id"
  claim_name          = "user_id"
  claim_value_type    = "String"
  add_to_access_token = true
  add_to_id_token     = false
  add_to_userinfo     = false
}

# rag：调 RAG 引擎的纯机器调用，只开客户端凭证。
resource "keycloak_openid_client" "rag" {
  realm_id                     = keycloak_realm.this.id
  client_id                    = "github-rag"
  name                         = "GitHub RAG 服务"
  access_type                  = "CONFIDENTIAL"
  client_secret                = nonsensitive(lookup(var.client_secrets, "rag", null))
  standard_flow_enabled        = false
  implicit_flow_enabled        = false
  direct_access_grants_enabled = false
  service_accounts_enabled     = true
  full_scope_allowed           = false
}

resource "keycloak_openid_audience_protocol_mapper" "rag_engine_audience" {
  realm_id                 = keycloak_realm.this.id
  client_id                = keycloak_openid_client.rag.id
  name                     = "aud-github-rag-engine"
  included_client_audience = keycloak_openid_client.rag_engine.client_id
  add_to_access_token      = true
  add_to_id_token          = false
}

# prometheus：抓 RAG 引擎 /metrics，只开客户端凭证。
resource "keycloak_openid_client" "prometheus" {
  realm_id                     = keycloak_realm.this.id
  client_id                    = "github-prometheus"
  name                         = "Prometheus 抓取"
  access_type                  = "CONFIDENTIAL"
  client_secret                = nonsensitive(lookup(var.client_secrets, "prometheus", null))
  standard_flow_enabled        = false
  implicit_flow_enabled        = false
  direct_access_grants_enabled = false
  service_accounts_enabled     = true
  full_scope_allowed           = false
}

resource "keycloak_openid_audience_protocol_mapper" "prometheus_rag_engine_audience" {
  realm_id                 = keycloak_realm.this.id
  client_id                = keycloak_openid_client.prometheus.id
  name                     = "aud-github-rag-engine"
  included_client_audience = keycloak_openid_client.rag_engine.client_id
  add_to_access_token      = true
  add_to_id_token          = false
}

# user-admin：user 服务管理账号用，服务账号只有 realm-management 的 manage-users 与 view-users。
resource "keycloak_openid_client" "user_admin" {
  realm_id                     = keycloak_realm.this.id
  client_id                    = "github-user-admin"
  name                         = "GitHub 用户服务（账号管理）"
  access_type                  = "CONFIDENTIAL"
  client_secret                = nonsensitive(lookup(var.client_secrets, "user_admin", null))
  standard_flow_enabled        = false
  implicit_flow_enabled        = false
  direct_access_grants_enabled = false
  service_accounts_enabled     = true
  # 管理接口只认在客户端作用域内的角色；服务账号只分配了下面两个角色，完整作用域不多给权限。
  full_scope_allowed = true
}

# 管理接口只认带 kc-admin-api 作用域的令牌（Keycloak 26.8），user 服务调 Admin API 要显式给。
resource "keycloak_client_scope_assignments" "user_admin" {
  realm_id        = keycloak_realm.this.id
  client_id       = keycloak_openid_client.user_admin.id
  default_scopes  = ["basic", "acr", "profile", "email", "roles", "web-origins", "service_account", "kc-admin-api"]
  optional_scopes = []
}

data "keycloak_openid_client" "realm_management" {
  realm_id  = keycloak_realm.this.id
  client_id = "realm-management"
}

resource "keycloak_openid_client_service_account_role" "user_admin_manage_users" {
  realm_id                = keycloak_realm.this.id
  service_account_user_id = keycloak_openid_client.user_admin.service_account_user_id
  client_id               = data.keycloak_openid_client.realm_management.id
  role                    = "manage-users"
}

resource "keycloak_openid_client_service_account_role" "user_admin_view_users" {
  realm_id                = keycloak_realm.this.id
  service_account_user_id = keycloak_openid_client.user_admin.service_account_user_id
  client_id               = data.keycloak_openid_client.realm_management.id
  role                    = "view-users"
}

# OpenBao 管理界面：维护者用浏览器或 bao login -method=oidc 经本域登录，openbao-admin 组的成员拿 admin 策略。
# 机密客户端、只开授权码；OpenBao 2.7.4 授权码登录总带 S256 PKCE（path_oidc.go），按 RFC 9700 强制要求。
# 回调：OpenBao 界面与命令行本机回调（OpenBao 文档的 localhost:8250 约定）。
resource "keycloak_openid_client" "openbao" {
  realm_id                     = keycloak_realm.this.id
  client_id                    = "github-openbao"
  name                         = "OpenBao 管理界面（维护者登录）"
  access_type                  = "CONFIDENTIAL"
  client_secret                = nonsensitive(lookup(var.client_secrets, "openbao", null))
  standard_flow_enabled        = true
  implicit_flow_enabled        = false
  direct_access_grants_enabled = false
  service_accounts_enabled     = false
  pkce_code_challenge_method   = "S256"
  valid_redirect_uris          = ["${var.openbao_url}/ui/vault/auth/oidc/oidc/callback", "http://localhost:8250/oidc/callback"]
  web_origins                  = []
  frontchannel_logout_enabled  = false
  full_scope_allowed           = false
}

# OpenBao 的登录角色按 preferred_username 认人（profile），不需要邮箱、角色与跨域。
resource "keycloak_client_scope_assignments" "openbao" {
  realm_id        = keycloak_realm.this.id
  client_id       = keycloak_openid_client.openbao.id
  default_scopes  = ["basic", "acr", "profile"]
  optional_scopes = []
}

# 组成员写进 ID 令牌的 groups（不带路径），OpenBao 按它把 openbao-admin 映射到外部组；访问令牌不带。
resource "keycloak_openid_group_membership_protocol_mapper" "openbao_groups" {
  realm_id            = keycloak_realm.this.id
  client_id           = keycloak_openid_client.openbao.id
  name                = "groups"
  claim_name          = "groups"
  full_path           = false
  add_to_id_token     = true
  add_to_access_token = false
  add_to_userinfo     = true
}

# OpenBao 管理员组。成员不归 Terraform 管：装的时候建的第一个管理员由 ops/scripts/first_admin.py 放进来，别的由维护者在 Keycloak 管理台加入。
resource "keycloak_group" "openbao_admin" {
  realm_id = keycloak_realm.this.id
  name     = "openbao-admin"
}

# 只作受众的资源方：不开任何登录流程。
resource "keycloak_openid_client" "ai_agent" {
  realm_id    = keycloak_realm.this.id
  client_id   = "github-ai-agent"
  name        = "GitHub AI Agent（受众）"
  access_type = "BEARER-ONLY"
}

resource "keycloak_openid_client" "rag_engine" {
  realm_id    = keycloak_realm.this.id
  client_id   = "github-rag-engine"
  name        = "RAG 引擎（受众）"
  access_type = "BEARER-ONLY"
}

resource "keycloak_openid_client" "mcp" {
  realm_id    = keycloak_realm.this.id
  client_id   = "github-mcp"
  name        = "GitHub MCP（受众）"
  access_type = "BEARER-ONLY"
}
