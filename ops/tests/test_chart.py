"""fleet chart 的不变量：拿 helm template 的输出核对，不连集群。

本机没有 helm 时整组跳过；CI 的执行器自带 helm，那里另有 helm lint 与 kubeconform。
"""
import base64
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

OPS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(OPS / "scripts"))
from render_nacos import yaml_documents

HELM = shutil.which("helm")
CHART = OPS / "k8s" / "fleet"
NAMESPACE = "fleet-example"
DIGEST = "sha256:" + "0" * 64

# 两份占位参数：第一份只有必填项；第二份叠在它上面，把可选项全打开。
EXAMPLE = CHART / "ci" / "example-values.yaml"
OPTIONS = CHART / "ci" / "all-options-values.yaml"

# 各服务的容器端口。main 与服务自己的 server.port 一致；只有网关有独立管理端口，也只有它不用 Dubbo。
PORTS = {
    "gateway": {"main": 7100, "management": 17100},
    "user": {"main": 7500, "dubbo": 20880},
    "message": {"main": 7400, "dubbo": 20880},
    "report": {"main": 7600, "dubbo": 20880},
    "mcp": {"main": 7700, "dubbo": 20880},
    "ai": {"main": 7300, "dubbo": 20880},
    "ai-agent": {"main": 7310, "dubbo": 20880},
    "ai-memory": {"main": 7301, "dubbo": 20880},
    "rag": {"main": 7200, "dubbo": 20880},
}

# 有运行期私有值的服务，Secret 叫 fleet-<服务>。
WITH_SECRET = {"gateway", "user", "ai", "ai-agent", "rag"}

# 第二份占位参数里另起了灰度实例的服务。
WITH_CANARY = {"user", "message"}

# 可以把值直接写在清单里的变量；不在这里的只能引用 Secret。
PLAIN = {
    "APP_ENV", "GITHUB_NACOS_SERVER_ADDR", "GITHUB_NACOS_NAMESPACE", "GITHUB_NACOS_GROUP",
    "FLEET_SECURITY_IDENTITY_DIRECTORY", "FLEET_SECURITY_IDENTITY_BUNDLE_FILE", "FLEET_SECURITY_IDENTITY_BUNDLE_SHA256",
    "FLEET_SECURITY_IDENTITY_OPENBAO_BOOTSTRAP", "FLEET_SECURITY_IDENTITY_OPENBAO_KUBERNETES_MOUNT",
    "FLEET_SECURITY_IDENTITY_OPENBAO_KUBERNETES_TOKENFILE", "FLEET_SECURITY_IDENTITY_OPENBAO_URI",
    "FLEET_SECURITY_IDENTITY_OPENBAO_NAMESPACE", "MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED",
    "SPRING_APPLICATION_VERSION", "USE_SYSTEM_CA_CERTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
    "SPRING_AUTOCONFIGURE_EXCLUDE",
}

# 必填项逐个清空：键是报错里应当点名的路径，值是叠在占位参数上的一层。
REQUIRED = {
    "environment": {"environment": ""},
    "nacos.serverAddr": {"nacos": {"serverAddr": ""}},
    "nacos.existingSecret": {"nacos": {"existingSecret": ""}},
    "identity.trustBundle": {"identity": {"trustBundle": ""}},
    "identity.trustBundleSha256": {"identity": {"trustBundleSha256": ""}},
    "image.registry": {"image": {"registry": ""}},
    **{f"services.{name}.image": {"services": {name: {"image": {"digest": ""}}}} for name in PORTS},
}

# Pod Security 的 restricted 档允许的卷类型。
RESTRICTED_VOLUMES = {"configMap", "csi", "downwardAPI", "emptyDir", "ephemeral", "persistentVolumeClaim", "projected", "secret"}


def certificate(content):
    """占位证书：正文是 content 的 Base64，指纹就是 content 的 SHA-256。"""
    return f"-----BEGIN CERTIFICATE-----\n{base64.b64encode(content).decode()}\n-----END CERTIFICATE-----\n"


# 替换出来的，源码里不出现完整的私钥头，免得口令扫描误报。
PRIVATE_KEY = certificate(b"key").replace("CERTIFICATE", "PRIVATE KEY")


def template(*layers, kube_version="1.34.0", options=()):
    """跑 helm template。layers 从底到顶叠加：路径直接用，文本与字典写成临时文件；字典里的 None 表示删掉那个键。"""
    with tempfile.TemporaryDirectory() as directory:
        arguments = []
        for index, layer in enumerate(layers):
            if not isinstance(layer, Path):
                text = layer if isinstance(layer, str) else json.dumps(layer)
                layer = Path(directory) / f"{index}.yaml"
                layer.write_text(text, encoding="utf-8")
            arguments += ["--values", str(layer)]
        return subprocess.run([HELM, "template", "fleet", str(CHART), "--namespace", NAMESPACE,
                               "--kube-version", kube_version, *options, *arguments],
                              capture_output=True, encoding="utf-8")


def documents(*layers):
    """渲染出来的全部资源；渲染失败就带着 helm 的报错失败。"""
    result = template(*layers)
    if result.returncode:
        raise AssertionError("helm template 没有成功：\n" + result.stderr)
    return [document for document in yaml_documents(result.stdout) if document]


def named(stderr):
    """必填项校验点名的键，写法见 templates/_validate.tpl 的开头。"""
    return re.findall(r"(?m)^  - ([A-Za-z0-9.-]+)：", stderr)


def of_kind(resources, kind):
    return {resource["metadata"]["name"]: resource for resource in resources if resource["kind"] == kind}


def pods(resources):
    return {name: deployment["spec"]["template"]["spec"] for name, deployment in of_kind(resources, "Deployment").items()}


def container(pod):
    return pod["containers"][0]


def service_of(name):
    """Deployment 是哪个服务的。灰度实例叫 <服务>-canary，身份、端口、私有值都用那个服务的。"""
    return name.removesuffix("-canary")


def environment(pod):
    """环境变量表；来自 Secret 的记成 (Secret 名, 键)。"""
    variables = {}
    for entry in container(pod)["env"]:
        reference = entry.get("valueFrom", {}).get("secretKeyRef")
        variables[entry["name"]] = (reference["name"], reference["key"]) if reference else entry["value"]
    return variables


@unittest.skipUnless(HELM, "没有 helm，chart 的检查整组跳过；装上 Helm 4 再跑")
class FleetChartTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.minimal = documents(EXAMPLE)
        cls.full = documents(EXAMPLE, OPTIONS)
        cls.variants = {"只给必填项": cls.minimal, "可选项全开": cls.full}

    def every_pod(self):
        return [(variant, name, pod) for variant, resources in self.variants.items() for name, pod in pods(resources).items()]

    def refused(self, *layers, options=()):
        """叠上这几层以后必须渲染失败；返回报错。"""
        result = template(EXAMPLE, *layers, options=options)
        self.assertNotEqual(result.returncode, 0, "应当渲染失败，却成功了")
        return result.stderr

    def assert_mentions(self, key, stderr):
        """报错里有这个键名。按整词找，services 不算提到了 service。"""
        self.assertRegex(stderr, rf"(?<![\w-]){re.escape(key)}(?![\w-])")

    # ---- 要服务排除的自动配置

    def test_excluded_autoconfigurations_reach_every_pod_only_when_given(self):
        """没有 mybatis-mate 授权的环境要让服务排除它的自动配置。空着就不传：传空串会盖掉服务自己配置里的同名项。"""
        for name, pod in pods(self.minimal).items():
            with self.subTest(variant="只给必填项", service=name):
                self.assertNotIn("SPRING_AUTOCONFIGURE_EXCLUDE", environment(pod))
        for name, pod in pods(self.full).items():
            with self.subTest(variant="可选项全开", service=name):
                self.assertEqual(environment(pod)["SPRING_AUTOCONFIGURE_EXCLUDE"], "mybatis.mate.autoconfigure.MpmAutoConfiguration")

    def test_a_value_that_is_not_a_list_of_class_names_is_refused(self):
        for value in ("not a class", "mybatis.mate.autoconfigure.MpmAutoConfiguration,", "a.B, c.D"):
            with self.subTest(value=value):
                self.assert_mentions("autoconfigureExclude", self.refused({"autoconfigureExclude": value}))

    # ---- 有哪些资源

    def test_nine_deployments_and_accounts_but_one_service(self):
        """九个 Deployment、九个同名 ServiceAccount，只有网关有 Service；清单里不带 Secret，也没有别的种类。灰度实例只多出 Deployment。"""
        for variant, resources in self.variants.items():
            with self.subTest(variant=variant):
                kinds = {}
                for resource in resources:
                    kinds.setdefault(resource["kind"], []).append(resource["metadata"]["name"])
                minimal = resources is self.minimal
                config_maps = ["fleet-trust-bundle"] if minimal else ["fleet-extra-ca", "fleet-trust-bundle"]
                canaries = [] if minimal else [name + "-canary" for name in WITH_CANARY]
                self.assertEqual({kind: sorted(names) for kind, names in kinds.items()},
                                 {"Deployment": sorted([*PORTS, *canaries]), "ServiceAccount": sorted(PORTS), "Service": ["gateway"],
                                  "ConfigMap": config_maps})
                self.assertEqual({resource["metadata"]["namespace"] for resource in resources}, {NAMESPACE})

    def test_selectors_match_only_their_own_pods(self):
        """选择器各认各的 Pod；Service 只通到网关的主端口。README 与 NOTES 里的命令按 part-of 标签选，两处都要有。"""
        for variant, resources in self.variants.items():
            deployments = of_kind(resources, "Deployment")
            labels = {name: deployment["spec"]["template"]["metadata"]["labels"] for name, deployment in deployments.items()}
            service = of_kind(resources, "Service")["gateway"]["spec"]
            selectors = {name: deployment["spec"]["selector"]["matchLabels"] for name, deployment in deployments.items()}
            with self.subTest(variant=variant):
                for owner, selector in [("gateway", service["selector"]), *selectors.items()]:
                    self.assertEqual([name for name in labels if selector.items() <= labels[name].items()], [owner])
                self.assertEqual([port["targetPort"] for port in service["ports"]], ["main"])
                for name, deployment in deployments.items():
                    self.assertEqual(labels[name]["app.kubernetes.io/part-of"], "fleet")
                    self.assertEqual(deployment["metadata"]["labels"]["app.kubernetes.io/part-of"], "fleet")

    # ---- Pod 规格

    def test_pods_meet_the_restricted_standard(self):
        """https://kubernetes.io/docs/concepts/security/pod-security-standards/ 的 restricted 档，外加只读根文件系统。"""
        for variant, name, pod in self.every_pod():
            with self.subTest(variant=variant, service=name):
                self.assertEqual(pod["securityContext"], {"runAsNonRoot": True, "runAsUser": 10001, "runAsGroup": 10001,
                                                          "seccompProfile": {"type": "RuntimeDefault"}})
                self.assertEqual(container(pod)["securityContext"], {"allowPrivilegeEscalation": False,
                                                                     "readOnlyRootFilesystem": True,
                                                                     "capabilities": {"drop": ["ALL"]}})
                self.assertEqual(len(pod["containers"]), 1)
                for key in ("hostNetwork", "hostPID", "hostIPC", "initContainers", "ephemeralContainers"):
                    self.assertNotIn(key, pod)
                for port in container(pod)["ports"]:
                    self.assertNotIn("hostPort", port)
                for volume in pod["volumes"]:
                    self.assertLessEqual(volume.keys() - {"name"}, RESTRICTED_VOLUMES)

    def test_only_two_capped_memory_disks_are_writable(self):
        """能写的只有 /tmp 与 /identity，都是有上限的内存盘：私钥不落盘，写满了也只影响自己。"""
        for variant, name, pod in self.every_pod():
            with self.subTest(variant=variant, service=name):
                volumes = {volume["name"]: volume for volume in pod["volumes"]}
                writable = {mount["mountPath"]: volumes[mount["name"]]
                            for mount in container(pod)["volumeMounts"] if not mount.get("readOnly")}
                self.assertEqual(set(writable), {"/tmp", "/identity"})
                for volume in writable.values():
                    self.assertEqual(volume["emptyDir"]["medium"], "Memory")
                    self.assertRegex(volume["emptyDir"]["sizeLimit"], r"^[1-9][0-9]*(Ki|Mi|Gi)$")

    def test_identity_uses_a_short_lived_token_for_openbao(self):
        """默认令牌两处都不挂；身份令牌的受众是 openbao、600 秒。变量里的路径就是挂载出来的路径，信任包的键名也对得上。"""
        for variant, name, pod in self.every_pod():
            with self.subTest(variant=variant, service=name):
                account = of_kind(self.variants[variant], "ServiceAccount")[service_of(name)]
                self.assertIs(account["automountServiceAccountToken"], False)
                self.assertIs(pod["automountServiceAccountToken"], False)
                # OpenBao 按 ServiceAccount 的名字认服务，灰度实例也得是同一个。
                self.assertEqual(pod["serviceAccountName"], service_of(name))
                self.assertEqual([volume["projected"] for volume in pod["volumes"] if "projected" in volume],
                                 [{"sources": [{"serviceAccountToken": {
                                     "audience": "openbao", "expirationSeconds": 600, "path": "token"}}]}])
                mounts = {mount["name"]: mount["mountPath"] for mount in container(pod)["volumeMounts"]}
                variables = environment(pod)
                self.assertEqual(variables["FLEET_SECURITY_IDENTITY_OPENBAO_BOOTSTRAP"], "kubernetes")
                self.assertEqual(variables["FLEET_SECURITY_IDENTITY_OPENBAO_KUBERNETES_TOKENFILE"],
                                 mounts["openbao-token"] + "/token")
                self.assertEqual(variables["FLEET_SECURITY_IDENTITY_DIRECTORY"], mounts["identity"])
                bundle, = of_kind(self.variants[variant], "ConfigMap")["fleet-trust-bundle"]["data"]
                self.assertEqual(variables["FLEET_SECURITY_IDENTITY_BUNDLE_FILE"], mounts["trust-bundle"] + "/" + bundle)
                self.assertEqual(variables["FLEET_SECURITY_IDENTITY_BUNDLE_SHA256"], hashlib.sha256(b"abc").hexdigest())

    def test_probes_are_https(self):
        """三种探针都走 HTTPS。网关打独立管理端口；其余八个打主端口，ai-agent 也是，它没有独立管理端口。启动预算不少于五分钟。"""
        for variant, name, pod in self.every_pod():
            with self.subTest(variant=variant, service=name):
                spec = container(pod)
                self.assertEqual({port["name"]: port["containerPort"] for port in spec["ports"]}, PORTS[service_of(name)])
                target = "management" if name == "gateway" else "main"
                for probe, group in (("startupProbe", "liveness"), ("livenessProbe", "liveness"), ("readinessProbe", "readiness")):
                    self.assertEqual(spec[probe]["httpGet"],
                                     {"scheme": "HTTPS", "port": target, "path": "/actuator/health/" + group})
                self.assertGreaterEqual(spec["startupProbe"]["periodSeconds"] * spec["startupProbe"]["failureThreshold"], 300)
                self.assertEqual(environment(pod)["MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED"], "true")

    def test_shutdown_and_service_links(self):
        """宽限期 60 秒，比 Spring 的停机时限长；只有网关在停机前先等 10 秒；不把 Service 塞进环境变量。"""
        for variant, name, pod in self.every_pod():
            with self.subTest(variant=variant, service=name):
                self.assertIs(pod["enableServiceLinks"], False)
                self.assertEqual(pod["terminationGracePeriodSeconds"], 60)
                self.assertEqual(container(pod).get("lifecycle"),
                                 {"preStop": {"sleep": {"seconds": 10}}} if name == "gateway" else None)

    # ---- 环境变量

    def test_private_values_are_only_referenced(self):
        """能直接写值的变量是固定的一组，其余只能引用 Secret；没有重名，也没有空值。"""
        for variant, name, pod in self.every_pod():
            with self.subTest(variant=variant, service=name):
                entries = container(pod)["env"]
                self.assertEqual(len({entry["name"] for entry in entries}), len(entries))
                for entry in entries:
                    if "value" in entry:
                        self.assertIn(entry["name"], PLAIN)
                        self.assertTrue(entry["value"], entry["name"] + " 是空串")
                    else:
                        self.assertEqual(set(entry["valueFrom"]), {"secretKeyRef"})
                self.assertEqual(environment(pod)["GITHUB_NACOS_USERNAME"], ("fleet-nacos", "username"))
                self.assertEqual(environment(pod)["GITHUB_NACOS_PASSWORD"], ("fleet-nacos", "password"))
                service = service_of(name)
                self.assertEqual(container(pod).get("envFrom", []),
                                 [{"secretRef": {"name": "fleet-" + service}}] if service in WITH_SECRET else [])

    def test_blank_optional_values_are_left_out(self):
        """可选项空着就不出现：空地址、空命名空间不会报错，只会让客户端悄悄连到别处。命名空间缺省是环境名。"""
        variables = environment(pods(self.minimal)["user"])
        self.assertEqual(variables["GITHUB_NACOS_NAMESPACE"], "example")
        for name in ("GITHUB_NACOS_GROUP", "FLEET_SECURITY_IDENTITY_OPENBAO_URI", "FLEET_SECURITY_IDENTITY_OPENBAO_NAMESPACE"):
            self.assertNotIn(name, variables)
        self.assertNotIn("imagePullSecrets", pods(self.minimal)["user"])

        variables = environment(pods(self.full)["user"])
        self.assertEqual(variables["GITHUB_NACOS_NAMESPACE"], "example-namespace")
        self.assertEqual(variables["GITHUB_NACOS_GROUP"], "EXAMPLE_GROUP")
        self.assertEqual(variables["FLEET_SECURITY_IDENTITY_OPENBAO_URI"], "https://openbao.example.com:8200")
        self.assertEqual(variables["FLEET_SECURITY_IDENTITY_OPENBAO_NAMESPACE"], "example/fleet")
        self.assertEqual(pods(self.full)["user"]["imagePullSecrets"], [{"name": "registry-credentials"}])

    def test_fixed_jvm_options_win(self):
        """只读根文件系统要靠的几项接在可调部分后面，可调部分写了同名的也盖不过去；Dubbo 端口只给用 Dubbo 的八个。"""
        for name, pod in pods(self.minimal).items():
            with self.subTest(service=name):
                options = environment(pod)["JAVA_TOOL_OPTIONS"].split()
                for option in ("-XX:MaxRAMPercentage=50.0", "-Duser.home=/tmp", "-DJM.LOG.FILE.SIZE=2MB",
                               "-DJM.LOG.RETAIN.COUNT=1", "-Drocketmq.log.file.maxIndex=1"):
                    self.assertIn(option, options)
                self.assertEqual([option for option in options if "dubbo" in option],
                                 [] if name == "gateway" else ["-Ddubbo.protocol.port=20880"])
        tuned = documents(EXAMPLE, {"defaults": {"javaToolOptions": "-Xss512k -Duser.home=/root -Ddubbo.protocol.port=1"}})
        options = environment(pods(tuned)["user"])["JAVA_TOOL_OPTIONS"].split()
        self.assertEqual(options[0], "-Xss512k")
        # 重复的 -D 以最后一个为准，和 JVM 的读法一样。
        effective = dict(option.partition("=")[::2] for option in options)
        self.assertEqual(effective["-Duser.home"], "/tmp")
        self.assertEqual(effective["-Ddubbo.protocol.port"], "20880")

    def test_tracing_is_opt_in(self):
        """缺省不带 agent。打开时 agent 与隐私扩展成对，参数只进 JDK_JAVA_OPTIONS，认证头来自 Secret；网关另有成对的两项。"""
        gateway_only = {"-Dotel.instrumentation.reactor-netty-1.0.enabled=false", "-Dgateway.observability.client-span-enabled=true"}
        for name in PORTS:
            with self.subTest(service=name):
                variables = environment(pods(self.minimal)[name])
                self.assertNotIn("JDK_JAVA_OPTIONS", variables)
                self.assertNotIn("OTEL_EXPORTER_OTLP_HEADERS", variables)

                variables = environment(pods(self.full)[name])
                self.assertNotRegex(variables["JAVA_TOOL_OPTIONS"], "javaagent|otel")
                options = variables["JDK_JAVA_OPTIONS"].split()
                for option in ("-javaagent:/opt/otel/opentelemetry-javaagent.jar",
                               "-Dotel.javaagent.extensions=/opt/otel/fleet-privacy-extension.jar",
                               "-Dotel.service.name=" + name, "-Dotel.exporter.otlp.endpoint=https://otlp.example.com:4318",
                               "-Dotel.traces.exporter=otlp", "-Dotel.metrics.exporter=none", "-Dotel.logs.exporter=none"):
                    self.assertIn(option, options)
                self.assertEqual(gateway_only & set(options), gateway_only if name == "gateway" else set())
                self.assertEqual(variables["OTEL_EXPORTER_OTLP_HEADERS"], ("fleet-otel", "OTEL_EXPORTER_OTLP_HEADERS"))
        attributes = "-Dotel.resource.attributes="
        self.assertIn(attributes + "service.version=1.0.0,deployment.environment.name=example",
                      environment(pods(self.full)["gateway"])["JDK_JAVA_OPTIONS"].split())
        self.assertIn(attributes + "deployment.environment.name=example",
                      environment(pods(self.full)["user"])["JDK_JAVA_OPTIONS"].split())
        self.assertEqual(named(self.refused({"defaults": {"otel": {"enabled": True}}})), ["defaults.otel.endpoint"])

    # ---- 灰度实例

    def test_a_canary_differs_only_in_its_profile_and_version(self):
        """灰度实例靠 APP_ENV=prod,canary 换注册名与泳道；除了它与版本号，环境变量、资源、挂载都与正常实例相同。"""
        for name, pod in pods(self.full).items():
            with self.subTest(service=name):
                self.assertEqual(environment(pod)["APP_ENV"], "prod,canary" if name.endswith("-canary") else "prod")
        for name in WITH_CANARY:
            with self.subTest(service=name):
                stable, canary = pods(self.full)[name], pods(self.full)[name + "-canary"]
                mine, theirs = environment(canary), environment(stable)
                self.assertEqual({key for key in mine.keys() | theirs.keys() if mine.get(key) != theirs.get(key)},
                                 {"APP_ENV", "SPRING_APPLICATION_VERSION", "JDK_JAVA_OPTIONS"})
                self.assertEqual(mine["SPRING_APPLICATION_VERSION"], "1.1.0")
                options = mine["JDK_JAVA_OPTIONS"].split()
                self.assertIn("-Dotel.service.name=" + name, options)
                self.assertIn("-Dotel.resource.attributes=service.version=1.1.0,deployment.environment.name=example", options)
                for spec, own in ((canary, {"containers"}), (container(canary), {"name", "image", "env"})):
                    other = stable if spec is canary else container(stable)
                    self.assertEqual({key: value for key, value in spec.items() if key not in own},
                                     {key: value for key, value in other.items() if key not in own})

    def test_a_canary_has_its_own_image_and_replica_count(self):
        """正常实例钉着摘要、灰度只给了标签时，按灰度的标签拉，不能悄悄用回正常实例那一版；副本数也不跟着正常实例。"""
        images = {name: container(pod)["image"] for name, pod in pods(self.full).items()}
        self.assertEqual(images["user"], "registry.example.com/fleet/user@" + DIGEST)
        self.assertEqual(images["user-canary"], "registry.example.com/fleet/user:1.1.0")
        self.assertEqual(images["message-canary"], "registry.example.com/fleet/message@sha256:" + "1" * 64)
        replicas = {name: deployment["spec"]["replicas"] for name, deployment in of_kind(self.full, "Deployment").items()}
        self.assertEqual((replicas["message"], replicas["message-canary"], replicas["user-canary"]), (0, 2, 1))
        scaled = documents(EXAMPLE, {"defaults": {"replicas": 3},
                                     "services": {"user": {"replicas": 5, "canary": {"image": {"tag": "1.1.0"}}}}})
        self.assertEqual(of_kind(scaled, "Deployment")["user-canary"]["spec"]["replicas"], 1)

    def test_a_canary_without_an_image_and_a_gateway_canary_are_refused(self):
        """没写镜像就不知道灰度的是哪一版；网关按规则选路，自己没有灰度实例。"""
        self.assertEqual(named(self.refused({"services": {"user": {"canary": {"image": {"tag": ""}}}}})), ["services.user.canary.image"])
        self.assert_mentions("image", self.refused({"services": {"user": {"canary": {"replicas": 1}}}}))
        self.assert_mentions("canary", self.refused({"services": {"gateway": {"canary": {"image": {"tag": "1.1.0"}}}}}))

    # ---- 可调的参数

    def test_service_settings_override_defaults(self):
        """副本数写 0 不当成没给；资源逐项合并，而且不漏到排在后面的服务；JVM 参数与 /tmp 的大小整项替换。"""
        replicas = {name: deployment["spec"]["replicas"] for name, deployment in of_kind(self.full, "Deployment").items()}
        self.assertEqual({name: replicas[name] for name in PORTS}, {**dict.fromkeys(PORTS, 1), "gateway": 2, "message": 0})
        rag, user = pods(self.full)["rag"], pods(self.full)["user"]
        resources = container(rag)["resources"]
        self.assertEqual(str(resources["requests"]["cpu"]), "1")
        self.assertEqual(resources["requests"]["memory"], "768Mi")
        self.assertEqual(resources["limits"], {"memory": "3Gi"})
        self.assertEqual(container(user)["resources"],
                         {"requests": {"cpu": "100m", "memory": "768Mi"}, "limits": {"memory": "1536Mi"}})
        sizes = [{volume["name"]: volume["emptyDir"]["sizeLimit"] for volume in pod["volumes"] if "emptyDir" in volume}["tmp"]
                 for pod in (rag, user)]
        self.assertEqual(sizes, ["2Gi", "256Mi"])
        options = environment(rag)["JAVA_TOOL_OPTIONS"]
        self.assertIn("-XX:MaxRAMPercentage=25.0", options)
        self.assertNotIn("-XX:MaxRAMPercentage=50.0", options)

    def test_image_references(self):
        """给了摘要就按摘要拉，标签只用来标版本；只有标签时按标签。摘要写得不对就拒绝。"""
        for name, pod in pods(self.minimal).items():
            with self.subTest(service=name):
                self.assertEqual(container(pod)["image"], f"registry.example.com/fleet/{name}@{DIGEST}")
                self.assertNotIn("SPRING_APPLICATION_VERSION", environment(pod))
        for digest, reference in (("", ":1.0.0"), (DIGEST, "@" + DIGEST)):
            with self.subTest(digest=digest):
                layer = {"services": {"user": {"image": {"digest": digest, "tag": "1.0.0"}}}}
                pod = pods(documents(EXAMPLE, layer))["user"]
                self.assertEqual(container(pod)["image"], "registry.example.com/fleet/user" + reference)
                self.assertEqual(environment(pod)["SPRING_APPLICATION_VERSION"], "1.0.0")
        for digest in ("latest", "sha256:0", "0" * 64, "sha256:" + "A" * 64):
            with self.subTest(refused=digest):
                self.assert_mentions("digest", self.refused({"services": {"user": {"image": {"digest": digest}}}}))

    def test_extra_ca(self):
        """入口脚本只收 /certificates 下以 crt 结尾的文件，键名不能换；内容只在启动时读，所以摘要进注解，变了就换 Pod。"""
        for pod in pods(self.minimal).values():
            self.assertNotIn("USE_SYSTEM_CA_CERTS", environment(pod))
            self.assertNotIn("/certificates", [mount["mountPath"] for mount in container(pod)["volumeMounts"]])
        pem = certificate(b"one") + certificate(b"two")
        resources = documents(EXAMPLE, {"extraCa": {"pem": pem}})
        data = of_kind(resources, "ConfigMap")["fleet-extra-ca"]["data"]
        self.assertEqual({key: text.strip() for key, text in data.items()}, {"bootstrap-ca.crt": pem.strip()})
        for name, deployment in of_kind(resources, "Deployment").items():
            with self.subTest(service=name):
                pod, metadata = deployment["spec"]["template"]["spec"], deployment["spec"]["template"]["metadata"]
                self.assertEqual(environment(pod)["USE_SYSTEM_CA_CERTS"], "1")
                self.assertIn({"name": "extra-ca", "mountPath": "/certificates", "readOnly": True}, container(pod)["volumeMounts"])
                self.assertIn({"name": "extra-ca", "configMap": {"name": "fleet-extra-ca"}}, pod["volumes"])
                self.assertEqual(metadata["annotations"], {"checksum/extra-ca": hashlib.sha256(pem.encode()).hexdigest()})

    # ---- 该拒绝的

    def test_each_missing_required_value_is_named(self):
        """必填项逐个清空：渲染失败，而且只点名缺的那一个。"""
        for path, layer in REQUIRED.items():
            with self.subTest(missing=path):
                self.assertEqual(named(self.refused(layer)), [path])

    def test_missing_values_are_listed_at_once(self):
        """什么都不给时一次列全，不是补一个报一个。Nacos 的 Secret 名有缺省，不在里面。"""
        result = template()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(sorted(named(result.stderr)), sorted(REQUIRED.keys() - {"nacos.existingSecret"}))

    def test_certificates_are_checked(self):
        """信任包恰好一张，并且对得上指纹；两处都不收私钥。对不上时不打印算出来的指纹，免得照抄了事。"""
        root = certificate(b"abc")
        for title, path, layer in (
                ("指纹不符", "identity.trustBundleSha256", {"identity": {"trustBundleSha256": "0" * 64}}),
                ("不是证书", "identity.trustBundle", {"identity": {"trustBundle": "example"}}),
                ("两张", "identity.trustBundle", {"identity": {"trustBundle": root + certificate(b"def")}}),
                ("带私钥", "identity.trustBundle", {"identity": {"trustBundle": root + PRIVATE_KEY}}),
                ("额外 CA 不是证书", "extraCa.pem", {"extraCa": {"pem": "example"}}),
                ("额外 CA 带私钥", "extraCa.pem", {"extraCa": {"pem": root + PRIVATE_KEY}})):
            with self.subTest(title):
                stderr = self.refused(layer)
                self.assertEqual(named(stderr), [path])
                self.assertNotIn(hashlib.sha256(b"abc").hexdigest(), stderr)

    def test_unknown_keys_and_missing_services_are_refused(self):
        """写错的键不能悄悄不生效，口令没有地方可填，非网关的服务不能开 Service，九个服务一个都不能少。"""
        for key, layer in (
                ("enviroment", {"enviroment": "example"}),
                ("profile", {"profile": "prod"}),
                ("password", {"nacos": {"password": "example"}}),
                ("gatway", {"services": {"gatway": {"replicas": 1}}}),
                ("service", {"services": {"user": {"service": {"type": "NodePort", "port": 80}}}}),
                ("user", {"services": {"user": None}})):
            with self.subTest(key=key):
                self.assert_mentions(key, self.refused(layer))

    def test_kubernetes_before_1_34_is_refused(self):
        """preStop 的 sleep 到 1.34 才转正。"""
        result = template(EXAMPLE, kube_version="1.33.9")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("kubeVersion", result.stderr)

    # ---- 与仓库里别的文件的约定

    def test_matches_the_image_definition(self):
        """运行用户、agent 与隐私扩展的路径，同 ops/image/Dockerfile 一致。"""
        dockerfile = (OPS / "image" / "Dockerfile").read_text(encoding="utf-8")
        pod = pods(self.full)["user"]
        self.assertIn("\nUSER {runAsUser}:{runAsGroup}\n".format_map(pod["securityContext"]), dockerfile)
        options = environment(pod)["JDK_JAVA_OPTIONS"]
        for path in re.findall(r"(?:-javaagent:|-Dotel\.javaagent\.extensions=)(\S+)", options):
            directory, _, name = path.rpartition("/")
            self.assertIn(directory + "/", dockerfile)
            self.assertIn("/" + name, dockerfile)

    def test_gateway_management_port_matches_nacos(self):
        """网关的管理端口由 Nacos 配置定，chart 里的数字要跟着它。"""
        source = (OPS / "nacos" / "DEFAULT_GROUP" / "gateway-spring.yaml").read_text(encoding="utf-8")
        ports = [document["management"]["server"]["port"] for document in yaml_documents(source) if "management" in document]
        self.assertEqual(ports, [PORTS["gateway"]["management"]])

    def test_generated_values_fit(self):
        """provision_env.py service-env 生成的 values.yaml 加上镜像就能渲染；清单引用的 Secret 与键，它生成的 secrets.yaml 里都有。"""
        sys.path.insert(0, str(OPS / "compose" / "middleware"))
        from fleet_provision import SERVICES, k8s_service_files
        self.assertEqual(set(SERVICES), set(PORTS))
        files = k8s_service_files("example", {
            "GITHUB_NACOS_SERVER_ADDR": "nacos.example.com:8848", "GITHUB_NACOS_USERNAME": "example-app",
            "GITHUB_NACOS_PASSWORD": "example", "GITHUB_OPENBAO_URI": "https://openbao.example.com:8200",
        }, certificate(b"root"), certificate(b"bootstrap"))
        images = {"image": {"registry": "registry.example.com/fleet"},
                  "services": {name: {"image": {"digest": DIGEST}} for name in SERVICES}}
        generated = {secret["metadata"]["name"]: set(secret["stringData"]) for secret in yaml_documents(files["secrets.yaml"])}
        referenced = set()
        for name, pod in pods(documents(files["values.yaml"], images)).items():
            with self.subTest(service=name):
                for value in environment(pod).values():
                    if isinstance(value, tuple):
                        referenced.add(value[0])
                        self.assertIn(value[1], generated[value[0]])
                for source in container(pod).get("envFrom", []):
                    referenced.add(source["secretRef"]["name"])
        self.assertEqual(referenced, set(generated))


if __name__ == "__main__":
    unittest.main()
