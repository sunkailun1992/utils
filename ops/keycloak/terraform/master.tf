# master 域的正式管理入口：Terraform 用的 terraform-admin 服务账号与人工登录控制台的管理员（用户名与初始口令由变量给）。
# 首次 apply 用 Keycloak 引导用的临时客户端，之后 Terraform 改用 terraform-admin，临时客户端删除。
# manage_master 关着时这里的都不建，一直用引导管理客户端：用 ops/compose/middleware 建的环境是这样。
data "keycloak_realm" "master" {
  count = var.manage_master ? 1 : 0
  realm = "master"
}

data "keycloak_role" "master_admin" {
  count    = var.manage_master ? 1 : 0
  realm_id = data.keycloak_realm.master[0].id
  name     = "admin"
}

resource "keycloak_openid_client" "terraform_admin" {
  count                        = var.manage_master ? 1 : 0
  realm_id                     = data.keycloak_realm.master[0].id
  client_id                    = "terraform-admin"
  name                         = "Terraform 管理"
  access_type                  = "CONFIDENTIAL"
  standard_flow_enabled        = false
  implicit_flow_enabled        = false
  direct_access_grants_enabled = false
  service_accounts_enabled     = true
}

resource "keycloak_openid_client_service_account_realm_role" "terraform_admin" {
  count                   = var.manage_master ? 1 : 0
  realm_id                = data.keycloak_realm.master[0].id
  service_account_user_id = keycloak_openid_client.terraform_admin[0].service_account_user_id
  role                    = data.keycloak_role.master_admin[0].name
}

resource "keycloak_user" "admin" {
  count    = var.manage_master ? 1 : 0
  realm_id = data.keycloak_realm.master[0].id
  username = var.admin_username
  enabled  = true

  initial_password {
    value     = var.admin_user_password
    temporary = false
  }

  lifecycle {
    precondition {
      condition     = var.admin_username != "" && var.admin_user_password != ""
      error_message = "管 master 域（manage_master）要给 admin_username 与 admin_user_password。"
    }
  }
}

resource "keycloak_user_roles" "admin" {
  count      = var.manage_master ? 1 : 0
  realm_id   = data.keycloak_realm.master[0].id
  user_id    = keycloak_user.admin[0].id
  role_ids   = [data.keycloak_role.master_admin[0].id]
  exhaustive = false
}

# Keycloak 26.8 的管理接口只认带 kc-admin-api 作用域的令牌：引导客户端缺省带，新建的管理客户端要显式给（2026-11-21 实测：不带时 /admin/serverinfo 返回 401）。
resource "keycloak_client_scope_assignments" "terraform_admin" {
  count           = var.manage_master ? 1 : 0
  realm_id        = data.keycloak_realm.master[0].id
  client_id       = keycloak_openid_client.terraform_admin[0].id
  default_scopes  = ["basic", "acr", "profile", "email", "roles", "web-origins", "service_account", "kc-admin-api"]
  optional_scopes = []
}
