# prometheus-agent 的配置：给 Prometheus 签客户端证书并续签，服务的管理端点凭它认得是谁在抓。
# 凭据由 ops/openbao/enroll_service.py --agent prometheus 登记，说明见 README.identity.md。连哪里、信哪个 CA、按什么名字核对证书取
# 容器的环境变量 BAO_ADDR、BAO_CACERT、BAO_TLS_SERVER_NAME，环境名取 MW_HOME_ENV。登录不上、续不了都退出，理由见 ../openbao/agent.hcl。

auto_auth {
  method "approle" {
    mount_path  = "auth/approle"
    exit_on_err = true
    config = {
      role_id_file_path                   = "/openbao/agent/role_id"
      secret_id_file_path                 = "/openbao/agent/secret_id"
      remove_secret_id_file_after_reading = false
    }
  }
}

template_config {
  exit_on_retry_failure = true
}

# pkiCert 以目的文件为缓存：没到续签点就不重签，重启也接着用。证书、CA、私钥都要写进去，才能从缓存取回私钥。
# Prometheus 每次建连接都重读这三个文件：cert.pem 是叶子在前、中间 CA 在后；ca.pem 拿来核对各服务的证书；
# 私钥是 0640，Prometheus 与这里同一个主组，靠组读到。
template {
  contents    = <<-EOT
    {{- $env := env "MW_HOME_ENV" -}}
    {{- $name := printf "common_name=prometheus.%s.internal" $env -}}
    {{- $identity := printf "uri_sans=spiffe://%s/prometheus" $env -}}
    {{- with pkiCert "pki/issue/prometheus" $name $identity "ttl=24h" -}}
    {{ .Cert }}{{ .CA }}{{ .Key }}
    {{ .Cert | writeToFile "/etc/prometheus/certs/cert.pem" "" "" "0644" }}
    {{ .CA | writeToFile "/etc/prometheus/certs/cert.pem" "" "" "0644" "append" }}
    {{ .Key | writeToFile "/etc/prometheus/certs/key.pem" "" "" "0640" }}
    {{ file "/public/trust-bundle.pem" | writeToFile "/etc/prometheus/certs/ca.pem" "" "" "0644" }}
    {{- end -}}
  EOT
  destination = "/etc/prometheus/certs/agent-cache.pem"
  perms       = "0600"
}
