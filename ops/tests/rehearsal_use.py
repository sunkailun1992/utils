#!/usr/bin/env python3
"""从零演练用：登录进去以后真的用一遍。对话一句，传一份小表格，等它处理完，检索、看图谱，再问一句只有那份表格里才有答案的。

    python3 rehearsal_use.py --env <环境名> --work-dir <fresh_environment.py 的工作目录> --username <登录名> --password-file <文件>

要先跑过 rehearsal_login.py：--password-file 里是它改好的口令。上游模型是 fake_model_api.py 那个替身，它照给它的资料原样抄，所以答得对不对看得出来。
全程走管理后台的地址，和页面一样带着会话与防跨站的请求头。输出只有做到了什么。退出码：0 都对；1 有一样不对；2 命令行写错。
"""
import argparse
import io
import json
from pathlib import Path
import re
import secrets
import sys
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from fake_model_api import ANSWER
from rehearsal_login import INTERFACE, inside, installed, reachable, sign_in
from check_support import CheckFailed, NotYet, patiently  # 路径由 rehearsal_login 加好

USES = {"空压机甲": "给喷漆房供气", "行车乙": "吊运大件", "烘箱丙": "烘干漆面"}
TABLE = [("设备", "说明"), *((device, f"{device}用于{use}") for device, use in USES.items())]
QUESTION, FACT = "空压机甲用于什么", TABLE[1][1]
UNRELATED = "今天会下雨吗"
PROCESSING = 15 * 60  # 等一份小表格处理完最多多久，秒


def workbook(rows):
    """一份最小的 xlsx，只有一张工作表。同样的内容每次都是同样的字节，再传一遍 rag 认得出是同一份。"""
    package, office = "http://schemas.openxmlformats.org/package/2006", "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    main, kind = "http://schemas.openxmlformats.org/spreadsheetml/2006/main", "application/vnd.openxmlformats-officedocument.spreadsheetml"
    cells = "".join(f'<row r="{number}">' + "".join(f'<c r="{column}{number}" t="inlineStr"><is><t>{text}</t></is></c>' for column, text in zip("AB", row)) + "</row>"
                    for number, row in enumerate(rows, 1))
    parts = {
        "[Content_Types].xml": f'<Types xmlns="{package}/content-types">'
                               '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
                               f'<Override PartName="/xl/workbook.xml" ContentType="{kind}.sheet.main+xml"/>'
                               f'<Override PartName="/xl/worksheets/sheet1.xml" ContentType="{kind}.worksheet+xml"/></Types>',
        "_rels/.rels": f'<Relationships xmlns="{package}/relationships"><Relationship Id="rId1" Type="{office}/officeDocument" Target="xl/workbook.xml"/></Relationships>',
        "xl/workbook.xml": f'<workbook xmlns="{main}" xmlns:r="{office}"><sheets><sheet name="设备" sheetId="1" r:id="rId1"/></sheets></workbook>',
        "xl/_rels/workbook.xml.rels": f'<Relationships xmlns="{package}/relationships"><Relationship Id="rId1" Type="{office}/worksheet" Target="worksheets/sheet1.xml"/></Relationships>',
        "xl/worksheets/sheet1.xml": f'<worksheet xmlns="{main}"><sheetData>{cells}</sheetData></worksheet>'}
    target = io.BytesIO()
    with zipfile.ZipFile(target, "w") as archive:
        for name, text in parts.items():
            archive.writestr(zipfile.ZipInfo(name), '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n' + text)
    return target.getvalue()


def as_form(name, content):
    """浏览器传文件的那种表单，返回 (正文, 请求头)。"""
    boundary = secrets.token_hex(16)
    head = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
            "Content-Type: application/vnd.openxmlformats-officedocument.spreadsheetml.sheet\r\n\r\n")
    return head.encode() + content + f"\r\n--{boundary}--\r\n".encode(), {"Content-Type": f"multipart/form-data; boundary={boundary}"}


def as_json(document):
    return json.dumps(document, ensure_ascii=False).encode(), {"Content-Type": "application/json"}


def spoken(stream):
    """SSE 里说的话，各段接起来；出错也是状态码 200，只是那一段的事件名叫 error。"""
    said = []
    for event in stream.replace("\r\n", "\n").split("\n\n"):
        fields = [(name, value.removeprefix(" ")) for name, _, value in (line.partition(":") for line in event.split("\n"))]
        words = "\n".join(value for name, value in fields if name == "data")
        if ("event", "error") in fields:
            raise CheckFailed("对话没有答成：" + words.strip())
        said.append(words)
    return "".join(said)


class Session:
    """登录进去的一个人，经管理后台的地址调接口。"""

    def __init__(self, browser, console):
        self.browser, self.console = browser, console

    def send(self, what, path, body=None, headers=None, accepted=200):
        def attempt():
            self.browser.open(self.console + path, body, {**INTERFACE, "X-XSRF-TOKEN": self.browser.cookie("XSRF-TOKEN"), **(headers or {})})
            if self.browser.status in (502, 503, 504):  # 刚重启过的服务，网关过一会儿才找得到它
                raise NotYet(f"{what}：状态码 {self.browser.status}")
            if self.browser.status != accepted:
                said = re.findall(r'"(?:code|errorMessage)":"([^"]*)"', self.browser.text)
                raise CheckFailed("，".join((f"{what}：状态码 {self.browser.status}", *said)))
            return self.browser.text
        return patiently(attempt, 120)

    def ask(self, what, path, body=None, headers=None, accepted=200):
        """接口的统一响应里的 data。"""
        return json.loads(self.send(what, path, body, headers, accepted))["data"]

    def talk(self, message):
        body, headers = as_json({"conversationId": secrets.token_hex(8), "message": message})
        return spoken(self.send("对话", "/api/ai/chat", body, {**headers, "Accept": "text/event-stream"}))

    def look_up(self, query):
        return self.ask("检索", "/api/rag/retrievals", *as_json({"query": query}))


def use(session):
    # 页面打开后的第一个请求也是它：防跨站的 Cookie 跟着它的响应来。
    session.send("取当前用户", "/auth/current/resources")

    said = session.talk("你好")
    if said != ANSWER:
        raise CheckFailed(f"对话答的不是模型给的那句：{said!r}")
    print("对话答得上来", flush=True)

    task = session.ask("传表格", "/api/rag/documents", *as_form("设备用途.xlsx", workbook(TABLE)), accepted=202)

    def processed():
        found = session.ask("查处理进度", f"/api/rag/documents/ingestions/{task['id']}")
        if found["status"] == "FAILED":
            raise CheckFailed(f"表格没有处理成，停在 {found['stage']}：{found['failureMessage']}（{found['failureCode']}）")
        if found["status"] != "SUCCEEDED":
            raise NotYet(f"表格等了 {PROCESSING // 60} 分钟还没处理完，停在 {found['stage']}（{found['status']}）")
        return found

    built = patiently(processed, PROCESSING)["graph"]
    if not built or built["skippedSourceCount"] or built["edgeCount"] < len(USES):
        raise CheckFailed(f"表格处理完了，图谱没有建全：{built}")
    print("传上去的表格处理完了，图谱也建好了", flush=True)

    found = session.look_up(QUESTION)
    if not found["matched"] or FACT not in found["chunks"][0]["content"]:
        raise CheckFailed(f"检索“{QUESTION}”，排第一的不是表格里那一行（{found['message']}）")
    # 引擎不可用时接口照样回 200、说没命中，只有这句话不一样。
    found = session.look_up(UNRELATED)
    if found["matched"] or found["message"] != "no knowledge matched":
        raise CheckFailed(f"检索一件表格里没有的事，应当是没有命中，实际是“{found['message']}”")
    print("检索得到该得到的那一行，不相干的不命中", flush=True)

    graph = session.ask("看图谱", "/api/rag/graphs")
    missing = set(USES) - {node["name"] for node in graph["nodes"]}
    if missing or "用于" not in {edge["label"] for edge in graph["edges"]}:
        raise CheckFailed(f"图谱里有 {graph['nodeCount']} 个节点、{graph['edgeCount']} 条关系，缺 {'、'.join(sorted(missing)) or '“用于”这种关系'}")
    print("图谱里看得到表格里的设备与关系", flush=True)

    said = session.talk(QUESTION)
    if said != FACT:
        raise CheckFailed(f"对话没有用上知识库：问“{QUESTION}”，答的是{said!r}")
    print("对话用得上知识库：答的是表格里那一句", flush=True)


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--env", required=True, metavar="环境名")
    parser.add_argument("--work-dir", required=True, type=Path, metavar="目录")
    parser.add_argument("--username", required=True, metavar="登录名")
    parser.add_argument("--password-file", required=True, type=Path, metavar="文件")
    args = parser.parse_args(arguments)
    try:
        server, console, context = installed(args.work_dir.resolve(), args.env)
        with reachable(server):
            browser = sign_in(context, console, args.username, args.password_file.read_text(encoding="utf-8"))
            if not inside(browser, console):
                raise CheckFailed(f"登录以后没有回到后台：停在 {browser.place()}（状态码 {browser.status}）")
            use(Session(browser, console))
    except (CheckFailed, ValueError, OSError) as error:
        print(f"没有通过：{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
