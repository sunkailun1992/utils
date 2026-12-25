# 认证方法（设计第一期第 2 节）：各服务凭当前证书经证书认证续期，证书缺失或过期时用 AppRole 取证；两种登录的令牌都只活 5 分钟，
# 只带本服务的签发策略。维护者经 Keycloak（OIDC）登录，只有组 openbao-admin 的成员能登录，拿 admin 策略。Terraform 也用这条管理
# 登录运行，不留专用的长期凭据（补审 I-2：原来的 AppRole terraform 能改策略与认证方式、能签任意身份，实际等同管理员）。

resource "vault_auth_backend" "cert" {
  type        = "cert"
  path        = "cert"
  description = "Workloads renew with their current SPIFFE certificate"
}

resource "vault_cert_auth_backend_role" "service" {
  for_each         = toset(local.services)
  backend          = vault_auth_backend.cert.path
  name             = each.key
  certificate      = file(var.root_ca_pem_file)
  allowed_uri_sans = ["spiffe://${local.trust_domain}/${each.key}"]
  token_ttl        = 300
  token_max_ttl    = 300
  token_policies   = ["${each.key}-sign"]
}

# 第三期（计划取舍 4）：user 的令牌服务另用一个角色登录，不给续期用的 user 角色加权限（那个角色的令牌只活 5 分钟、只能签自己的证书）。
# 同样只认 user 的身份；令牌 15 分钟、最长 1 小时，由 Spring Vault 的会话管理器到期前续期、续不上重新登录。
resource "vault_cert_auth_backend_role" "user_tts" {
  backend          = vault_auth_backend.cert.path
  name             = "user-tts"
  certificate      = file(var.root_ca_pem_file)
  allowed_uri_sans = ["spiffe://${local.trust_domain}/user"]
  token_ttl        = 900
  token_max_ttl    = 3600
  token_policies   = ["user-tts"]
}

resource "vault_auth_backend" "approle" {
  count       = var.enable_approle ? 1 : 0
  type        = "approle"
  path        = "approle"
  description = "First enrollment and re-enrollment after expiry; the agent"
}

# dev 的 secret_id 长期有效（兼作证书过期后的取证，设计第四轮）；正式环境改为只能用一次。
resource "vault_approle_auth_backend_role" "service" {
  for_each           = var.enable_approle ? toset(local.services) : toset([])
  backend            = vault_auth_backend.approle[0].path
  role_name          = each.key
  token_ttl          = 300
  token_max_ttl      = 300
  token_policies     = ["${each.key}-sign"]
  secret_id_ttl      = 0
  secret_id_num_uses = 0
}

# orb-openbao-agent：只能为 OpenBao 自己签服务器证书。令牌 1 小时、最长 4 小时，Agent 过期后自动重登。
resource "vault_approle_auth_backend_role" "openbao_agent" {
  count              = var.enable_approle ? 1 : 0
  backend            = vault_auth_backend.approle[0].path
  role_name          = "openbao"
  token_ttl          = 3600
  token_max_ttl      = 14400
  token_policies     = ["openbao-issue"]
  secret_id_ttl      = 0
  secret_id_num_uses = 0
}

# 第二期：rag-engine 与 prometheus 的 OpenBao Agent，只能为自己签证书（pki/issue，私钥由 OpenBao 生成交给 Agent）。同 orb-openbao-agent：
# 令牌 1 小时、最长 4 小时，过期后 Agent 自动重登。
resource "vault_approle_auth_backend_role" "agent_workload" {
  for_each           = { for name, usage in local.agent_workloads : name => usage if var.enable_approle }
  backend            = vault_auth_backend.approle[0].path
  role_name          = each.key
  token_ttl          = 3600
  token_max_ttl      = 14400
  token_policies     = ["${each.key}-issue"]
  secret_id_ttl      = 0
  secret_id_num_uses = 0
}

# 第二期：本机开发工具，用私有目录里的 AppRole 凭据签自己的 CSR（脚本运行前先取一张新证书）；令牌同各服务，5 分钟。
resource "vault_approle_auth_backend_role" "tool" {
  for_each           = var.enable_approle ? toset(local.tools) : toset([])
  backend            = vault_auth_backend.approle[0].path
  role_name          = each.key
  token_ttl          = 300
  token_max_ttl      = 300
  token_policies     = ["${each.key}-sign"]
  secret_id_ttl      = 0
  secret_id_num_uses = 0
}

resource "vault_jwt_auth_backend" "oidc" {
  count                 = var.enable_oidc_admin ? 1 : 0
  path                  = "oidc"
  type                  = "oidc"
  description           = "Maintainers sign in with Keycloak (${local.trust_domain} realm)"
  oidc_discovery_url    = var.keycloak_issuer
  oidc_discovery_ca_pem = file(var.keycloak_ca_pem_file)
  oidc_client_id        = "github-openbao"
  oidc_client_secret    = var.oidc_client_secret
  default_role          = "admin"
  tune {
    listing_visibility = "unauth"
  }

  lifecycle {
    precondition {
      condition = alltrue([
        var.admin_ui_url != "",
        var.keycloak_issuer != "",
        var.keycloak_ca_pem_file != "",
        var.oidc_client_secret != "",
      ])
      error_message = "开着维护者登录（enable_oidc_admin）要给 admin_ui_url、keycloak_issuer、keycloak_ca_pem_file 与 oidc_client_secret。"
    }
  }
}

resource "vault_jwt_auth_backend_role" "admin" {
  count           = var.enable_oidc_admin ? 1 : 0
  backend         = vault_jwt_auth_backend.oidc[0].path
  role_name       = "admin"
  role_type       = "oidc"
  user_claim      = "preferred_username"
  groups_claim    = "groups"
  bound_audiences = ["github-openbao"]
  # 只有 openbao-admin 组的成员能登录（groups 是列表，含这个值即可）；域里其余账号（含业务用户）登录即被拒，
  # 不再能拿到 default 策略的令牌（补审）。
  bound_claims = {
    groups = "openbao-admin"
  }
  allowed_redirect_uris = [
    "${var.admin_ui_url}/ui/vault/auth/oidc/oidc/callback",
    "http://localhost:8250/oidc/callback",
  ]
  oidc_scopes    = ["openid", "profile"]
  token_ttl      = 3600
  token_max_ttl  = 28800
  token_policies = []
}

# Keycloak 组 openbao-admin 的成员登录后拿 admin 策略（组成员由维护者在 Keycloak 控制台管理）。
resource "vault_identity_group" "admins" {
  count    = var.enable_oidc_admin ? 1 : 0
  name     = "openbao-admins"
  type     = "external"
  policies = ["admin"]
}

resource "vault_identity_group_alias" "admins" {
  count          = var.enable_oidc_admin ? 1 : 0
  name           = "openbao-admin"
  mount_accessor = vault_jwt_auth_backend.oidc[0].accessor
  canonical_id   = vault_identity_group.admins[0].id
}
