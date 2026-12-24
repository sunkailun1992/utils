# orb-openbao-agent：为 OpenBao 自己续签 18200 的服务器证书（个人 GitHub 服务身份第一期，部署第 6 步）。
# AppRole 登录（角色 openbao，策略 openbao-issue 只许 pki/issue/openbao）；role_id 与 secret_id 由管理令牌在 NAS 上的临时容器里
# 生成、直接写进 auth 目录（0600），不经过本机。与 orb-openbao 共用进程命名空间，续好后给 PID 1 发 SIGHUP 让 OpenBao 重读证书。

vault {
  address         = "https://orb-openbao:8200"
  ca_cert         = "/openbao/tls/ca.pem"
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

# pkiCert 以目的文件为缓存：证书没到续签点就不重签；证书、CA、私钥都要写进去，重启后才能从缓存取回私钥（OpenBao 模板文档）。
# 18200 的监听读 server.pem（叶子在前、中间 CA 在后）与 server.key。
template {
  contents    = <<-EOT
    {{- with pkiCert "pki/issue/openbao" "common_name=openbao.github-dev.internal" "uri_sans=spiffe://github-dev/openbao" "ttl=720h" -}}
    {{ .Cert }}{{ .CA }}{{ .Key }}
    {{ .Cert | writeToFile "/openbao/tls/server.pem" "" "" "0644" }}
    {{ .CA | writeToFile "/openbao/tls/server.pem" "" "" "0644" "append" }}
    {{ .Key | writeToFile "/openbao/tls/server.key" "" "" "0600" }}
    {{- end -}}
  EOT
  destination = "/openbao/tls/agent-cache.pem"
  perms       = "0600"
  exec {
    command = ["/bin/kill", "-HUP", "1"]
    timeout = "10s"
  }
}
