# 策略：每个服务只能签自己的角色；Agent 只能为 OpenBao 签服务器证书；维护者 admin；Terraform 只管它负责的范围、不能取 secret_id。

resource "vault_policy" "sign" {
  for_each = toset(local.services)
  name     = "${each.key}-sign"
  policy   = "path \"pki/sign/${each.key}\" { capabilities = [\"update\"] }"
}

resource "vault_policy" "openbao_issue" {
  name   = "openbao-issue"
  policy = "path \"pki/issue/openbao\" { capabilities = [\"update\"] }"
}

resource "vault_policy" "admin" {
  name   = "admin"
  policy = <<-EOT
    # 维护者经 Keycloak 登录后的管理权限（root token 在部署第 5 步吊销；令牌最长 8 小时、全部进审计）。
    path "*" {
      capabilities = ["create", "read", "update", "patch", "delete", "list", "sudo"]
    }
  EOT
}

resource "vault_policy" "terraform" {
  name   = "terraform"
  policy = <<-EOT
    # Terraform 管的范围：挂载与认证方法、策略、身份组、PKI 配置与角色、各认证方法下的角色。
    path "sys/mounts" { capabilities = ["read"] }
    path "sys/mounts/*" { capabilities = ["create", "read", "update", "delete", "sudo"] }
    path "sys/auth" { capabilities = ["read"] }
    path "sys/auth/*" { capabilities = ["create", "read", "update", "delete", "sudo"] }
    path "sys/policies/acl" { capabilities = ["list"] }
    path "sys/policies/acl/*" { capabilities = ["create", "read", "update", "delete", "list"] }
    path "pki/*" { capabilities = ["create", "read", "update", "delete", "list"] }
    path "auth/*" { capabilities = ["create", "read", "update", "delete", "list"] }
    path "identity/*" { capabilities = ["create", "read", "update", "delete", "list"] }
    # 不能替任何服务取 secret_id 或伪造登录凭据
    path "auth/approle/role/+/secret-id" { capabilities = ["deny"] }
    path "auth/approle/role/+/secret-id/*" { capabilities = ["deny"] }
    path "auth/approle/role/+/custom-secret-id" { capabilities = ["deny"] }
  EOT
}
