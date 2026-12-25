# 认证方式加了开关（count）之后的新地址：已有状态按这里改名，不删不建。新环境没有旧地址，这些块不起作用；要长期保留。

moved {
  from = vault_auth_backend.approle
  to   = vault_auth_backend.approle[0]
}

moved {
  from = vault_approle_auth_backend_role.openbao_agent
  to   = vault_approle_auth_backend_role.openbao_agent[0]
}

moved {
  from = vault_jwt_auth_backend.oidc
  to   = vault_jwt_auth_backend.oidc[0]
}

moved {
  from = vault_jwt_auth_backend_role.admin
  to   = vault_jwt_auth_backend_role.admin[0]
}

moved {
  from = vault_identity_group.admins
  to   = vault_identity_group.admins[0]
}

moved {
  from = vault_identity_group_alias.admins
  to   = vault_identity_group_alias.admins[0]
}
