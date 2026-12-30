"""模型网关 LiteLLM 的初始化与核对，用网关镜像自带的 Python 跑，只用标准库。

    init.py        登记上游凭据、模型与访问密钥；已有的不动，重跑没有变更
    init.py check  把登记了的模型各真调一次，再确认每把访问密钥只能做它该做的

上游密钥从 .env 来，可以以后再填：没填的，那一家的模型先不登记。
在网关页面上改过的（上游密钥、模型参数、限额）重跑不会盖掉；.env 里的改了，才把改了的那一项写进去。
模型的名字不能改：服务按名字调。
私有值不进命令行，也不进输出。请求被拒时只报接口与状态码：响应体里可能带着密钥。
"""
import hashlib
import hmac
import http.client
import json
import os
import re
import secrets
import sys
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

CHAT, EMBEDDINGS, RERANK = "/v1/chat/completions", "/v1/embeddings", "/v1/rerank"
CATALOG, METRICS = "/v1/model/info", "/metrics"
ROUTES = {"chat": CHAT, "embedding": EMBEDDINGS, "rerank": RERANK}

# 上游凭据的名字 -> (网关里这一家的叫法, .env 里的密钥, .env 里的接口地址)
UPSTREAMS = {"qwen": ("dashscope", "MW_QWEN_API_KEY", "MW_QWEN_BASE_URL"),
             "deepseek": ("deepseek", "MW_DEEPSEEK_API_KEY", "MW_DEEPSEEK_BASE_URL")}

DIMENSIONS = 1024
SAMPLING = {"max_tokens": 8192, "temperature": 0.3, "top_p": 0.8}
# 模型 -> (上游凭据的名字, 缺省参数, 目录里的说明)。ai-agent 自己不带生成参数，全用这里的；请求里带了的以请求为准。
MODELS = {
    "deepseek-v4-flash": ("deepseek", {**SAMPLING, "reasoning_effort": "medium", "thinking": {"type": "enabled"}},
                          {"mode": "chat"}),
    "qwen-plus": ("qwen", SAMPLING, {"mode": "chat"}),
    # 网关自带的价目表里没有这个带日期的型号，能力要自己写明。
    "qwen3.7-plus-2026-05-26": ("qwen", {}, {
        "mode": "chat", "max_input_tokens": 991808, "max_output_tokens": 65536, "supports_function_calling": True,
        "supports_reasoning": True, "supports_response_schema": True, "supports_vision": True}),
    "qwen3-rerank": ("qwen", {}, {"mode": "rerank"}),
    "text-embedding-v4": ("qwen", {"dimensions": DIMENSIONS}, {"mode": "embedding"}),
}

# 访问密钥的别名 -> (.env 里的随机部分, 每分钟次数, 能用的接口, 能用的模型)。一个使用方一把，只给它要用的；
# 次数的依据见仓库的 ops/ai-gateway/README.md。
KEYS = {
    "agent": ("MW_LITELLM_AGENT_SECRET", 60, [CHAT], ["deepseek-v4-flash", "qwen-plus"]),
    "rag-vector": ("MW_LITELLM_RAG_VECTOR_SECRET", 1800, [EMBEDDINGS], ["text-embedding-v4"]),
    "rag-engine": ("MW_LITELLM_RAG_ENGINE_SECRET", 1800, [CHAT, EMBEDDINGS, RERANK],
                   ["qwen3.7-plus-2026-05-26", "qwen3-rerank", "text-embedding-v4"]),
    "model-catalog": ("MW_LITELLM_CATALOG_SECRET", 60, [CATALOG], list(MODELS)),
    # 模型名单空着，网关当成“都许用”，所以写一个不存在的。抓指标时会被转到带斜杠的地址，两个都要许。
    "prometheus": ("MW_LITELLM_METRICS_SECRET", 60, [METRICS, METRICS + "/"], ["no-default-models"]),
}

# 核对时各接口问什么。重排的两段里，第二段才答得上这个问题。
QUESTION, PASSAGES = "年假一共有几天", ["停车场在地下二层", "年假一共有十五天"]
BODIES = {CHAT: {"messages": [{"role": "user", "content": "只回答一个字：好"}]},
          EMBEDDINGS: {"input": PASSAGES},
          RERANK: {"query": QUESTION, "documents": PASSAGES}}

# 容器里用缺省值，只有用例会改这个路径。
RECORD = Path(os.environ.get("FLEET_STATE_DIR", "/fleet-state")) / "applied.json"
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
# 一次请求最多等几秒；几个模型同时调，bootstrap.py 给整个核对 300 秒。
TIMEOUT = 50


def access_key(variable):
    """网关要求密钥以 sk- 开头，.env 里只放后面的随机部分。"""
    return "sk-" + os.environ[variable]


def request(method, path, key="", body=None):
    """发一个请求，返回 (状态码, 正文)；没有得到回答，状态码是 0。"""
    headers = {"Content-Type": "application/json"}
    if key:
        headers["Authorization"] = "Bearer " + key
    call = urllib.request.Request(os.environ["LITELLM_URL"] + path, None if body is None else json.dumps(body).encode("utf-8"),
                                  headers, method=method)
    try:
        with OPENER.open(call, timeout=TIMEOUT) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        error.close()
        return error.code, b""
    except (OSError, http.client.HTTPException):
        return 0, b""


def manage(method, path, body=None, absent_ok=False):
    """用主密钥调管理接口，返回回答；absent_ok 时，查无此物返回 None。没成就停下。"""
    status, text = request(method, path, access_key("MW_LITELLM_MASTER_SECRET"), body)
    if status == 404 and absent_ok:
        return None
    if status != 200:
        sys.exit("{}：{} {}".format("连不上模型网关" if status == 0 else "模型网关没有答应，状态码 {}".format(status),
                                  method, path.partition("?")[0]))
    return json.loads(text)


# ---------------------------------------------------------------- 登记

def filled_upstreams():
    """.env 里填了密钥的上游。先核对再用：粘贴时多带了空格或说明文字，要到第一次调用才报错，还看不出原因。"""
    filled = {}
    for name, (_, key, address) in UPSTREAMS.items():
        values = {"api_key": os.environ[key], "api_base": os.environ[address].rstrip("/")}
        if not values["api_key"]:
            continue
        if not re.fullmatch(r"[!-~]+", values["api_key"]):
            sys.exit(key + " 里有空格、换行或非英文字符，只填密钥本身")
        if not re.fullmatch(r"https?://[!-~]+", values["api_base"]):
            sys.exit(address + " 要以 http:// 或 https:// 开头，中间不能有空格")
        filled[name] = values
    return filled


def read_record():
    """上次写进网关的是哪一把，只记加盐的指纹，用来分辨 .env 里的改没改过。
    文件丢了或坏了就从头记：分不出网关里的和 .env 里的哪个新，先不动网关。"""
    try:
        return json.loads(RECORD.read_text(encoding="utf-8"))
    except (FileNotFoundError, ValueError):
        return {"salt": secrets.token_hex(16)}


def write_record(record):
    fresh = RECORD.with_name(RECORD.name + ".new")
    with open(os.open(fresh, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as file:
        json.dump(record, file)
    os.replace(fresh, RECORD)


def register_credentials(filled):
    record = read_record()
    for name, values in filled.items():
        known = record.get(name, {})
        marks = {field: hmac.new(record["salt"].encode(), value.encode(), hashlib.sha256).hexdigest()
                 for field, value in values.items()}
        exists = manage("GET", "/credentials/by_name/" + name, absent_ok=True) is not None
        changed = {field: value for field, value in values.items()
                   if not exists or known.get(field, marks[field]) != marks[field]}
        if changed:
            # 改的时候网关把给的几项并进原来的；说明那一栏是整个换掉，所以每次都带上。
            entry = {"credential_name": name, "credential_values": changed,
                     "credential_info": {"custom_llm_provider": UPSTREAMS[name][0]}}
            manage(*(("PATCH", "/credentials/" + name) if exists else ("POST", "/credentials")), entry)
        if known != marks:
            record[name] = marks
            write_record(record)
        print("上游凭据 {} {}".format(name, "未变" if not changed else "已改" if exists else "已建"))


def model_id(name):
    """编号自己起：不带点（后台的模型目录页不收），同一个编号也登记不了两次。"""
    return "fleet-" + name.replace(".", "-")


def registered_models():
    """返回 (登记了的模型名, {原来的名字: 在网关页面上改成了什么})。改名只换名字，编号不变。"""
    found = manage("GET", CATALOG)["data"]
    names, by_id = {item["model_name"] for item in found}, {item["model_info"]["id"]: item["model_name"] for item in found}
    return names, {name: by_id[model_id(name)] for name in MODELS if name not in names and model_id(name) in by_id}


def rename_notes(renamed):
    return ["模型 {} 在网关页面上改名成了 {}，服务按原来的名字调它，要改回来".format(*pair) for pair in renamed.items()]


def unregistered(known):
    """还没登记的模型，按差哪个密钥归在一起：[(.env 里的键, 用顿号连起来的模型名)]。"""
    waiting = {}
    for name, (upstream, _, _) in MODELS.items():
        if name not in known:
            waiting.setdefault(UPSTREAMS[upstream][1], []).append(name)
    return [(key, "、".join(names)) for key, names in waiting.items()]


def register_models(filled):
    names, renamed = registered_models()
    known = names | renamed.keys()
    for name, (upstream, parameters, about) in MODELS.items():
        if name in names:
            print("模型 {} 未变".format(name))
        elif name not in renamed and upstream in filled:
            manage("POST", "/model/new", {
                "model_name": name,
                "litellm_params": {"model": UPSTREAMS[upstream][0] + "/" + name, "litellm_credential_name": upstream,
                                   "max_retries": 0, **parameters},
                "model_info": {"id": model_id(name), **about}})
            known.add(name)
            print("模型 {} 已登记".format(name))
    for note in rename_notes(renamed):
        print(note)
    for key, missing in unregistered(known):
        print("模型 {} 还没登记：{} 空着，填进 .env 再跑一次 bootstrap.py up".format(missing, key))


def register_keys():
    for alias, (variable, limit, routes, models) in KEYS.items():
        key = access_key(variable)
        # 按散列查，密钥不进网址。删掉的也查得到，状态是 deleted。
        found = manage("GET", "/key/info?key=" + hashlib.sha256(key.encode()).hexdigest(), absent_ok=True)
        if found and found["info"].get("status") != "deleted":
            print("访问密钥 {} 未变".format(alias))
            continue
        # .env 里换过：同一个别名只能有一把，先作废旧的。
        manage("POST", "/key/delete", {"key_aliases": [alias]}, absent_ok=True)
        manage("POST", "/key/generate", {"key": key, "key_alias": alias, "rpm_limit": limit,
                                         "allowed_routes": routes, "models": models})
        print("访问密钥 {} 已建".format(alias))


# ---------------------------------------------------------------- 核对

def ask(alias, route, model):
    """用这把访问密钥调一次接口，别名空着就是不带密钥。ai-agent 走流式，照它的样子调。"""
    key = access_key(KEYS[alias][0]) if alias else ""
    if route not in BODIES:
        return request("GET", route, key)
    return request("POST", route, key, {"model": model, **BODIES[route], **({"stream": True} if alias == "agent" and route == CHAT else {})})


def refused(alias, route, model):
    """不该进的要被拦下。带着密钥时要是 403：401 是网关不认识这把密钥，或者它停用了、过期了，样样都进不去，不能算拦对了。
    只有 /metrics 分不出来，它不管为什么不许都回 401。"""
    status, _ = ask(alias, route, model)
    if status == 403 or status == 401 and (not alias or route == METRICS):
        return ""
    if status == 401:
        return "网关不认访问密钥 {}（状态码 401），先跑一次 python3 bootstrap.py up，还不行就到网关页面上看它是不是停用了".format(alias)
    allowed = alias and route in KEYS[alias][2]
    return "{}{}（状态码 {}）".format("访问密钥 {} 不该能用 ".format(alias) if alias else "没带密钥也能用 ",
                                  "模型 " + model if allowed else route, status)


def opened(alias, route, model):
    status, _ = ask(alias, route, model)
    return "" if status == 200 else "访问密钥 {} 用不了 {}（状态码 {}）".format(alias, route, status)


def answered(alias, route, model):
    """真调一次模型。状态码是 200 也可能用不了：向量维数不对，要到写进向量库才报错；流式回答会断在半路。"""
    status, text = ask(alias, route, model)
    if status != 200:
        return "用访问密钥 {} 调不通 {}（状态码 {}）".format(alias, model, status)
    try:
        problem = wrong_answer(route, text)
    except (ValueError, LookupError, TypeError, AttributeError):
        problem = "回答的格式不对"
    return problem and "{}：{}".format(model, problem)


def wrong_answer(route, text):
    """回答哪里不对；对就返回空串。"""
    if route == EMBEDDINGS:
        sizes = {len(item["embedding"]) for item in json.loads(text)["data"]}
        return "" if sizes == {DIMENSIONS} else "向量不是 {} 维".format(DIMENSIONS)
    if route == RERANK:
        return "" if json.loads(text)["results"][0]["index"] == 1 else "重排把不相干的一段排在了前面"
    if text.startswith(b"data:"):
        events = [line[len("data:"):].strip() for line in text.decode("utf-8").splitlines() if line.startswith("data:")]
        if events[-1] != "[DONE]":
            return "流式回答断在半路"
        parts = [choice["delta"] for event in events[:-1] for choice in json.loads(event)["choices"]]
    else:
        parts = [choice["message"] for choice in json.loads(text)["choices"]]
    return "" if any(part.get("content") for part in parts) else "回答是空的"


def check():
    """问题一次列全，写在一行里：bootstrap.py 只给人看最后一行。"""
    registered, renamed = registered_models()
    steps = [(refused, "", route, "qwen-plus") for route in (CHAT, CATALOG, METRICS)]
    for alias, (_, _, routes, models) in KEYS.items():
        usable = [name for name in MODELS if name in models]
        others = [name for name in MODELS if name not in models]
        for route in (*BODIES, CATALOG, METRICS):
            if route not in routes:
                # 拿它能用的模型去试，被拦下来的才是接口。
                steps.append((refused, alias, route, (usable or others)[0]))
            elif route not in BODIES:
                steps.append((opened, alias, route, ""))
            else:
                steps.append((refused, alias, route, others[0]))
                steps += [(answered, alias, route, name) for name in usable
                          if name in registered and ROUTES[MODELS[name][2]["mode"]] == route]
    with ThreadPoolExecutor(8) as pool:
        found = list(pool.map(lambda step: step[0](*step[1:]), steps))
    problems, notes = [problem for problem in dict.fromkeys(found) if problem] + rename_notes(renamed), []
    for key, names in unregistered(registered | renamed.keys()):
        if os.environ[key]:
            problems.append("{} 填了，模型 {} 还没登记，跑一次 python3 bootstrap.py up".format(key, names))
        else:
            notes.append("{} 没登记，因为 .env 里的 {} 空着".format(names, key))
    if problems:
        sys.exit("；".join(problems))
    count = len(registered & MODELS.keys())
    print("；".join(["{} 个模型都调得通".format(count) if count else "一个模型都还没登记",
                    "{} 把访问密钥都只能做该做的".format(len(KEYS)), *notes]))


def main():
    if sys.argv[1:] == ["check"]:
        check()
    elif sys.argv[1:]:
        print("用法：init.py [check]", file=sys.stderr)
        sys.exit(2)
    else:
        filled = filled_upstreams()
        register_credentials(filled)
        register_models(filled)
        register_keys()


if __name__ == "__main__":
    main()
