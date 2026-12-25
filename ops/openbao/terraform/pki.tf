# PKI：pki 挂载与 openbao 角色在初始化时就建好（中间 CA 由离线根签名后导入；整套编排里由 openbao-init 建），这里用 import 接管，
# 不重建。两样都还没有、要由 Terraform 新建时关掉 adopt_bootstrap_pki。

import {
  for_each = var.adopt_bootstrap_pki ? toset(["pki"]) : toset([])
  to       = vault_mount.pki
  id       = each.value
}

resource "vault_mount" "pki" {
  path                  = "pki"
  type                  = "pki"
  description           = "${local.trust_domain} workload identities (intermediate CA signed by the offline root)"
  max_lease_ttl_seconds = 157680000

  # 中间 CA 私钥只在这个挂载里，重建就要从离线根重新签发中间 CA；改动会触发重建时让 plan 直接报错
  lifecycle {
    prevent_destroy = true
  }
}

# 自动清理：过期证书在安全余量 72 小时后从存储里清掉（各服务证书 24 小时、入库保存）。
resource "vault_pki_secret_backend_config_auto_tidy" "pki" {
  backend            = vault_mount.pki.path
  enabled            = true
  tidy_cert_store    = true
  tidy_revoked_certs = true
  interval_duration  = "12h"
  safety_buffer      = "72h"
}

# 各服务的签发角色（设计第一期第 2 节）：URI SAN 只允许本服务身份；CN 与 DNS SAN 只允许服务名与 <服务名>.<信任域>.internal；
# EC P-256；24 小时；服务端与客户端用途都开；证书入库。与 utils 的 OpenBaoContainerIT 验证过的参数一致。
resource "vault_pki_secret_backend_role" "service" {
  for_each              = toset(local.services)
  backend               = vault_mount.pki.path
  name                  = each.key
  issuer_ref            = "default"
  allowed_uri_sans      = ["spiffe://${local.trust_domain}/${each.key}"]
  allowed_domains       = [each.key, "${each.key}.${local.trust_domain}.internal"]
  allow_bare_domains    = true
  allow_subdomains      = false
  allow_glob_domains    = false
  allow_any_name        = false
  allow_localhost       = false
  allow_ip_sans         = false
  enforce_hostnames     = true
  key_type              = "ec"
  key_bits              = 256
  ttl                   = "86400"
  max_ttl               = "86400"
  server_flag           = true
  client_flag           = true
  code_signing_flag     = false
  email_protection_flag = false
  no_store              = false
  require_cn            = true
  use_csr_common_name   = true
  use_csr_sans          = true
}

# 第二期：Agent 续签的工作负载（rag-engine、prometheus）与本机开发工具（dev-tools）的签发角色。同服务角色：URI SAN 只允许本身份，
# CN 与 DNS SAN 只允许名字与 <名字>.<信任域>.internal，不许 IP SAN，EC P-256，24 小时，证书入库；用途按工作负载收窄。
resource "vault_pki_secret_backend_role" "agent_workload" {
  for_each              = local.agent_workloads
  backend               = vault_mount.pki.path
  name                  = each.key
  issuer_ref            = "default"
  allowed_uri_sans      = ["spiffe://${local.trust_domain}/${each.key}"]
  allowed_domains       = [each.key, "${each.key}.${local.trust_domain}.internal"]
  allow_bare_domains    = true
  allow_subdomains      = false
  allow_glob_domains    = false
  allow_any_name        = false
  allow_localhost       = false
  allow_ip_sans         = false
  enforce_hostnames     = true
  key_type              = "ec"
  key_bits              = 256
  ttl                   = "86400"
  max_ttl               = "86400"
  server_flag           = each.value.server
  client_flag           = each.value.client
  code_signing_flag     = false
  email_protection_flag = false
  no_store              = false
  require_cn            = true
  use_csr_common_name   = true
  use_csr_sans          = true
}

resource "vault_pki_secret_backend_role" "tool" {
  for_each              = toset(local.tools)
  backend               = vault_mount.pki.path
  name                  = each.key
  issuer_ref            = "default"
  allowed_uri_sans      = ["spiffe://${local.trust_domain}/${each.key}"]
  allowed_domains       = [each.key, "${each.key}.${local.trust_domain}.internal"]
  allow_bare_domains    = true
  allow_subdomains      = false
  allow_glob_domains    = false
  allow_any_name        = false
  allow_localhost       = false
  allow_ip_sans         = false
  enforce_hostnames     = true
  key_type              = "ec"
  key_bits              = 256
  ttl                   = "86400"
  max_ttl               = "86400"
  server_flag           = false
  client_flag           = true
  code_signing_flag     = false
  email_protection_flag = false
  no_store              = false
  require_cn            = true
  use_csr_common_name   = true
  use_csr_sans          = true
}

# OpenBao 自己的服务器证书角色（开发环境由 orb-openbao-agent 续签，整套编排里由 openbao-init 续签）：身份 spiffe://<信任域>/openbao，
# DNS 名 openbao.<信任域>.internal，30 天；只当服务器证书用、不带 IP SAN：各服务按信任包与这个身份核对 OpenBao，工具按服务器名；
# 开发环境里维护者的浏览器走 18210 的 mkcert 证书。
# openbao-init 首次初始化时按同样的参数建它（ops/compose/middleware/init/openbao/init.sh），改一处要改两处，有用例核对。
# 开发环境先前因 IP SAN 用通用接口管理同一个角色；removed 只把它从状态里移走（不删），再按角色资源接管。
removed {
  from = vault_generic_endpoint.openbao_role
  lifecycle {
    destroy = false
  }
}

import {
  for_each = var.adopt_bootstrap_pki ? toset(["pki/roles/openbao"]) : toset([])
  to       = vault_pki_secret_backend_role.openbao
  id       = each.value
}

resource "vault_pki_secret_backend_role" "openbao" {
  backend               = vault_mount.pki.path
  name                  = "openbao"
  issuer_ref            = "default"
  allowed_uri_sans      = ["spiffe://${local.trust_domain}/openbao"]
  allowed_domains       = ["openbao", "openbao.${local.trust_domain}.internal"]
  allow_bare_domains    = true
  allow_subdomains      = false
  allow_glob_domains    = false
  allow_any_name        = false
  allow_localhost       = false
  allow_ip_sans         = false
  enforce_hostnames     = true
  key_type              = "ec"
  key_bits              = 256
  ttl                   = "2592000"
  max_ttl               = "2592000"
  server_flag           = true
  client_flag           = false
  code_signing_flag     = false
  email_protection_flag = false
  no_store              = false
  require_cn            = true
  use_csr_common_name   = false
  use_csr_sans          = false
}
