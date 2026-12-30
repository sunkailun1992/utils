#!/usr/bin/env python3
"""假的模型上游：在用例与流水线的演练里站在千问、DeepSeek 的位置。只用标准库，不联网。

    python3 ops/tests/fake_model_api.py --port 18181 --key-file <文件>

接口照 OpenAI 兼容的那一套：/v1/chat/completions（含流式）、/v1/embeddings、/v1/reranks；密钥不对回 401。
同样的输入总是同样的回答：向量与相关度都由文字本身算出，共有的字词越多越像，检索该命中哪一段可以预先知道。
"""
import argparse
import hashlib
import http.server
import json
import math
from pathlib import Path

ANSWER = "好"


def pairs(text):
    """相邻两个字的组合；比单个字更能分出两段话说的是不是一件事。"""
    text = "".join(text.split())
    return [text[index:index + 2] for index in range(max(len(text) - 1, 1))]


def embedding(text, dimensions=1024):
    """每个组合按散列落到一维上，再归一。"""
    vector = [0.0] * dimensions
    for pair in pairs(text):
        vector[int.from_bytes(hashlib.sha256(pair.encode("utf-8")).digest()[:4], "big") % dimensions] += 1
    length = math.sqrt(sum(value * value for value in vector))
    return [value / length for value in vector]


def relevance(query, document):
    """问题里的组合有几成出现在这段文字里。"""
    wanted = set(pairs(query))
    return len(wanted & set(pairs(document))) / len(wanted)


def usage(*texts):
    count = sum(len(text) for text in texts)
    return {"prompt_tokens": count, "completion_tokens": len(ANSWER), "total_tokens": count + len(ANSWER)}


def chat(body):
    return {"id": "chatcmpl-fake", "object": "chat.completion", "created": 0, "model": body["model"],
            "choices": [{"index": 0, "message": {"role": "assistant", "content": ANSWER}, "finish_reason": "stop"}],
            "usage": usage(*(str(message.get("content") or "") for message in body["messages"]))}


def embeddings(body):
    texts = [body["input"]] if isinstance(body["input"], str) else body["input"]
    return {"object": "list", "model": body["model"], "usage": usage(*texts),
            "data": [{"object": "embedding", "index": index, "embedding": embedding(text, body.get("dimensions") or 1024)}
                     for index, text in enumerate(texts)]}


def reranks(body):
    texts = [item if isinstance(item, str) else item["text"] for item in body["documents"]]
    scores = sorted(((relevance(body["query"], text), -index) for index, text in enumerate(texts)), reverse=True)
    return {"id": "rerank-fake", "object": "list", "model": body["model"], "usage": usage(body["query"], *texts),
            "results": [{"index": -index, "relevance_score": score, "document": {"text": texts[-index]}}
                        for score, index in scores[:body.get("top_n") or len(texts)]]}


def stream(body):
    """流式回答的各段，与 OpenAI 相同：正文、收尾、用量（要了才给）、[DONE]。"""
    whole = chat(body)
    common = {"id": whole["id"], "object": "chat.completion.chunk", "created": 0, "model": body["model"]}
    parts = [{"choices": [{"index": 0, "delta": {"role": "assistant", "content": ANSWER}, "finish_reason": None}]},
             {"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]}]
    if (body.get("stream_options") or {}).get("include_usage"):
        parts.append({"choices": [], "usage": whole["usage"]})
    lines = [json.dumps({**common, **part}, ensure_ascii=False) for part in parts] + ["[DONE]"]
    return "".join("data: " + line + "\n\n" for line in lines)


class ModelHandler(http.server.BaseHTTPRequestHandler):
    ROUTES = {"/v1/chat/completions": chat, "/v1/embeddings": embeddings, "/v1/reranks": reranks}
    server: "ModelServer"

    def do_POST(self):
        text = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if self.headers.get("Authorization") != "Bearer " + self.server.key:
            return self.answer(401, {"error": {"message": "invalid key", "type": "invalid_request_error", "code": "invalid_api_key"}})
        if self.path not in self.ROUTES:
            return self.answer(404, {"error": {"message": "unknown path"}})
        try:
            body = json.loads(text)
            if (self.path, body["model"]) in self.server.answers:
                return self.answer(200, self.server.answers[self.path, body["model"]])
            if self.path.endswith("/completions") and body.get("stream"):
                return self.answer(200, stream(body), "text/event-stream")
            return self.answer(200, self.ROUTES[self.path](body))
        except (ValueError, LookupError, TypeError) as error:
            return self.answer(400, {"error": {"message": "bad request: " + type(error).__name__}})

    def answer(self, status, document, kind="application/json"):
        data = (document if isinstance(document, str) else json.dumps(document, ensure_ascii=False)).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", kind + "; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, format, *arguments):
        if not self.server.quiet:
            super().log_message(format, *arguments)


class ModelServer(http.server.ThreadingHTTPServer):
    """answers：用例要某个模型答错时用，{(接口, 模型): 回什么}。"""
    daemon_threads = True

    def __init__(self, address, key, quiet=False):
        super().__init__(address, ModelHandler)
        self.key, self.quiet, self.answers = key, quiet, {}


def main():
    parser = argparse.ArgumentParser(description="假的模型上游")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--key-file", required=True, help="里面是它认的那把密钥；不从命令行给，免得留在进程列表里")
    arguments = parser.parse_args()
    ModelServer(("", arguments.port), Path(arguments.key_file).read_text(encoding="utf-8").strip()).serve_forever()


if __name__ == "__main__":
    main()
