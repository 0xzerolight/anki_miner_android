"""The Japanese engine parses Android's adapted tokens exactly as it parses fugashi's.

Desktop tags with fugashi, whose token feature is the namedtuple ``UnidicFeatures26``.
The engine rewrites a token with ``feature._replace`` and skips one whose feature
lacks it (a test double's ``SimpleNamespace``), so a device token shaped differently
from fugashi's switches those passes off with no error. The runtime lane has no
fugashi, so each line is tagged from recorded fugashi + unidic_lite parses
(``fixtures/ja_recorded_parses.json``) twice: as fugashi nodes, with the feature type
fugashi itself declared when the parses were recorded, and as the device tags,
through the wire records and ``tokenizer_contract.adapt_tokens``. Both parses must
give the same words, readings and sentences.
"""

from __future__ import annotations

import json
from collections import namedtuple
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import pytest
from test_mining_languages import _compose, _japanese_config, _RecordedUniDic

pytest.importorskip("pysubs2", reason="runtime dependency lane: the parser imports the profile registry")

_FIXTURE = Path(__file__).resolve().parent / "fixtures" / "ja_recorded_parses.json"


@pytest.fixture(autouse=True)
def _bootstrap(initialized_bridge_home: Path) -> None:
    del initialized_bridge_home


# The golden v2 tokenizer corpus, then lines that reach the passes rewriting a
# token with ``_replace``: reading by context (日本, 明日, 何), 表, 抱く, a
# contracted adjective, an adjective-stem cry and the spoken ない, then the
# retag pass (pre-noun あの, a spaced prefix, 自|分ち, か+なっ, 行けよ, いい).
_LINES = (
    "奴を殺る。",
    "人生を賭ける。",
    "彼は急に走り出した。",
    "秩序を保てる。",
    "今なら見れる。",
    "この状態で良かれ。",
    "彼を信じる。",
    "猫𠮟𠮟𠮟犬",
    "来年は日本へ行きたい",
    "明日は雨だ",
    "何ですか",
    "表へ出ろ",
    "あの女が来た",
    "やべー",
    "熱っ",
    "才能ねえし",
    "彼女を抱いた",
    "お父さんが来た",
    "今 駅にいる",
    "自分ちに来い",
    "なんとかなった",
    "行けよ",
    "どうだっていい",
)


class _FugashiShapedTagger:
    """Desktop's tagger output for the recorded parses: fugashi's node attributes and feature type."""

    def __init__(self, backend: _RecordedUniDic) -> None:
        declared = json.loads(_FIXTURE.read_text(encoding="utf-8"))["fugashi_feature"]
        self._feature = namedtuple(declared["name"], declared["fields"])
        self._backend = backend

    def __call__(self, text: str) -> list[SimpleNamespace]:
        encoded = text.encode("utf-8")
        nodes = []
        previous_end = 0
        for record in self._backend.tokenize(text):
            nodes.append(
                SimpleNamespace(
                    surface=encoded[record.byte_start : record.byte_end].decode("utf-8"),
                    white_space=encoded[previous_end : record.byte_start].decode("utf-8"),
                    feature=self._feature(*record.features),
                    length=record.byte_end - record.byte_start,
                    rlength=record.raw_length,
                    posid=record.pos_id,
                    char_type=record.char_type,
                    stat=record.status,
                    is_unk=record.status == 1,
                )
            )
            previous_end = record.byte_end
        return nodes


def _words(monkeypatch: pytest.MonkeyPatch, tmp_path: Path, tagger: Any) -> list[tuple[object, ...]]:
    """Every word the bridge's ja parser mines from ``_LINES``, with its readings and sentences."""
    import anki_miner.services.subtitle_parser as subtitle_parser
    from anki_miner.models.reading import ReadingUnit
    from anki_miner.services.tagger import LockedTagger

    locked = LockedTagger(tagger)
    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: locked)
    parser = _compose(monkeypatch, _japanese_config(tmp_path))["subtitle_parser"]
    units = [ReadingUnit(text=line, index=index, location_label=str(index)) for index, line in enumerate(_LINES)]
    words, _line_index, _counts = parser.parse_text_units(units, want_line_index=False)
    return [
        (
            word.mined_form,
            word.lemma,
            word.reading,
            word.expression_reading,
            word.expression_furigana,
            word.sentence,
            word.sentence_reading,
            word.sentence_furigana,
            word.sentence_furigana_bolded,
            word.surface_start,
            word.surface_end,
            word.highlight_end,
        )
        for word in words
    ]


def test_android_tokens_parse_as_fugashis_do(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    from android_bridge.tokenizer_contract import UNIDIC_FEATURE_FIELDS, TaggerAdapter

    backend = _RecordedUniDic()
    declared = json.loads(_FIXTURE.read_text(encoding="utf-8"))["fugashi_feature"]
    assert tuple(declared["fields"]) == UNIDIC_FEATURE_FIELDS

    desktop = _words(monkeypatch, tmp_path, _FugashiShapedTagger(backend))
    device = _words(monkeypatch, tmp_path, TaggerAdapter(backend))

    assert backend.missing == []
    assert len(desktop) > len(_LINES)
    assert device == desktop
