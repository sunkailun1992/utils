# openbao-agent 的配置：给 OpenBao 的监听证书续签。凭据由 ops/openbao/enroll_service.py --agent openbao 登记，说明见 README.identity.md。
# 连哪里、信哪个 CA、按什么名字核对证书取容器的环境变量 BAO_ADDR、BAO_CACERT、BAO_TLS_SERVER_NAME；主环境名与有效期取
# MW_HOME_ENV、LISTENER_TTL。它只写文件，OpenBao 那边由 serve.sh 看见变了就重读。
# 由 tls-init 放进数据根的 openbao/run/，理由见 serve.sh。

auto_auth {
  method "approle" {
    mount_path  = "auth/approle"
    # 登录不上就退出。缺省是自己一直重试：容器看着还是健康的，要到监听证书过期那天才会发现
    exit_on_err = true
    config = {
      role_id_file_path                   = "/openbao/agent/role_id"
      secret_id_file_path                 = "/openbao/agent/secret_id"
      remove_secret_id_file_after_reading = false
    }
  }
}

# 续签重试用尽也退出。两种都由编排的 restart: unless-stopped 反复拉起，bootstrap.py status 看得出来，原因在容器日志里
template_config {
  exit_on_retry_failure = true
}

# pkiCert 以目的文件为缓存：没到续签点就不重签，重启也接着用。证书、CA、私钥都要写进去，才能从缓存取回私钥。
# 监听读的是 server.pem（叶子在前、中间 CA 在后）与 server.key。
template {
  contents    = <<-EOT
    {{- $env := env "MW_HOME_ENV" -}}
    {{- $name := printf "common_name=openbao.%s.internal" $env -}}
    {{- $identity := printf "uri_sans=spiffe://%s/openbao" $env -}}
    {{- $ttl := printf "ttl=%s" (env "LISTENER_TTL") -}}
    {{- with pkiCert "pki/issue/openbao" $name $identity $ttl -}}
    {{ .Cert }}{{ .CA }}{{ .Key }}
    {{ .Cert | writeToFile "/openbao/tls/server.pem" "" "" "0644" }}
    {{ .CA | writeToFile "/openbao/tls/server.pem" "" "" "0644" "append" }}
    {{ .Key | writeToFile "/openbao/tls/server.key" "" "" "0600" }}
    {{- end -}}
  EOT
  destination = "/openbao/tls/agent-cache.pem"
  perms       = "0600"
}
