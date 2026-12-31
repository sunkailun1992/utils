"""init/tls/init.sh 与 init/openbao/init.sh 的用例共用：一个临时数据根、PATH 里的几个替身、跑脚本、看结果。

改属主要 root，macOS 的 stat 写法也不同：chown 与 stat 用替身，属主记在一个文件里，一个写、一个读。
"""
from pathlib import Path
import shutil
import subprocess
import time

INIT = Path(__file__).resolve().parents[1] / "compose/middleware/init"

_CHOWN = """#!/bin/sh
owner=$1
shift
for path in "$@"; do echo "$owner $path" >>"$FAKE_OWNERS"; done
"""
# 只认脚本里的写法：stat -c '%u:%g' <路径>；没记过的算 root 的。
_STAT = """#!/bin/sh
awk -v path="$3" '$2 == path { owner = $1 } END { print (owner ? owner : "0:0") }' "$FAKE_OWNERS"
"""
# 等待都按时钟算时限，睡短一点不影响结论。
_SLEEP = """#!/bin/sh
exec /bin/sleep 0.1
"""


def openssl():
    """优先用 Homebrew 的 openssl@3，CI 上用系统的；macOS 自带的是 LibreSSL，参数不同。没有就返回 None，用例据此跳过。"""
    preferred = Path("/opt/homebrew/opt/openssl@3/bin/openssl")
    return str(preferred) if preferred.exists() else shutil.which("openssl")


def openssl_command():
    """真要跑 openssl 的地方用这个：没有时直说，不把 None 混进命令行。"""
    command = openssl()
    if command is None:
        raise FileNotFoundError("这台机器上没有 openssl")
    return command


def run_openssl(*arguments, check=True):
    return subprocess.run([openssl_command(), *map(str, arguments)], check=check, capture_output=True, text=True)


class Host:
    """一台假主机。data_owner 是数据根的属主，deploy_owner 是部署目录的属主。"""

    def __init__(self, work, data_owner="1000:1000", deploy_owner="0:0"):
        self.work = Path(work)
        self.data, self.bin, self.owners = self.work / "data", self.work / "bin", self.work / "owners"
        self.data.mkdir()
        self.bin.mkdir()
        self.owners.write_text(f"{data_owner} {self.data}\n{deploy_owner} {INIT / 'openbao'}\n", encoding="utf-8")
        (self.bin / "openssl").symlink_to(openssl_command())
        for name, text in (("chown", _CHOWN), ("stat", _STAT), ("sleep", _SLEEP)):
            self.stand_in(name, text)

    def stand_in(self, name, text):
        path = self.bin / name
        path.write_text(text, encoding="utf-8")
        path.chmod(0o755)

    def run(self, script, home="prod-a", **environment):
        return subprocess.run(
            ["sh", str(INIT / script)], capture_output=True, encoding="utf-8",
            env={"PATH": f"{self.bin}:/usr/bin:/bin", "FAKE_OWNERS": str(self.owners), "FLEET_DATA_DIR": str(self.data),
                 "FLEET_INIT_DIR": str(INIT), "MW_HOME_ENV": home, **environment})

    def snapshot(self):
        """每个文件的内容、inode 与权限：重写过的文件哪怕内容一样，inode 也会变。"""
        return {str(path.relative_to(self.data)): (path.read_bytes(), path.stat().st_ino, path.stat().st_mode & 0o777)
                for path in self.data.rglob("*") if path.is_file()}

    def owner(self, name):
        """最后一次给它设的属主；先设在 .part 上再改名的也算它的。"""
        found = {}
        for line in self.owners.read_text(encoding="utf-8").splitlines():
            owner, path = line.split(" ", 1)
            found[path.removesuffix(".part")] = owner
        return found[str(self.data / name)]

    def verifies(self, certificate, ca, *options):
        """按严格规则校验证书链（Python 3.13 起的缺省规则也是这一套）。"""
        return run_openssl("verify", "-x509_strict", "-CAfile", self.data / ca, *options, self.data / certificate,
                           check=False).returncode == 0

    def sign(self, certificate, key, ca, ca_key, names, days, issuer="keyid"):
        """用一个 CA 给已有的一把钥签证书；days 给 -1 就是已经过期的，issuer 给 none 就不写是谁签的。路径相对数据根，也可以给绝对路径。"""
        request, extensions = self.work / "leaf.csr", self.work / "leaf.cnf"
        extensions.write_text(f"subjectKeyIdentifier = hash\nauthorityKeyIdentifier = {issuer}\nsubjectAltName = {names}\n")
        run_openssl("req", "-new", "-key", self.data / key, "-subj", "/CN=leaf", "-out", request)
        run_openssl("x509", "-req", "-in", request, "-CA", self.data / ca, "-CAkey", self.data / ca_key, "-set_serial", "1",
                    "-days", max(days, 0), "-extfile", extensions, "-out", self.data / certificate)
        if days < 0:
            # 新版 openssl 不签“到期早于生效”的：签一张当场到期的，等它过去。证书时间只到秒
            time.sleep(1.1)
