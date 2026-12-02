# 认证方法（设计第一期第 2 节）：各服务凭当前证书经证书认证续期，证书缺失或过期时用 AppRole 取证；两种登录的令牌都只活 5 分钟，
# 只带本服务的签发策略。维护者经 Keycloak（OIDC）登录，按组 openbao-admin 拿 admin 策略。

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

resource "vault_auth_backend" "approle" {
  type        = "approle"
  path        = "approle"
  description = "First enrollment and re-enrollment after expiry; the agent and Terraform"
}

# dev 的 secret_id 长期有效（兼作证书过期后的取证，设计第四轮）；正式环境改为只能用一次。
resource "vault_approle_auth_backend_role" "service" {
  for_each           = toset(local.services)
  backend            = vault_auth_backend.approle.path
  role_name          = each.key
  token_ttl          = 300
  token_max_ttl      = 300
  token_policies     = ["${each.key}-sign"]
  secret_id_ttl      = 0
  secret_id_num_uses = 0
}

# orb-openbao-agent：只能为 OpenBao 自己签服务器证书。令牌 1 小时、最长 4 小时，Agent 过期后自动重登。
resource "vault_approle_auth_backend_role" "openbao_agent" {
  backend            = vault_auth_backend.approle.path
  role_name          = "openbao"
  token_ttl          = 3600
  token_max_ttl      = 14400
  token_policies     = ["openbao-issue"]
  secret_id_ttl      = 0
  secret_id_num_uses = 0
}

# Terraform 自己（照 Keycloak 的 terraform-admin）：root token 吊销后由 bao_terraform.py 用它登录。
resource "vault_approle_auth_backend_role" "terraform" {
  backend            = vault_auth_backend.approle.path
  role_name          = "terraform"
  token_ttl          = 1800
  token_max_ttl      = 3600
  token_policies     = ["terraform"]
  secret_id_ttl      = 0
  secret_id_num_uses = 0
}

resource "vault_jwt_auth_backend" "oidc" {
  path                  = "oidc"
  type                  = "oidc"
  description           = "Maintainers sign in with Keycloak (github-dev realm)"
  oidc_discovery_url    = var.keycloak_issuer
  oidc_discovery_ca_pem = file(var.keycloak_ca_pem_file)
  oidc_client_id        = "github-openbao"
  oidc_client_secret    = var.oidc_client_secret
  default_role          = "admin"
  tune {
    listing_visibility = "unauth"
  }
}

resource "vault_jwt_auth_backend_role" "admin" {
  backend         = vault_jwt_auth_backend.oidc.path
  role_name       = "admin"
  role_type       = "oidc"
  user_claim      = "preferred_username"
  groups_claim    = "groups"
  bound_audiences = ["github-openbao"]
  allowed_redirect_uris = [
    "https://${var.nas_host}:18210/ui/vault/auth/oidc/oidc/callback",
    "http://localhost:8250/oidc/callback",
  ]
  oidc_scopes    = ["openid", "profile"]
  token_ttl      = 3600
  token_max_ttl  = 28800
  token_policies = []
}

# Keycloak 组 openbao-admin 的成员登录后拿 admin 策略（组成员由维护者在 Keycloak 控制台管理）。
resource "vault_identity_group" "admins" {
  name     = "openbao-admins"
  type     = "external"
  policies = ["admin"]
}

resource "vault_identity_group_alias" "admins" {
  name           = "openbao-admin"
  mount_accessor = vault_jwt_auth_backend.oidc.accessor
  canonical_id   = vault_identity_group.admins.id
}
