# 资源名去掉环境名与人名、master 域加了开关（count）之后的新地址：已有状态按这里改名，不删不建。
# 新环境没有旧地址，这些块不起作用；要长期保留。

moved {
  from = keycloak_realm.github_dev
  to   = keycloak_realm.this
}

moved {
  from = keycloak_realm_user_profile.github_dev
  to   = keycloak_realm_user_profile.this
}

moved {
  from = keycloak_openid_client.terraform_admin
  to   = keycloak_openid_client.terraform_admin[0]
}

moved {
  from = keycloak_openid_client_service_account_realm_role.terraform_admin
  to   = keycloak_openid_client_service_account_realm_role.terraform_admin[0]
}

moved {
  from = keycloak_client_scope_assignments.terraform_admin
  to   = keycloak_client_scope_assignments.terraform_admin[0]
}

moved {
  from = keycloak_user.kellen_admin
  to   = keycloak_user.admin[0]
}

moved {
  from = keycloak_user_roles.kellen_admin
  to   = keycloak_user_roles.admin[0]
}
