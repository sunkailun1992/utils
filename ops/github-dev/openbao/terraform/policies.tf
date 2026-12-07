# 策略：每个服务只能签自己的角色；Agent 只能为 OpenBao 签服务器证书；维护者 admin（Terraform 也用维护者的管理登录运行）。

resource "vault_policy" "sign" {
  for_each = toset(local.services)
  name     = "${each.key}-sign"
  policy   = "path \"pki/sign/${each.key}\" { capabilities = [\"update\"] }"
}

resource "vault_policy" "openbao_issue" {
  name   = "openbao-issue"
  policy = "path \"pki/issue/openbao\" { capabilities = [\"update\"] }"
}

# 第二期：Agent 续签的工作负载只能为自己签发（pki/issue）；开发工具只能签自己的 CSR（pki/sign）。
resource "vault_policy" "agent_issue" {
  for_each = local.agent_workloads
  name     = "${each.key}-issue"
  policy   = "path \"pki/issue/${each.key}\" { capabilities = [\"update\"] }"
}

resource "vault_policy" "tool_sign" {
  for_each = toset(local.tools)
  name     = "${each.key}-sign"
  policy   = "path \"pki/sign/${each.key}\" { capabilities = [\"update\"] }"
}

# 第三期：user 以证书认证角色 user-tts 登录后，只能用事务令牌的钥签名、读它各版本的公钥；不能 rotate，不能碰别的钥。
resource "vault_policy" "user_tts" {
  name   = "user-tts"
  policy = <<-EOT
    path "transit/sign/${local.txn_signing_key}" {
      capabilities = ["update"]
    }
    path "transit/keys/${local.txn_signing_key}" {
      capabilities = ["read"]
    }
  EOT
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
