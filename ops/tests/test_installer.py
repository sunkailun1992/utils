"""安装镜像的检查：ops/installer/ 的 Dockerfile、构建上下文的忽略清单、入口程序。镜像本身在流水线里真的装一遍来验证。

不需要 Docker，不联网。
"""
import contextlib
import io
import json
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

OPS = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(OPS / "installer"), str(OPS / "scripts")]
import entrypoint
from render_nacos import yaml_json

INSTALLER = OPS / "installer"
WORKFLOW = OPS.parent / ".github" / "workflows" / "middleware-rehearsal.yml"
CONTAINER, IMAGE = "3f" * 32, "sha256:" + "4e" * 32


def instructions():
    """Dockerfile 去掉注释、接上续行，返回 [(指令, 参数)]。"""
    lines = (INSTALLER / "Dockerfile").read_text(encoding="utf-8").splitlines()
    code = "\n".join(line for line in lines if not line.lstrip().startswith("#"))
    return [tuple(line.split(None, 1)) for line in re.sub(r"\\\n\s*", "", code).splitlines() if line.strip()]


def stages():
    """按 FROM 切开，返回 {阶段名: [(指令, 参数)]}；最后一个阶段没有名字，键是空串。"""
    found, name = {}, None
    for keyword, value in instructions():
        if keyword == "FROM":
            name = value.partition(" AS ")[2]
            found[name] = []
        if name is not None:
            found[name].append((keyword, value))
    return found


def copied(stage, source):
    """最后阶段从某个阶段拷来的东西放在哪里。"""
    target, = [value.split()[-1] for keyword, value in stages()[""] if keyword == "COPY" and value.startswith(f"--from={stage} {source}")]
    return target


def workflow():
    return yaml_json(WORKFLOW.read_text(encoding="utf-8"))


class DockerfileTests(unittest.TestCase):
    def test_base_images_are_pinned_and_can_be_replaced(self):
        arguments = dict(value.split("=", 1) for keyword, value in instructions()[:3])
        self.assertEqual(["BASE_IMAGE", "DOCKER_IMAGE", "TERRAFORM_IMAGE"], list(arguments))
        for name, value in arguments.items():
            with self.subTest(image=name):
                self.assertRegex(value, r"^[a-z/-]+:[\w.-]+@sha256:[0-9a-f]{64}$")
                self.assertNotIn("0" * 64, value)
        # sync_nacos.py 直接跑 .java 源文件，只有 JRE 不够。
        self.assertRegex(arguments["BASE_IMAGE"], r"^eclipse-temurin:\d+-jdk-")
        froms = [value.partition(" AS ")[0].split()[-1] for keyword, value in instructions() if keyword == "FROM"]
        self.assertLessEqual(set(froms), {"${%s}" % name for name in arguments})

    def test_terraform_is_the_version_that_runs_without_the_image(self):
        """同一套脚本有两种跑法，流水线各演练一遍：两边用的 Terraform 要是同一个版本。"""
        pinned = re.search(r"^ARG TERRAFORM_IMAGE=\S+?:([\d.]+)@", (INSTALLER / "Dockerfile").read_text(encoding="utf-8"), re.M).group(1)
        used = [step["with"]["terraform_version"] for job in workflow()["jobs"].values() for step in job["steps"]
                if "setup-terraform" in step.get("uses", "")]
        self.assertEqual([pinned], used)

    def test_gradle_asks_the_mirror_first_and_waits_out_a_rate_limit(self):
        """构建镜像时也要解析依赖，流水线里那两道防 429 的办法照样要有。"""
        sdk = stages()["nacos-sdk"]
        self.assertEqual(workflow()["env"]["GRADLE_OPTS"], dict(value.split("=", 1) for keyword, value in sdk if keyword == "ENV")["GRADLE_OPTS"].strip('"'))
        script, = [value for keyword, value in sdk if keyword == "RUN"]
        self.assertLess(script.index("use_maven_mirror.sh"), script.index("./gradlew"))
        self.assertIn(("ARG", 'MAVEN_CENTRAL_MIRROR=""'), sdk)

    def test_the_tools_find_what_was_put_in_at_build_time(self):
        """环境变量与拷进去的位置对得上；Terraform 只许从本地目录取插件，取不到就报错，不去联网。"""
        environment = dict(item.split("=", 1) for keyword, value in stages()[""] if keyword == "ENV" for item in value.split())
        source, = [value.split()[-1] for keyword, value in stages()[""] if keyword == "COPY" and value.startswith("ops/ ")]
        self.assertEqual("docker", environment["FLEET_DOCKER"])
        # 挂进来的登录文件里可能记着宿主机当前用的连接，容器里没有那一份；写明地址，docker 就不看它。
        self.assertEqual("unix:///var/run/docker.sock", environment["DOCKER_HOST"])
        # 与宿主机共用网络时，Docker 给容器的也是一份副本：公开域名写进这里，不动服务器的。
        self.assertEqual("/etc/hosts", environment["FLEET_HOSTS_FILE"])
        # 9 个服务的镜像和它自己在同一个镜像仓库里，由构建的人写明；仓库里不写死属主。
        self.assertEqual("${FLEET_IMAGE_REGISTRY}", environment["FLEET_IMAGE_REGISTRY"])
        self.assertIn(("ARG", 'FLEET_IMAGE_REGISTRY=""'), stages()[""])
        self.assertEqual(copied("nacos-sdk", "/") + "*", environment["FLEET_NACOS_CLASSPATH"])
        self.assertEqual(source + "installer/offline.tfrc", environment["TF_CLI_CONFIG_FILE"])
        self.assertEqual(("ENTRYPOINT", json.dumps(["tini", "-g", "--", "python3", source + "installer/entrypoint.py"])), stages()[""][-1])
        settings = re.sub(r"#.*", "", (INSTALLER / "offline.tfrc").read_text(encoding="utf-8"))
        self.assertEqual([copied("providers", "/").rstrip("/")], re.findall(r'path\s*=\s*"([^"]+)"', settings))
        self.assertEqual(["provider_installation", "filesystem_mirror"], re.findall(r"(\w+)\s*\{", settings))

    def test_an_interrupt_reaches_every_process_as_it_does_in_a_terminal(self):
        """docker run 只把 Ctrl-C 转给 1 号进程。tini 带 -g 发给整个进程组，terraform 才收得到，做完手上的再退。"""
        self.assertEqual(["tini", "-g"], json.loads(stages()[""][-1][1])[:2])
        install, = [value for keyword, value in stages()[""] if keyword == "RUN"]
        self.assertRegex(install, r"apt-get install [^&]* tini( |$)")

    def test_every_module_has_its_providers_inside(self):
        script, = [value for keyword, value in stages()["providers"] if keyword == "RUN"]
        modules = {path.parent.parent.name for path in OPS.glob("*/terraform/versions.tf")}
        self.assertEqual(modules, set(re.search(r"for module in ([\w ]+);", script).group(1).split()))


class BuildContextTests(unittest.TestCase):
    def setUp(self):
        lines = (INSTALLER / "Dockerfile.dockerignore").read_text(encoding="utf-8").splitlines()
        self.patterns = [line for line in lines if line and not line.startswith("#")]
        self.allowed = [line[1:] for line in self.patterns if line.startswith("!")]

    def test_nothing_goes_in_unless_it_is_listed(self):
        self.assertEqual("*", self.patterns[0])
        self.assertEqual(self.patterns[1:1 + len(self.allowed)], ["!" + path for path in self.allowed])
        for path in self.allowed:
            with self.subTest(path=path):
                self.assertTrue((OPS.parent / path).exists())

    def test_generated_private_files_stay_out(self):
        """工作树里可能有部署时生成的口令文件，进了镜像就公开了。各目录 .gitignore 里写的，这里逐条都要有。"""
        expected = []
        for ignore in sorted(OPS.rglob(".gitignore")):
            directory = ignore.parent.relative_to(OPS.parent).as_posix()
            if directory != "ops" and not any(directory == path or directory.startswith(path + "/") for path in self.allowed):
                continue
            expected += [f"{directory}/**/{line.rstrip('/')}" for line in ignore.read_text(encoding="utf-8").split("\n")
                         if line and not line.startswith("#")]
        self.assertGreater(len(expected), 20)
        self.assertEqual([], [pattern for pattern in expected if pattern not in self.patterns])

    def test_whatever_goes_in_triggers_the_rehearsal(self):
        """镜像里的东西改了却不触发流水线，发布出去的就还是旧的。"""
        paths = workflow()["on" if "on" in workflow() else "true"]["push"]["paths"]
        for path in self.allowed:
            with self.subTest(path=path):
                self.assertIn(path if (OPS.parent / path).is_file() else path + "/**", paths)


class WorkflowTests(unittest.TestCase):
    """middleware-rehearsal.yml 里构建、演练、发布安装镜像的两个任务。"""

    def setUp(self):
        self.jobs = workflow()["jobs"]
        self.installer, self.complete, self.publish = (self.jobs[name] for name in ("installer", "one-command", "publish-installer"))

    def test_the_server_needs_nothing_but_docker(self):
        """装的那几步只许调安装镜像；执行器上自带的 Python 只用来核对结果。"""
        for job in (self.installer, self.complete):
            actions = {step["uses"].partition("@")[0].rpartition("/")[2] for step in job["steps"] if "uses" in step}
            self.assertEqual({"checkout", "upload-artifact"}, actions)
            for step in job["steps"]:
                self.assertNotRegex(step.get("run", ""), r"fresh_environment\.py|bootstrap\.py|gradlew|apply_env\.py")
            self.assertTrue(job["env"]["INSTALLER"].startswith("docker run --rm "))
        # 9 个服务、引擎与后台也由它起，不另外敲命令；只有照说明去掉分组时，要先在服务的目录里停一次
        self.assertEqual(["down"], re.findall(r"docker compose (\w+)", "".join(step.get("run", "") for step in self.complete["steps"])))

    def test_the_image_knows_where_the_others_are(self):
        """9 个服务的镜像与它在同一个镜像仓库：演练的、发布的，构建时都写进去；发布以后再读一遍。"""
        build, = [step["run"] for step in self.complete["steps"] if "docker build" in step.get("run", "")]
        self.assertIn('--build-arg FLEET_IMAGE_REGISTRY="ghcr.io/${GITHUB_REPOSITORY_OWNER,,}"', build)
        names, = [step["run"] for step in self.publish["steps"] if step.get("id") == "image"]
        self.assertIn('echo "registry=ghcr.io/${GITHUB_REPOSITORY_OWNER,,}" >> "$GITHUB_OUTPUT"', names)
        pushed, = [step["with"]["build-args"] for step in self.publish["steps"] if "build-args" in step.get("with", {})]
        self.assertIn("FLEET_IMAGE_REGISTRY=${{ steps.image.outputs.registry }}", pushed.splitlines())
        read, = [step for step in self.publish["steps"] if "gh attestation verify" in step.get("run", "")]
        self.assertEqual("${{ steps.image.outputs.registry }}", read["env"]["REGISTRY"])
        self.assertIn('test "$(docker run --rm --entrypoint printenv "$IMAGE" FLEET_IMAGE_REGISTRY)" = "$REGISTRY"', read["run"])

    def test_the_second_run_needs_only_the_work_directory(self):
        runs = [step["run"].strip() for step in self.installer["steps"] if step.get("run", "").strip().startswith("$INSTALLER --work-dir")]
        self.assertEqual(2, len(runs))
        self.assertIn("--profiles ${{ matrix.profiles }}", runs[0])
        self.assertEqual('$INSTALLER --work-dir "$WORK_DIR"', runs[1])

    def test_it_is_published_from_main_only_and_after_every_rehearsal(self):
        self.assertEqual(set(self.jobs) - {"publish-installer"}, set(self.publish["needs"]))
        self.assertEqual("github.ref == 'refs/heads/main'", self.publish["if"])
        self.assertEqual(["publish-installer"], [name for name, job in self.jobs.items() if "write" in (job.get("permissions") or {}).values()])

    def test_a_later_push_does_not_cancel_a_publication(self):
        """镜像推上去了、来源证明还没签时被取消，就留下一份没有证明的镜像。别的分支上旧的那次照样取消。"""
        self.assertEqual("${{ github.ref != 'refs/heads/main' }}", workflow()["concurrency"]["cancel-in-progress"])

    def test_the_version_tag_moves_only_after_everything_else_passed(self):
        """照说明里的版本号拉到的，一定是签过来源证明、读回核对过、跑得起来的那一份。"""
        steps = self.publish["steps"]
        pushed, = [step["with"]["tags"].splitlines() for step in steps if "tags" in step.get("with", {})]
        self.assertEqual(["${{ steps.image.outputs.name }}:sha-${{ github.sha }}"], pushed)
        attest, = [number for number, step in enumerate(steps) if "actions/attest@" in step.get("uses", "")]
        read, = [number for number, step in enumerate(steps) if "gh attestation verify" in step.get("run", "")]
        self.assertLess(attest, read)
        self.assertIn('docker run --rm "$IMAGE" --help', steps[read]["run"])
        self.assertEqual(len(steps) - 1, read + 1)
        self.assertIn('docker buildx imagetools create --tag "$TAG" "$IMAGE"', steps[-1]["run"])

    def test_dead_credentials_are_repaired_by_running_the_installer_again(self):
        """弄坏证书代理的凭据，再照说明重跑一次：真的 OpenBao 会不会把它锁住，只有这里看得出来。"""
        step, = [step for step in self.installer["steps"] if "break-agent" in step.get("run", "")]
        lines = [line.strip() for line in step["run"].splitlines() if line.strip()]
        self.assertEqual(['$INSTALLER --work-dir "$WORK_DIR"', '$INSTALLER middleware --work-dir "$WORK_DIR" status'], lines[-2:])

    def test_every_published_architecture_was_installed_with(self):
        rehearsed = sorted("linux/" + row["architecture"] for row in self.installer["strategy"]["matrix"]["include"])
        published, = [step["with"]["platforms"] for step in self.publish["steps"] if "platforms" in step.get("with", {}) and "file" in step["with"]]
        self.assertEqual(rehearsed, sorted(published.split(",")))

    def test_the_version_is_a_release_number(self):
        self.assertRegex((INSTALLER / "VERSION").read_text(encoding="utf-8"), r"^\d+\.\d\.\d\n$")


class EntrypointTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.work, self.home = self.root / "srv" / "fleet", self.root / "home"
        (self.work / "middleware").mkdir(parents=True)
        (self.work / "middleware" / "bootstrap.py").write_text("# 假的\n")
        # 与宿主机共用网络的容器里取来的样子：/etc/hosts 这几个文件指着自己的容器目录。
        self.mountinfo = self.root / "mountinfo"
        self.mountinfo.write_text(
            "1467 1281 0:300 / / rw,relatime master:500 - overlay overlay rw,lowerdir=/var/lib/docker/overlay2/l/A:/var/lib/docker/overlay2/l/B\n"
            f"1480 1467 8:1 /fleet {self.work} rw,relatime master:1 - ext4 /dev/sdb1 rw\n"
            f"1481 1467 8:2 /docker/containers/{CONTAINER}/resolv.conf /etc/resolv.conf rw,relatime - ext4 /dev/sda2 rw\n"
            f"1482 1467 8:2 /docker/containers/{CONTAINER}/hosts /etc/hosts rw,relatime - ext4 /dev/sda2 rw\n")
        self.mounts = [self.bind("/var/run/docker.sock", "/var/run/docker.sock"), self.bind(self.work, self.work)]
        self.docker, self.done = subprocess.CompletedProcess([], 0, "", ""), []
        for target, name, value in (
                (entrypoint, "MOUNTS", self.mountinfo), (entrypoint.subprocess, "run", self.fake_docker),
                (entrypoint.fresh_environment, "main", lambda arguments: self.done.append(["install", *arguments]) or 0),
                (entrypoint.fresh_environment, "run", lambda command: self.done.append(command) or 5)):
            patcher = mock.patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)
        patcher = mock.patch.dict(entrypoint.os.environ, {"HOME": str(self.home)})
        patcher.start()
        self.addCleanup(patcher.stop)
        entrypoint.os.environ.pop("DOCKER_CONFIG", None)

    @staticmethod
    def bind(source, destination, writable=True):
        return {"Type": "bind", "Source": str(source), "Destination": str(destination), "RW": writable}

    def fake_docker(self, command, **options):
        *asked, field, container = command
        self.assertEqual((["docker", "container", "inspect", "--format"], CONTAINER), (asked, container))
        self.docker.stdout = {"{{json .Mounts}}": json.dumps(self.mounts), "{{.Image}}": IMAGE}[field] + "\n"
        return self.docker

    def run_command(self, *arguments):
        out, error = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(error):
            try:
                code = entrypoint.main(list(map(str, arguments)))
            except SystemExit as stop:
                code = stop.code
        return code, out.getvalue() + error.getvalue()

    def refused(self, *arguments):
        """动手之前就停下，返回说了什么。"""
        code, output = self.run_command(*(arguments or ("--work-dir", self.work)))
        self.assertEqual((3, []), (code, self.done), output)
        return output

    def test_an_installation_gets_its_arguments_unchanged(self):
        arguments = ["--work-dir", str(self.work), "--env", "github-ci", "--host-type", "nas", "--set", "GITHUB_A=1"]
        self.assertEqual(0, self.run_command(*arguments)[0])
        self.assertEqual([["install", *arguments]], self.done)

    def test_middleware_commands_run_the_copy_in_the_work_directory(self):
        """--work-dir 写在子命令前后都认；退出码原样带出来。"""
        for arguments in (["--work-dir", self.work, "status", "--json"], ["status", "--json", "--work-dir", self.work]):
            self.done.clear()
            self.assertEqual(5, self.run_command("middleware", *arguments)[0])
            self.assertEqual([[sys.executable, str(self.work / "middleware" / "bootstrap.py"), "status", "--json"]], self.done)

    def test_middleware_commands_need_an_installation(self):
        (self.work / "middleware" / "bootstrap.py").unlink()
        code, output = self.run_command("middleware", "--work-dir", self.work, "status")
        self.assertEqual((2, []), (code, self.done))
        self.assertIn("没有装过", output)

    def test_everything_for_a_server_without_the_network_is_saved(self):
        """存的安装镜像就是正在跑的这一份，所以把它的 ID 交过去。只是往这个目录里写，里外不用是同一个路径；不是挂进来的不行。"""
        out, script = self.root / "offline", str(OPS / "scripts" / "offline_images.py")
        self.mounts.append(self.bind("/home/alice/offline", out))
        self.assertEqual(5, self.run_command("images", "save", "--out", out)[0])
        self.assertEqual(5, self.run_command("images", "save", "--out", out, "--platform", "linux/amd64", "--images", self.work / "own.env")[0])
        common = [sys.executable, script, "save", "--out", str(out), "--installer", IMAGE]
        self.assertEqual([common, [*common, "--platform", "linux/amd64", "--images", str(self.work / "own.env")]], self.done)
        self.done.clear()
        self.mounts.pop()
        self.assertIn(f"-v {out}:{out}", self.refused("images", "save", "--out", out))
        code, output = self.run_command("images", "save", "--out", "offline")
        self.assertEqual((2, []), (code, self.done))
        self.assertIn("--out 要写绝对路径", output)

    def test_help_needs_no_docker(self):
        self.docker.returncode = 1
        code, output = self.run_command("--help")
        self.assertEqual(0, code)
        for word in ("fleet-installer", "/var/run/docker.sock", "--advertise-host"):
            self.assertIn(word, output)

    def test_without_the_docker_socket_it_says_what_to_mount(self):
        self.docker.returncode, self.docker.stderr = 1, "Cannot connect to the Docker daemon at unix:///var/run/docker.sock.\n"
        output = self.refused()
        self.assertIn("Cannot connect", output)
        self.assertIn("-v /var/run/docker.sock:/var/run/docker.sock", output)

    def test_a_work_directory_that_is_not_mounted_is_refused(self):
        """数据会写进这个容器，退出就没了。"""
        self.mounts = self.mounts[:1]
        self.assertIn(f"-v {self.work}:{self.work}", self.refused())
        self.assertIn(f"-v {self.work}:{self.work}", self.refused("middleware", "--work-dir", self.work, "status"))

    def test_the_path_must_be_the_same_inside_and_outside(self):
        """工作目录里的子目录还要由宿主机的 Docker 挂给别的容器：两边路径不同，挂到的就是空目录。"""
        self.mounts[1] = self.bind("/data/fleet", self.work)
        output = self.refused()
        self.assertIn("/data/fleet", output)
        self.assertIn(f"-v {self.work}:{self.work}", output)
        self.mounts[1] = dict(self.bind("/var/lib/docker/volumes/fleet/_data", self.work), Type="volume")
        self.refused()

    def test_a_mounted_parent_is_enough_and_the_closest_mount_decides(self):
        self.mounts[1] = self.bind(self.work.parent, self.work.parent)
        self.assertEqual(0, self.run_command("--work-dir", self.work)[0])
        self.done.clear()
        self.mounts.append(self.bind("/elsewhere", self.work))
        self.refused()

    def test_a_read_only_mount_is_refused(self):
        self.mounts[1] = self.bind(self.work, self.work, writable=False)
        self.assertIn("只读", self.refused())

    def test_outside_a_docker_container_it_does_not_guess(self):
        self.mountinfo.write_text("1467 1281 0:300 / / rw,relatime - overlay overlay rw\n")
        self.assertIn("docker run", self.refused())

    def test_a_relative_work_directory_is_refused(self):
        code, output = self.run_command("--work-dir", "fleet")
        self.assertEqual((2, []), (code, self.done))
        self.assertIn("绝对路径", output)

    def test_a_login_file_that_needs_a_helper_is_refused(self):
        """凭据助手是宿主机上的程序，容器里没有；留到拉镜像时才报错，已经装到一半了。"""
        login = self.home / ".docker" / "config.json"
        login.parent.mkdir(parents=True)
        login.write_text(json.dumps({"auths": {"ghcr.io": {"auth": "only-for-this-test"}}}))
        self.assertEqual(0, self.run_command("--work-dir", self.work)[0])
        self.done.clear()
        for settings in ({"credsStore": "desktop"}, {"credHelpers": {"ghcr.io": "desktop"}}):
            with self.subTest(settings=list(settings)):
                login.write_text(json.dumps({"auths": {"ghcr.io": {"auth": "only-for-this-test"}}, **settings}))
                output = self.refused()
                self.assertIn("desktop", output)
                self.assertNotIn("only-for-this-test", output)


if __name__ == "__main__":
    unittest.main()
