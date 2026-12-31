"""装好以后要调整的都写在 ops/compose/middleware/README.adjust.md。加了地址、要人填的键、可选分组，或者安装镜像换了版本，却没写进去，在这里报。"""
import re
import sys
import unittest
from pathlib import Path

OPS = Path(__file__).resolve().parents[1]
MIDDLEWARE = OPS / "compose" / "middleware"
sys.path.insert(0, str(MIDDLEWARE))
import fleet_provision as provision

PAGE = MIDDLEWARE / "README.adjust.md"
ADDRESSES = OPS / "nacos" / "DEFAULT_GROUP" / "reuse-configuration.yaml"
UPGRADES = "\n## 每次升级要调整什么\n"


def sample_keys(pattern):
    """两份服务器参数样例里合乎写法的键。"""
    return {key for name in ("linux", "nas")
            for key in re.findall(pattern, (MIDDLEWARE / "hosts" / (name + ".env.example")).read_text(encoding="utf-8"), re.M)}


class AdjustmentsPageTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = PAGE.read_text(encoding="utf-8")
        cls.rows = [line for line in cls.text.splitlines() if line.startswith("| ")]

    def row(self, name):
        """第一格里点了这个名字的那一行。没有不行，两处各写一遍也不行：迟早写得不一样。"""
        found = [row for row in self.rows if "`{}`".format(name) in row.split("|")[1]]
        self.assertEqual(len(found), 1, "README.adjust.md 的表里，第一格写着 {} 的要正好一行".format(name))
        return found[0]

    def test_every_address_in_nacos_names_its_source(self):
        """共享地址表里每个键都要说清由哪个参数来：换地址的人照着它改。"""
        derived = {key: template for key, template, _, _ in provision.DERIVED}
        addresses = re.findall(r"^  ([a-z][a-z0-9-]*): (\S.*)$", ADDRESSES.read_text(encoding="utf-8"), re.M)
        self.assertIn("infra-postgresql-host", dict(addresses))
        for name, value in addresses:
            with self.subTest(name=name):
                row = self.row(name)
                for placeholder in re.findall(r"\$\{(\w+)", value):
                    if placeholder in derived:
                        # 给浏览器的地址用公开域名，没给就用主机地址：两个来源都要写
                        template = derived[placeholder].replace("{PUBLIC_HOST}", "{MW_PUBLIC_HOST}{MW_ADVERTISE_HOST}")
                        sources = re.findall(r"\{(MW_\w+)\}", template)
                    else:
                        sources = [placeholder] if placeholder in provision.EXTERNAL_KEYS else []
                    self.assertTrue(sources or "环境名" in row, placeholder)
                    for source in sources:
                        self.assertIn("`{}`".format(source), row)

    def test_every_key_a_person_fills_in_is_explained(self):
        blank = sample_keys(r"^(MW_[A-Z0-9_]+)= *$")
        self.assertIn("MW_ADVERTISE_HOST", blank)
        for key in sorted(blank) + list(provision.EXTERNAL_KEYS):
            with self.subTest(key=key):
                self.row(key)

    def test_every_optional_group_says_what_else_to_do(self):
        for group in provision.GROUPS:
            with self.subTest(group=group):
                self.row(group)

    def test_no_key_on_the_page_is_out_of_date(self):
        """改了名字、删掉了的键不能还留在清单里。升级记录是历史，不查。"""
        known = set(provision.KNOWN_KEYS) | sample_keys(r"^(MW_[A-Z0-9_]+)=")
        self.assertEqual(set(), set(re.findall(r"`((?:MW|GITHUB)_[A-Z0-9_]+)`", self.text.split(UPGRADES)[0])) - known)

    def test_the_current_version_has_its_own_upgrade_note(self):
        """安装镜像换了版本号就要写一条，不用做什么也写明；最新的在最上面。"""
        notes = re.split(r"^### ", self.text.split(UPGRADES)[1], flags=re.M)[1:]
        versions = []
        for note in notes:
            heading = note.partition("\n")[0]
            with self.subTest(heading=heading):
                self.assertRegex(heading, r"^\d+\.\d+\.\d+（\d{4}-\d{2}-\d{2}）：")
                versions.append(tuple(map(int, heading.partition("（")[0].split("."))))
                for part in ("自动补上的键：", "要你做的：", "要重启的："):
                    self.assertIn("- " + part, note)
        self.assertEqual(sorted(set(versions), reverse=True), versions)
        current = (OPS / "installer" / "VERSION").read_text(encoding="utf-8").strip()
        self.assertEqual(current, ".".join(map(str, versions[0])))

    def test_links_lead_to_files_that_exist(self):
        for target in re.findall(r"\]\(([^)#]+)", self.text):
            if "://" not in target:
                with self.subTest(target=target):
                    self.assertTrue((MIDDLEWARE / target).is_file())


if __name__ == "__main__":
    unittest.main()
