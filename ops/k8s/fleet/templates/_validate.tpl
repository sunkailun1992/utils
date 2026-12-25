{{/*
必填项与几条跨键的约定。每个资源模板的第一行都 include 它，先报的总是这份清单，不是某个模板半路取到空值的错。

不放进 values.schema.json：结构校验只说得出“哪个键的格式不对”，必填项要说清填什么，而且一次列全，免得补一个报一个。
每条的开头是 values 里的路径，后面用全角冒号隔开；ops/tests/test_chart.py 按这个写法取键名。

helm lint 把 fail 当成一条提示、不算失败，所以查缺项要用 helm template，不能只看 lint。
*/}}
{{- define "fleet.validate" -}}
{{- $values := .Values -}}
{{- $problems := list -}}

{{- if not $values.environment -}}
{{- $problems = append $problems "environment：环境名" -}}
{{- end -}}

{{- if not $values.profile -}}
{{- $problems = append $problems "profile：test 或 prod" -}}
{{- else if not (has $values.profile (list "test" "prod")) -}}
{{- $problems = append $problems (printf "profile：不接受 %s，只能是 test 或 prod（dev 是开发机形态，网关只监听 127.0.0.1，其余服务注册成灰度名字）" (quote $values.profile)) -}}
{{- end -}}

{{- if not $values.nacos.serverAddr -}}
{{- $problems = append $problems "nacos.serverAddr：Nacos 地址，主机:端口，要从 Pod 里连得上" -}}
{{- end -}}
{{- if not $values.nacos.existingSecret -}}
{{- $problems = append $problems "nacos.existingSecret：装着 Nacos 应用账号的 Secret（键 username、password）" -}}
{{- end -}}

{{- /* 信任包：恰好一张根证书，另一处给的指纹要对得上。它会进 ConfigMap，混进私钥就拒绝。 */ -}}
{{- $certificate := "-----BEGIN CERTIFICATE-----[^-]+-----END CERTIFICATE-----" -}}
{{- $bundle := $values.identity.trustBundle | default "" -}}
{{- $roots := regexFindAll $certificate $bundle -1 -}}
{{- if not $bundle -}}
{{- $problems = append $problems "identity.trustBundle：服务身份的根证书（PEM）" -}}
{{- else if contains "PRIVATE KEY" $bundle -}}
{{- $problems = append $problems "identity.trustBundle：里面有私钥，这一项会进 ConfigMap，只能放根证书" -}}
{{- else if ne (len $roots) 1 -}}
{{- $problems = append $problems (printf "identity.trustBundle：要恰好一张 PEM 证书（只放根，不放中间证书），现在是 %d 张" (len $roots)) -}}
{{- end -}}
{{- if not $values.identity.trustBundleSha256 -}}
{{- $problems = append $problems "identity.trustBundleSha256：根证书 DER 的 SHA-256（64 位小写十六进制）" -}}
{{- else if eq (len $roots) 1 -}}
{{- $der := regexReplaceAll "-----(BEGIN|END) CERTIFICATE-----|\\s" (first $roots) "" | b64dec -}}
{{- if ne (sha256sum $der) $values.identity.trustBundleSha256 -}}
{{- /* 不打印算出来的值：指纹要从另一条渠道取得，照抄这里的就等于没核对。 */ -}}
{{- $problems = append $problems "identity.trustBundleSha256：与 identity.trustBundle 里的证书对不上；它是证书 DER 的 SHA-256，不是 PEM 文件的摘要" -}}
{{- end -}}
{{- end -}}

{{- $extraCa := $values.extraCa.pem | default "" -}}
{{- if contains "PRIVATE KEY" $extraCa -}}
{{- $problems = append $problems "extraCa.pem：里面有私钥，这一项会进 ConfigMap，只能放 CA 证书" -}}
{{- else if and $extraCa (not (regexFindAll $certificate $extraCa -1)) -}}
{{- $problems = append $problems "extraCa.pem：里面没有 PEM 证书" -}}
{{- end -}}

{{- if not $values.image.registry -}}
{{- $problems = append $problems "image.registry：镜像仓库前缀，例如 registry.example.com/fleet" -}}
{{- end -}}
{{- range $name, $service := $values.services -}}
{{- if not (or $service.image.digest $service.image.tag) -}}
{{- $problems = append $problems (printf "services.%s.image：digest（sha256:…）与 tag 至少给一个" $name) -}}
{{- end -}}
{{- end -}}

{{- if and $values.defaults.otel.enabled (not $values.defaults.otel.endpoint) -}}
{{- $problems = append $problems "defaults.otel.endpoint：打开链路追踪时必填，OTLP/HTTP 的基地址" -}}
{{- end -}}

{{- if $problems -}}
{{- printf "fleet 的参数不全或对不上（冒号前是 values 里的路径，填法见 values.yaml 与 README.md）：\n  - %s" (join "\n  - " $problems) | fail -}}
{{- end -}}
{{- end -}}
