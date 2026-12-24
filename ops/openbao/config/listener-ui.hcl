# 维护者浏览器用的网页界面监听（宿主 18210）。证书由维护者本机的 mkcert 签（与 Keycloak 相同），只带 NAS 地址与
# openbao.github-dev.internal、不带 SPIFFE 身份：18200 的证书带 spiffe://github-dev/openbao，中间 CA 的名字约束里有 URI，
# Chrome 的校验器（BoringSSL pki/name_constraints.cc）不支持 URI 名字约束，遇到带 URI SAN 的叶子证书就整张拒绝。
# 各服务与工具只连 18200。这张证书不归 orb-openbao-agent 管，到期前（mkcert 证书约 2 年 3 个月）按 README 重签后 SIGHUP。
listener "tcp" {
  address                  = "0.0.0.0:8210"
  tls_cert_file            = "/openbao/tls-ui/ui.pem"
  tls_key_file             = "/openbao/tls-ui/ui.key"
  tls_min_version          = "tls12"
  tls_disable_client_certs = true
}
