# Kubernetes 认证（缺省不建）：集群里的服务用自己 ServiceAccount 的投射令牌首次取证，之后照旧凭当前证书续期。
# 角色名、ServiceAccount 名与服务名相同，只认一个命名空间，受众固定 openbao；登录令牌同 AppRole：5 分钟、只带本服务的签发策略。
# OpenBao 在集群外：API 的地址与 CA、能调 TokenReview 的令牌都要显式给，那个令牌的 ServiceAccount 要绑 system:auth-delegator。

resource "vault_auth_backend" "kubernetes" {
  count       = var.enable_kubernetes_auth ? 1 : 0
  type        = "kubernetes"
  path        = "kubernetes"
  description = "First enrollment for workloads running in Kubernetes (projected service account tokens)"
}

resource "vault_kubernetes_auth_backend_config" "kubernetes" {
  count              = var.enable_kubernetes_auth ? 1 : 0
  backend            = vault_auth_backend.kubernetes[0].path
  kubernetes_host    = var.kubernetes_host
  kubernetes_ca_cert = file(var.kubernetes_ca_pem_file)
  token_reviewer_jwt = var.kubernetes_token_reviewer_jwt
  # 不在集群里跑，没有本地的 CA 与令牌可读
  disable_local_ca_jwt = true
  # provider 新建时总会送这一项，不写就送 false，OpenBao 会按固定的签发方核对、拒掉投射令牌；令牌真伪由 TokenReview 核对
  disable_iss_validation = true

  lifecycle {
    precondition {
      condition = alltrue([
        startswith(var.kubernetes_host, "https://"),
        var.kubernetes_ca_pem_file != "",
        var.kubernetes_token_reviewer_jwt != "",
        var.kubernetes_namespace != "",
      ])
      error_message = "开启 Kubernetes 认证要给 kubernetes_host（https:// 开头）、kubernetes_ca_pem_file、kubernetes_token_reviewer_jwt 与 kubernetes_namespace。"
    }
  }
}

resource "vault_kubernetes_auth_backend_role" "service" {
  for_each                         = var.enable_kubernetes_auth ? toset(local.services) : toset([])
  backend                          = vault_auth_backend.kubernetes[0].path
  role_name                        = each.key
  bound_service_account_names      = [each.key]
  bound_service_account_namespaces = [var.kubernetes_namespace]
  audience                         = "openbao"
  token_ttl                        = 300
  token_max_ttl                    = 300
  token_policies                   = ["${each.key}-sign"]
}
