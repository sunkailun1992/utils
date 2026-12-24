# Prometheus 的客户端证书（服务身份第二期）：OpenBao Agent 以 prometheus 身份签发、续签，写进与 Prometheus 共用的 /etc/prometheus/certs。
# AppRole 登录（角色 prometheus，策略 prometheus-issue 只许 pki/issue/prometheus，私钥由 OpenBao 生成交给 Agent、不入库）；
# role_id 与 secret_id 由私有工具 bao_enroll.py 经响应包装在 NAS 的临时容器里写进 auth 目录（0600），不经过维护者本机。
# OpenBao 的地址由编排的 BAO_ADDR 给（Agent 的 vault.address 可由它覆盖）：与 orb-openbao 同网络时为 https://orb-openbao:8200。
# Prometheus 每次建连接时读证书文件、文件变了就用新的，不用重载；已建立的连接沿用握手时的证书。

vault {
  ca_cert         = "/openbao/ca/ca.pem"
  tls_server_name = "openbao.github-dev.internal"
}

auto_auth {
  method "approle" {
    mount_path = "auth/approle"
    config = {
      role_id_file_path                   = "/openbao/agent/auth/role_id"
      secret_id_file_path                 = "/openbao/agent/auth/secret_id"
      remove_secret_id_file_after_reading = false
    }
  }
}

# 续签重试用尽就退出，由编排的 restart: unless-stopped 拉起，失败留在容器日志里
template_config {
  exit_on_retry_failure = true
}

# pkiCert 以目的文件为缓存：证书没到续签点（约 90% 寿命）就不重签；证书、CA、私钥都写进缓存，重启后才能取回私钥（OpenBao 模板文档）。
# Prometheus 读 cert.pem（叶子在前、中间 CA 在后）、key.pem（0640，Prometheus 以附加组 1000 读）与 ca.pem（离线根，校验各服务与引擎）。
template {
  contents    = <<-EOT
    {{- with pkiCert "pki/issue/prometheus" "common_name=prometheus.github-dev.internal" "uri_sans=spiffe://github-dev/prometheus" "ttl=24h" -}}
    {{ .Cert }}{{ .CA }}{{ .Key }}
    {{ .Cert | writeToFile "/etc/prometheus/certs/cert.pem" "" "" "0644" }}
    {{ .CA | writeToFile "/etc/prometheus/certs/cert.pem" "" "" "0644" "append" }}
    {{ .Key | writeToFile "/etc/prometheus/certs/key.pem" "" "" "0640" }}
    {{ file "/openbao/ca/ca.pem" | writeToFile "/etc/prometheus/certs/ca.pem" "" "" "0644" }}
    {{- end -}}
  EOT
  destination = "/etc/prometheus/certs/agent-cache.pem"
  perms       = "0600"
}
