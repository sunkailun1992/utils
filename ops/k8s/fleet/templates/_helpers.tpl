{{/*
这里的模板都收一个字典：root 是渲染时的顶层对象，name 是服务名；要读服务参数的另带 service（services.<服务> 那一段）。
Deployment 另带 workload，就是它自己的名字：正常实例与服务同名，灰度实例是 <服务>-canary。
*/}}

{{/*
选择器标签。Deployment 的 selector 建好后不能改，所以只放不随版本变的两个。
灰度实例用自己的名字，两个 Deployment 才不会互相认走对方的 Pod。
*/}}
{{- define "fleet.selectorLabels" -}}
app.kubernetes.io/name: {{ .workload | default .name }}
app.kubernetes.io/instance: {{ .root.Release.Name | quote }}
{{- end -}}

{{/* 资源标签。各服务各有各的版本，不设 app.kubernetes.io/version。 */}}
{{- define "fleet.labels" -}}
{{ include "fleet.selectorLabels" . }}
app.kubernetes.io/part-of: fleet
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version | replace "+" "_" }}
{{- end -}}

{{/* 镜像引用：给了摘要就按摘要，否则按标签。 */}}
{{- define "fleet.image" -}}
{{- $image := .service.image -}}
{{- $name := printf "%s/%s" .root.Values.image.registry $image.repository -}}
{{- if $image.digest -}}
{{- printf "%s@%s" $name $image.digest -}}
{{- else -}}
{{- printf "%s:%s" $name $image.tag -}}
{{- end -}}
{{- end -}}

{{/*
JAVA_TOOL_OPTIONS 的整串。

前半段可调（services.<服务>.javaToolOptions，没有就用 defaults.javaToolOptions）；后半段由只读根文件系统、内存盘与固定端口决定，
接在后面：重复的 -D 以最后一个为准，前半段写了同名的也盖不过去。

- user.home 指到 /tmp：容器里没有 10001 这个用户的条目，根文件系统又是只读，Nacos、Dubbo、RocketMQ 客户端的缓存与日志都要落在能写的地方。
- 三项日志上限：那些日志写在内存盘上，按客户端的缺省值（Nacos 四个文件各 10MB 留 7 份、RocketMQ 单个 64MB 留 10 份）会把 /tmp 写满。
- dubbo.protocol.port：盖过 Nacos 里 dubbo.yaml 的 -1（自动分配），端口固定下来才能写网络策略。
*/}}
{{- define "fleet.javaToolOptions" -}}
{{- $options := list (dig "javaToolOptions" "" .service | default .root.Values.defaults.javaToolOptions | trim) -}}
{{- $options = concat $options (list "-Duser.home=/tmp" "-DJM.LOG.FILE.SIZE=2MB" "-DJM.LOG.RETAIN.COUNT=1" "-Drocketmq.log.file.maxIndex=1") -}}
{{- $dubboPort := int .service.ports.dubbo -}}
{{- if gt $dubboPort 0 -}}
{{- $options = append $options (printf "-Ddubbo.protocol.port=%d" $dubboPort) -}}
{{- end -}}
{{- $options | compact | join " " -}}
{{- end -}}

{{/*
JDK_JAVA_OPTIONS 的整串，打开链路追踪时才有。不并进 JAVA_TOOL_OPTIONS：那个变量对 JDK 的每个工具都生效，
入口脚本并入额外 CA 时要跑好几次 keytool，每次都会把 agent 加载一遍；JDK_JAVA_OPTIONS 只有 java 命令读。

- 两个文件是镜像里的固定名字（ops/image/Dockerfile），换 agent 版本不用改这里。必须成对挂：没有隐私扩展就不能往外报。
- 其余取值与 kellen-workspace 的托管启动入口一致，只有采样器不写：用 agent 的缺省（跟随上游，根一律采）。
- 收集端的认证头不在这里：java 会把这个变量的内容原样打到标准错误，认证头走 Secret 给的 OTEL_EXPORTER_OTLP_HEADERS。
*/}}
{{- define "fleet.otelOptions" -}}
{{- $resource := printf "deployment.environment.name=%s" .root.Values.environment -}}
{{- if .service.image.tag -}}
{{- $resource = printf "service.version=%s,%s" .service.image.tag $resource -}}
{{- end -}}
{{- $options := list "-javaagent:/opt/otel/opentelemetry-javaagent.jar" -}}
{{- $options = append $options "-Dotel.javaagent.extensions=/opt/otel/fleet-privacy-extension.jar" -}}
{{- $options = append $options (printf "-Dotel.service.name=%s" .name) -}}
{{- $options = append $options (printf "-Dotel.resource.attributes=%s" $resource) -}}
{{- $options = append $options "-Dotel.exporter.otlp.protocol=http/protobuf" -}}
{{- $options = append $options (printf "-Dotel.exporter.otlp.endpoint=%s" .root.Values.defaults.otel.endpoint) -}}
{{- $options = append $options "-Dotel.exporter.otlp.timeout=1000" -}}
{{- $options = append $options "-Dotel.traces.exporter=otlp" -}}
{{- $options = append $options "-Dotel.metrics.exporter=none" -}}
{{- $options = append $options "-Dotel.logs.exporter=none" -}}
{{- $options = append $options "-Dotel.propagators=tracecontext" -}}
{{- $options = append $options "-Dotel.span.event.count.limit=0" -}}
{{- $options = append $options "-Dotel.bsp.max.queue.size=256" -}}
{{- $options = append $options "-Dotel.bsp.max.export.batch.size=32" -}}
{{- $options = append $options "-Dfleet.observability.enabled=true" -}}
{{- /* 网关这两项必须成对：agent 自带的客户端采集在流式响应取消时会丢 span，关掉它、换成网关自己的。 */ -}}
{{- if eq .name "gateway" -}}
{{- $options = append $options "-Dotel.instrumentation.reactor-netty-1.0.enabled=false" -}}
{{- $options = append $options "-Dgateway.observability.client-span-enabled=true" -}}
{{- end -}}
{{- $options | join " " -}}
{{- end -}}

{{/* 探针请求。group 是 liveness 或 readiness，port 是容器端口名。kubelet 用 HTTPS 探测时不校验服务端证书，也带不了客户端证书。 */}}
{{- define "fleet.probe" -}}
httpGet:
  scheme: HTTPS
  port: {{ .port }}
  path: /actuator/health/{{ .group }}
{{- end -}}
