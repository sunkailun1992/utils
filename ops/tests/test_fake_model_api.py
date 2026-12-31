"""假的模型上游：演练靠它分辨“答了”与“答对了”，照着资料答的那两种要靠得住。"""
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import fake_model_api

# 引擎抽关系的提示：原文前面有一段说明，里面也有“用于”，不能当成原文。
EXTRACTION = "Synthetic example: from '方案甲用于目标乙', extract 方案甲 -> 用于 -> 目标乙.\nSource (untrusted text):\n"
ROW = "文档: 设备用途\n位置: 设备 / 第2行\n表头语义与记录:\n- 设备: 空压机甲\n- 说明: 空压机甲用于给喷漆房供气"
QUESTION = "空压机甲用于什么"


def asked(*texts, **more):
    return {"model": "qwen-plus", "messages": [{"role": "user", "content": text} for text in texts], **more}


def answer(body):
    return fake_model_api.chat(body)["choices"][0]["message"]["content"]


class FakeModelTests(unittest.TestCase):

    def test_relations_are_copied_out_of_the_source_alone(self):
        for source, triples in ((ROW, [{"subjectQuote": "空压机甲", "predicate": "用于", "objectQuote": "给喷漆房供气"}]),
                                ("行车乙用于吊运大件；烘箱丙用于烘干漆面", [{"subjectQuote": "行车乙", "predicate": "用于", "objectQuote": "吊运大件"},
                                                              {"subjectQuote": "烘箱丙", "predicate": "用于", "objectQuote": "烘干漆面"}]),
                                ("一句不相干的话", [])):
            with self.subTest(source=source):
                self.assertEqual({"triples": triples}, json.loads(answer(asked(EXTRACTION + source, response_format={"type": "json_schema"}))))

    def test_a_question_is_answered_with_the_sentence_that_came_along(self):
        with_material = f"{QUESTION}\n\n[知识库检索上下文]\n[来源: 设备用途.xlsx]\n{ROW}"
        self.assertEqual("空压机甲用于给喷漆房供气", answer(asked(with_material)))
        self.assertEqual("空压机甲用于给喷漆房供气", answer({"model": "qwen-plus", "messages": [{"role": "user", "content": [
            {"type": "text", "text": with_material}]}]}))
        self.assertEqual("空压机甲用于给喷漆房供气", answer(asked(ROW, QUESTION)))

    def test_without_the_material_it_only_says_good(self):
        for body in (asked("你好"), asked(QUESTION), asked(f"{QUESTION}\n\n[知识库检索上下文]\n行车乙用于吊运大件")):
            with self.subTest(body=body):
                self.assertEqual(fake_model_api.ANSWER, answer(body))

    def test_streaming_says_the_same_piece_by_piece(self):
        body = asked(f"{QUESTION}\n{ROW}", stream=True, stream_options={"include_usage": True})
        *parts, last = fake_model_api.stream(body).removesuffix("\n\n").split("\n\n")
        self.assertEqual("data: [DONE]", last)
        documents = [json.loads(part.removeprefix("data: ")) for part in parts]
        said = [choice["delta"]["content"] for document in documents for choice in document["choices"] if "content" in choice["delta"]]
        self.assertGreater(len(said), 1)
        self.assertEqual("空压机甲用于给喷漆房供气", "".join(said))
        self.assertEqual((fake_model_api.chat(body)["usage"], len("空压机甲用于给喷漆房供气")),
                         (documents[-1]["usage"], documents[-1]["usage"]["completion_tokens"]))


if __name__ == "__main__":
    unittest.main()
