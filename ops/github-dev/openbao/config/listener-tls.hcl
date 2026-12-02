# 对外 TLS 监听（第 4 步起）：服务器证书由 OpenBao Agent 用 pki/issue/openbao 续签（30 天），写到 /openbao/tls，
# 续好后对 bao 进程 kill -HUP 重读证书。不在 TLS 层校验客户端证书：证书认证方法自己按信任的根校验；AppRole 首登不带客户端证书。
listener "tcp" {
  address         = "0.0.0.0:8200"
  tls_cert_file   = "/openbao/tls/server.pem"
  tls_key_file    = "/openbao/tls/server.key"
  tls_min_version = "tls12"
}
