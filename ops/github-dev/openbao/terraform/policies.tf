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

resource "vault_policy" "admin" {
  name   = "admin"
  policy = <<-EOT
    # 维护者经 Keycloak 登录后的管理权限（root token 在部署第 5 步吊销；令牌最长 8 小时、全部进审计）。
    path "*" {
      capabilities = ["create", "read", "update", "patch", "delete", "list", "sudo"]
    }
  EOT
}
