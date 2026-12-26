"""Unit tests for manga translation post-processing and Sakura patches."""

from __future__ import annotations

import pytest

from app.engines.mit_engine import patch_mask_refinement, patch_sakura_translator
from app.engines.postprocess import postprocess_manga_translation


@pytest.mark.parametrize(
    ("src", "dst", "expected"),
    [
        ("こんにちは。", "你好。", "你好"),
        ("本当ですか？", "真的吗？", "真的吗？"),
        ("すごい！", "太棒了！", "太棒了！"),
        ("それは……", "那个……", "那个……"),
        ("待って〜", "等等～", "等等～"),
        ("うそ~", "骗人~", "骗人~"),
        ("まさか—", "难道—", "难道—"),
        ("。", "。", "。"),
        ("你好。我是小明。", "你好。我是小明。", "你好。我是小明"),
    ],
)
def test_trailing_period_stripping(src: str, dst: str, expected: str) -> None:
    assert postprocess_manga_translation(src, dst) == expected


@pytest.mark.parametrize(
    ("src", "dst", "expected"),
    [
        ("それは・・・", "那个・・・", "那个……"),
        ("えっ･･･", "哎･･･", "哎……"),
        ("ちょっと...", "等一下...", "等一下……"),
        ("何だって!?", "你说什么!?", "你说什么！？"),
        ("本当?!", "真的?!", "真的？！"),
        ("嘘だろ!!", "不会吧!!", "不会吧！！"),
        ("えっ??", "哎??", "哎？？"),
        ("泽村・英梨々", "泽村・英梨梨", "泽村・英梨梨"),
        ("  你好   世界  ", "  你好   世界  ", "你好 世界"),
        ("あ\nい", "  第一行 \r\n\r\n 第二行  ", "第一行\n第二行"),
    ],
)
def test_punctuation_and_whitespace_normalization(src: str, dst: str, expected: str) -> None:
    assert postprocess_manga_translation(src, dst) == expected


@pytest.mark.parametrize(
    ("src", "dst", "expected"),
    [
        ("はっ", "哦。", "哈…"),
        ("はぁ…", "喂。", "哈…"),
        ("はあ", "嗯。", "哈…"),
        ("あっ", "哦。", "啊…"),
        ("んっ", "哦。", "嗯…"),
        ("んぅ…", "哦。", "嗯…"),
        ("ふっ", "哦。", "呼…"),
        ("くっ", "哦。", "唔…"),
        ("ひっ", "哦。", "嘻…"),
        ("はっ！", "哦。", "哈！"),
        ("はっ、はっ", "哦。", "哈…哈…"),
        ("ふっ", "哼。", "哼"),
        ("はぁ、疲れた。", "哦，好累。", "哦，好累"),
        ("春に似てるってことだよ", "我是说你和春很像。", "我是说你和春很像"),
    ],
)
def test_gasp_bubble_handling(src: str, dst: str, expected: str) -> None:
    assert postprocess_manga_translation(src, dst) == expected


def test_enlarge_small_kana_patch_idempotent() -> None:
    mit_sakura = pytest.importorskip("manga_translator.translators.sakura")
    sakura_cls = mit_sakura.SakuraTranslator

    patch_sakura_translator(mit_sakura, preserve_small_kana=True, postprocess_text=True)
    first_fn = sakura_cls.enlarge_small_kana
    first_wrap = sakura_cls._translate

    patch_sakura_translator(mit_sakura, preserve_small_kana=True, postprocess_text=True)
    assert sakura_cls.enlarge_small_kana is first_fn
    assert sakura_cls._translate is first_wrap

    assert sakura_cls.enlarge_small_kana("ちょ…春！エッチ僕ってはっ") == "ちょ…春！エッチ僕ってはっ"


def test_sakura_dict_comment_only_no_recursion(tmp_path) -> None:
    import logging

    mit_sakura = pytest.importorskip("manga_translator.translators.sakura")
    patch_sakura_translator(mit_sakura, preserve_small_kana=True, postprocess_text=True)

    dict_file = tmp_path / "sakura_dict.txt"
    dict_file.write_text(
        "// comment\n# hash comment\n\n// わたりん->渡伦 #男主昵称\n",
        encoding="utf-8",
    )
    sd = mit_sakura.SakuraDict(str(dict_file), logging.getLogger("test"), "0.10")
    assert sd.get_dict_str() == ""

    dict_file.write_text(
        "// header\n# hash comment\nわたりん->渡伦 #男主昵称\n春->春\n",
        encoding="utf-8",
    )
    sd2 = mit_sakura.SakuraDict(str(dict_file), logging.getLogger("test"), "0.10")
    assert sd2.get_dict_str() == "わたりん->渡伦 #男主昵称\n春->春"


def test_sakura_v2_user_only_prompt_and_think_strip() -> None:
    import asyncio
    from types import SimpleNamespace

    from app.engines.mit_engine import patch_mask_refinement, patch_sakura_translator

    captured: list[list[dict[str, str]]] = []

    class FakeCompletions:
        async def create(self, **kwargs):
            captured.append(kwargs["messages"])
            return SimpleNamespace(
                choices=[
                    SimpleNamespace(
                        message=SimpleNamespace(content="<think>check</think>你好世界"),
                    )
                ]
            )

    class FakeDict:
        def __init__(self, text: str) -> None:
            self._text = text

        def get_dict_str(self) -> str:
            return self._text

    class FakeTranslator:
        enlarge_small_kana = staticmethod(lambda text, ignore="": text)

        async def _translate(self, from_lang, to_lang, queries):
            return queries

        async def _request_translation(self, input_text_list):
            return "legacy"

    fake_module = SimpleNamespace(SAKURA_VERSION="2.0", SakuraTranslator=FakeTranslator)
    patch_sakura_translator(fake_module, preserve_small_kana=True, postprocess_text=True)

    inst = FakeTranslator()
    inst.client = SimpleNamespace(chat=SimpleNamespace(completions=FakeCompletions()))
    inst.temperature = 0.1
    inst.top_p = 0.3
    inst.frequency_penalty = 0.05

    # Case 1: with non-empty glossary -> single user message, no system prompt.
    inst.sakura_dict = FakeDict("アルト->阿尔托 #人名")
    out1 = asyncio.run(inst._request_translation(["おはよう"]))
    assert out1 == "你好世界"
    assert len(captured[0]) == 1
    assert captured[0][0]["role"] == "user"
    assert "根据以下术语表（可以为空）：\nアルト->阿尔托 #人名\n将下面的日文文本根据对应关系和备注翻译成中文：おはよう" == captured[0][0]["content"]

    # Case 2: with empty glossary -> clean v2.0 prompt without glossary header.
    inst.sakura_dict = FakeDict("")
    out2 = asyncio.run(inst._request_translation(["こんばんは"]))
    assert out2 == "你好世界"
    assert len(captured[1]) == 1
    assert captured[1][0]["role"] == "user"
    assert captured[1][0]["content"] == "将下面的日文文本翻译成中文：こんばんは"


def test_patch_mask_refinement_fills_textline_polygons_idempotent() -> None:
    import asyncio
    from types import SimpleNamespace

    import numpy as np

    async def _orig_dispatch(text_regions, raw_image, raw_mask, *args, **kwargs):
        return np.zeros((64, 64), dtype=np.uint8)

    fake_mod = SimpleNamespace(dispatch=_orig_dispatch)
    patch_mask_refinement(fake_mod)
    first_patched = fake_mod.dispatch
    patch_mask_refinement(fake_mod)
    assert fake_mod.dispatch is first_patched

    fake_region = SimpleNamespace(
        lines=[np.array([[10, 10], [30, 10], [30, 20], [10, 20]], dtype=np.float32)]
    )
    mask = asyncio.run(fake_mod.dispatch([fake_region], None, None))
    assert mask.shape == (64, 64)
    # Interior of the textline polygon must be solidly masked (255) for LaMa erasure.
    assert int(mask[15, 20]) == 255
    assert int(mask[12, 12]) == 255
    # Pixels far outside the textline must remain untouched (0).
    assert int(mask[55, 55]) == 0

