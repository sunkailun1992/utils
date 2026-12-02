output "approle_role_ids" {
  description = "各服务、Agent 与 Terraform 的 AppRole role_id（身份标识；secret_id 由登记流程另行生成，不进状态）"
  sensitive   = true
  value = merge(
    { for name, role in vault_approle_auth_backend_role.service : name => role.role_id },
    {
      openbao   = vault_approle_auth_backend_role.openbao_agent.role_id
      terraform = vault_approle_auth_backend_role.terraform.role_id
    },
  )
}
