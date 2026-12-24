"""A non-ja mining run is composed from its own profile, never from Japanese defaults.

Every site here was a silent break before the language layer: a Hebrew run built
the Japanese parser, filtered with the kana gate, keyed known words into
``known_words.db`` and fetched word audio with the Japanese candidate ladder, and
none of it raised. Hebrew is the probe language because it is data-free: its
tokenizer is a regex and its profile needs no download.

The profile registry cannot be imported on the host lane (it pulls in pysubs2),
so everything that builds a non-ja profile runs on the runtime lane only.
"""

from __future__ import annotations

import os
import threading
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import android_bridge.mining as mining
import pytest
from android_bridge.config_map import AndroidPaths, map_config_settings
from android_bridge.protocol import BridgeProtocolError


def _runtime_lane() -> None:
    pytest.importorskip("pysubs2", reason="runtime dependency lane")


@pytest.fixture(autouse=True)
def _bootstrap(initialized_bridge_home: Path) -> None:
    assert Path(os.environ["ANKI_MINER_HOME"]).resolve() == initialized_bridge_home.resolve()


def _hebrew_config(tmp_path: Path, **settings: object) -> object:
    paths = AndroidPaths(Path(os.environ["ANKI_MINER_HOME"]), tmp_path / "cache", tmp_path / "native")
    return map_config_settings({"language": "he", "anki_note_type": "Basic", **settings}, paths).engine_config


class _CapturedProcessor:
    def __init__(self, **kwargs: object) -> None:
        self.kwargs = kwargs


def _compose(monkeypatch: pytest.MonkeyPatch, config: object) -> dict[str, object]:
    import anki_miner.orchestration.episode_processor as episode_processor

    monkeypatch.setattr(episode_processor, "EpisodeProcessor", _CapturedProcessor)
    adapters = SimpleNamespace(
        presenter=SimpleNamespace(show_warning=lambda _message: None),
        cancel_event=threading.Event(),
    )
    processor = mining._build_processor(config, adapters, object())
    assert isinstance(processor, _CapturedProcessor)
    return processor.kwargs


# ---------------------------------------------------------------- run readiness


def test_a_hebrew_run_needs_neither_unidic_nor_the_japanese_tokenizer(
    monkeypatch: pytest.MonkeyPatch,
    initialized_bridge_home: Path,
) -> None:
    _runtime_lane()
    import android_bridge.unidic_resource as unidic_resource

    def unidic_required() -> None:
        raise AssertionError("a Hebrew run must not ask for UniDic")

    monkeypatch.setattr(unidic_resource, "require_registered_unidic", unidic_required)
    assert mining._ensure_runtime_ready({"language": "he"}) == initialized_bridge_home


def test_a_japanese_run_still_requires_unidic(monkeypatch: pytest.MonkeyPatch) -> None:
    import android_bridge.unidic_resource as unidic_resource

    def unidic_missing() -> None:
        raise BridgeProtocolError("unidic_not_registered", "missing")

    monkeypatch.setattr(unidic_resource, "require_registered_unidic", unidic_missing)
    for settings in ({}, {"language": "ja"}):
        with pytest.raises(BridgeProtocolError) as error:
            mining._ensure_runtime_ready(settings)
        assert error.value.code == "unidic_not_registered"


def test_a_run_in_a_language_waiting_for_its_data_is_refused_before_admission() -> None:
    _runtime_lane()
    with pytest.raises(BridgeProtocolError) as error:
        mining._ensure_runtime_ready({"language": "ar"})
    assert error.value.code == "language_unavailable"
    assert str(error.value) == "language_data_required"


def test_an_unvendored_language_is_refused_before_admission() -> None:
    _runtime_lane()
    with pytest.raises(BridgeProtocolError) as error:
        mining._ensure_runtime_ready({"language": "eo"})
    assert error.value.code == "unsupported_language"


def test_admitting_a_run_releases_every_other_languages_tagger(monkeypatch: pytest.MonkeyPatch) -> None:
    """Desktop S23: a switch evicts the outgoing engine; Android's switch only saves settings.

    So the run's admission is where the bridge lets the last language's engine go,
    or every language mined in the process would stay resident.
    """
    _runtime_lane()
    from anki_miner.languages import tagger_provider

    monkeypatch.setattr(tagger_provider, "_TAGGERS", {})
    tagger_provider.get_tagger("he")
    tagger_provider.get_tagger("id")

    mining._ensure_runtime_ready({"language": "id"})

    assert set(tagger_provider._TAGGERS) == {"id"}


# ---------------------------------------------------------------- composition


def test_hebrew_composition_threads_the_profile_through_every_service(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    _runtime_lane()
    from anki_miner.languages.registry import get_profile

    profile = get_profile("he")
    config = _hebrew_config(tmp_path, use_known_words_db=True)
    captured = _compose(monkeypatch, config)

    assert captured["profile"] is profile
    parser = captured["subtitle_parser"]
    # Built by the profile's own factory: the Japanese branch injects none of these.
    assert type(parser._mined_form_policy).__name__ == "HebrewMinedForm"
    assert type(parser._reading_support).__name__ == "HebrewReadingSupport"
    assert parser._normalize is not None
    assert parser._tagger_language == "he"
    word_filter = captured["word_filter"]
    assert word_filter._script is profile.script
    assert word_filter._dedup_fold is profile.dedup_fold
    assert word_filter._sentence_annotation is False
    assert captured["definition_service"]._lookup is profile.lookup
    known_words = captured["known_word_db"]
    assert known_words._db_path == initialized_bridge_home / "known_words.he.db"
    assert known_words._language == "he"
    assert (initialized_bridge_home / "known_words.he.db").is_file()
    assert captured["stats_service"].language == "he"


def test_hebrew_word_lists_read_with_the_profile_ladder_and_fold(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    _runtime_lane()
    from anki_miner.languages.registry import get_profile

    profile = get_profile("he")
    whitelist = tmp_path / "whitelist.txt"
    # cp1255 is the Windows Hebrew codepage: the ja/UTF-8 default rejects it.
    whitelist.write_bytes("ספר\n".encode("cp1255"))
    config = _hebrew_config(tmp_path, use_whitelist=True, whitelist_path=str(whitelist))
    service = _compose(monkeypatch, config)["word_list_service"]

    assert service._encodings == profile.import_encodings
    assert service._dedup_fold is profile.dedup_fold
    assert service._normalize is profile.normalize
    assert service._script_check is not None
    assert service.is_whitelisted("ספר")


def _japanese_config(tmp_path: Path, **settings: object) -> object:
    paths = AndroidPaths(Path(os.environ["ANKI_MINER_HOME"]), tmp_path / "cache", tmp_path / "native")
    return map_config_settings({"anki_note_type": "Lapis", **settings}, paths).engine_config


def test_a_japanese_word_list_entry_is_normalised_like_subtitle_text(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop ``create_services`` hands every language its normaliser: ｺｰﾋｰ must meet コーヒー.

    The parser folds width before a card front exists, so an NFC-only entry never
    matched the rescue, the whitelist partition or the blacklist. Japanese keeps
    the UTF-8 read (``import_decode_ladder``), never its cp932/euc_jp ladder.
    """
    _runtime_lane()
    import anki_miner.services.subtitle_parser as subtitle_parser

    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())
    whitelist = tmp_path / "whitelist.txt"
    whitelist.write_text("ｺｰﾋｰ\n", encoding="utf-8")
    config = _japanese_config(tmp_path, use_whitelist=True, whitelist_path=str(whitelist))
    service = _compose(monkeypatch, config)["word_list_service"]

    assert service.is_whitelisted("コーヒー")
    assert service._encodings == ("utf-8-sig",)
    assert service._script_check is None


@pytest.mark.parametrize(
    ("settings", "bypass", "rescues"),
    [
        ({"use_whitelist": True}, False, True),
        # A bypass run (desktop's Deck Builder) already includes everything.
        ({"use_whitelist": True}, True, False),
        # A loaded blacklist alone builds the service, but never the rescue.
        ({"use_whitelist": False, "use_blacklist": True}, False, False),
    ],
)
def test_the_parser_rescues_through_the_runs_whitelist_only(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    settings: dict[str, object],
    bypass: bool,
    rescues: bool,
) -> None:
    """Desktop R1: the parser's ``force_include`` is the active whitelist's own probe."""
    _runtime_lane()
    from dataclasses import replace

    import anki_miner.services.subtitle_parser as subtitle_parser

    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())
    word_list = tmp_path / "words.txt"
    word_list.write_text("太郎\n", encoding="utf-8")
    config = _japanese_config(tmp_path, whitelist_path=str(word_list), blacklist_path=str(word_list), **settings)
    captured = _compose(monkeypatch, replace(config, bypass_optional_filters=bypass))

    service = captured["word_list_service"]
    assert service is not None
    expected = service.is_whitelisted if rescues else None
    assert captured["subtitle_parser"]._force_include == expected


def test_the_parser_has_no_rescue_when_the_word_lists_fail_to_load(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    _runtime_lane()
    import anki_miner.services.subtitle_parser as subtitle_parser

    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())
    config = _japanese_config(tmp_path, use_whitelist=True, whitelist_path=str(tmp_path / "missing.txt"))
    captured = _compose(monkeypatch, config)

    assert captured["word_list_service"] is None
    assert captured["subtitle_parser"]._force_include is None


class _DefinedEverywhere:
    """An offline dictionary that defines every term, so phase 2's integrity gate passes."""

    def __init__(self, config: object, **_kwargs: object) -> None:
        del config

    def has_usable_offline_provider(self) -> bool:
        return True

    def has_offline_definitions(self, terms: list[str]) -> dict[str, bool]:
        return dict.fromkeys(terms, True)

    def offline_deinflection_terms_exist(self, terms: list[str]) -> set[str]:
        del terms
        return set()

    def offline_term_identities(self, pairs: list[tuple[str, str]]) -> dict[object, object]:
        del pairs
        return {}

    def clear_run_cache(self) -> None:
        pass

    def close(self) -> None:
        pass


def _tagger_token(surface: str, pos1: str, pos2: str) -> object:
    """A fugashi-shaped token for the real Japanese parser under a stub tagger."""
    from unittest.mock import MagicMock

    token = MagicMock()
    token.surface = surface
    token.feature.pos1 = pos1
    token.feature.pos2 = pos2
    token.feature.lemma = surface
    token.feature.kana = surface
    token.feature.orthBase = surface
    token.feature.lForm = None
    token.feature.kanaBase = None
    token.feature.cForm = None
    return token


def test_a_whitelisted_hiragana_word_reaches_curation_past_the_script_filter(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """R1 end to end through the bridge's own composition.

    A pure-hiragana adjective fails the Japanese kana gate at parse, and with no
    indexed dictionary nothing recovers it. The whitelist rescues it there, and
    phase 2 force-includes it past "exclude hiragana-only words".
    """
    _runtime_lane()
    from dataclasses import replace

    import anki_miner.services.definition_service as definition_service
    import anki_miner.services.subtitle_parser as subtitle_parser
    from anki_miner.presenters import NullPresenter

    tokens = [_tagger_token("すごい", "形容詞", "一般"), _tagger_token("ね", "助詞", "終助詞")]
    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: lambda _text: list(tokens))
    monkeypatch.setattr(definition_service, "DefinitionService", _DefinedEverywhere)
    whitelist = tmp_path / "whitelist.txt"
    whitelist.write_text("すごい\n", encoding="utf-8")
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text("1\n00:00:01,000 --> 00:00:02,000\nすごいね\n", encoding="utf-8")
    config = _japanese_config(
        tmp_path,
        use_whitelist=True,
        whitelist_path=str(whitelist),
        exclude_hiragana_only_words=True,
    )
    # No indexed chain entry: kana recovery (its attestation probe) stays off, so
    # only the rescue can keep the word.
    config = replace(config, dictionary_chain=(), include_known_words=True)
    adapters = SimpleNamespace(presenter=NullPresenter(), cancel_event=threading.Event())
    anki = SimpleNamespace(verify_card_target=lambda: None)
    processor = mining._build_processor(config, adapters, anki)
    curated: list[str] = []

    def curate(words: list[object]) -> None:
        curated.extend(word.mined_form for word in words)
        return None  # cancel: phases 3-5 never run

    try:
        processor.process_episode(tmp_path / "episode.mkv", subtitle, curation_callback=curate)
    finally:
        processor.close()

    assert curated == ["すごい"]


class _AttestedEverywhere(_DefinedEverywhere):
    """An indexed chain that attests every term, so kana recovery's probe answers yes."""

    def ensure_loaded(self) -> bool:
        return True

    def offline_terms_exist(self, terms: list[str]) -> set[str]:
        del terms
        return set()

    def offline_term_readings(self, terms: list[str]) -> dict[str, list[str]]:
        del terms
        return {}

    def offline_term_commonness(self, terms: list[str]) -> None:
        del terms
        return None

    def offline_term_rows(self, terms: list[str]) -> dict[str, list[tuple[str, str]]]:
        del terms
        return {}


def _curated_japanese_run(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, cue: str, tokens: list[object]
) -> dict[str, str]:
    """Each word curation offers on a one-cue ja run through the bridge's composition, front to sentence."""
    words = _curated_japanese_words(monkeypatch, tmp_path, cue, tokens)
    return {word.mined_form: word.sentence for word in words}


def _curated_japanese_words(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, cue: str, tokens: list[object], **settings: object
) -> list[Any]:
    """The words curation offers on a one-cue ja run through the bridge's composition."""
    from dataclasses import replace

    import anki_miner.services.definition_service as definition_service
    import anki_miner.services.subtitle_parser as subtitle_parser
    from anki_miner.presenters import NullPresenter

    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: lambda _text: list(tokens))
    monkeypatch.setattr(definition_service, "DefinitionService", _AttestedEverywhere)
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(f"1\n00:00:01,000 --> 00:00:02,000\n{cue}\n", encoding="utf-8")
    config = replace(_japanese_config(tmp_path, **settings), include_known_words=True)
    assert any(entry.kind == "indexed" and entry.enabled for entry in config.dictionary_chain)
    adapters = SimpleNamespace(presenter=NullPresenter(), cancel_event=threading.Event())
    processor = mining._build_processor(config, adapters, SimpleNamespace(verify_card_target=lambda: None))
    curated: list[Any] = []

    def curate(words: list[Any]) -> None:
        curated.extend(words)
        return None  # cancel: phases 3-5 never run

    try:
        processor.process_episode(tmp_path / "episode.mkv", subtitle, curation_callback=curate)
    finally:
        processor.close()
    return curated


def test_a_japanese_run_keeps_a_romaji_line_out_of_the_sentence(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop 4a7fa95d6: the ja parser's script gate drops a two-line cue's romaji line."""
    _runtime_lane()
    tokens = [_tagger_token("猫", "名詞", "普通名詞"), _tagger_token("だ", "助動詞", "*")]

    curated = _curated_japanese_run(monkeypatch, tmp_path, "猫だ\nneko da", tokens)

    assert curated == {"猫": "猫だ"}


def test_a_japanese_run_mines_a_kana_word_on_the_bundled_list(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop 016e62760: もう is a word; the kana list (an importlib.resources asset) says so."""
    _runtime_lane()
    tokens = [_tagger_token("もう", "副詞", "*"), _tagger_token("猫", "名詞", "普通名詞")]

    curated = _curated_japanese_run(monkeypatch, tmp_path, "もう猫", tokens)

    assert set(curated) == {"もう", "猫"}


def _counter_tokens() -> list[object]:
    """unidic's 4人来た: the numeral, the counter suffix, then the verb and its auxiliary."""
    four = _tagger_token("4", "名詞", "数詞")
    person = _tagger_token("人", "接尾辞", "名詞的")
    person.feature.pos3 = "助数詞"
    four.feature.pos3 = "*"
    return [four, person, _tagger_token("来る", "動詞", "非自立可能"), _tagger_token("た", "助動詞", "*")]


@pytest.mark.parametrize("on", [True, False], ids=["on", "off"])
def test_a_japanese_run_mines_a_number_with_its_counter_only_when_asked(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    on: bool,
) -> None:
    """Desktop 18a48fc62: the snapshot's mine_number_counters reaches the parser through config_map."""
    _runtime_lane()

    words = _curated_japanese_words(monkeypatch, tmp_path, "4人来る", _counter_tokens(), mine_number_counters=on)

    readings = {word.mined_form: word.expression_reading for word in words}
    if on:
        assert readings["4人"] == "よにん"
    else:
        assert "4人" not in readings


def test_a_japanese_run_never_mines_a_person_name(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Android maps no part-of-speech filter or mine_person_names: 固有名詞 stays excluded, so 佐藤 is no card."""
    _runtime_lane()
    sato = _tagger_token("佐藤", "名詞", "固有名詞")
    sato.feature.pos3 = "人名"
    sato.feature.pos4 = "姓"
    tokens = [sato, _tagger_token("が", "助詞", "格助詞"), _tagger_token("来る", "動詞", "非自立可能")]

    words = _curated_japanese_words(monkeypatch, tmp_path, "佐藤が来る", tokens)

    assert "佐藤" not in {word.mined_form for word in words}
    assert "来る" in {word.mined_form for word in words}


class _RecordedUniDic:
    """Parses fugashi + unidic_lite made of each text, replayed as the Android tokenizer's records.

    ``fixtures/ja_recorded_parses.json`` holds ``tokenizer_contract.TokenRecord``
    rows per text; ``TaggerAdapter`` turns them into the same fugashi-shaped
    tokens the S1a backend gives the engine. A text with no recording is listed
    in ``missing`` and parses as one symbol, so a test names every text it lacks.
    """

    def __init__(self) -> None:
        import json

        from android_bridge.tokenizer_contract import UNIDIC_FEATURE_FIELDS, TokenRecord

        path = Path(__file__).resolve().parent / "fixtures" / "ja_recorded_parses.json"
        width = len(UNIDIC_FEATURE_FIELDS)
        self._parses = {
            text: tuple(TokenRecord(*row[:6], tuple(row[6]) + (None,) * (width - len(row[6]))) for row in rows)
            for text, rows in json.loads(path.read_text(encoding="utf-8"))["parses"].items()
        }
        self.missing: list[str] = []

    def tokenize(self, text: str) -> tuple[object, ...]:
        if text not in self._parses:
            from android_bridge.tokenizer_contract import MECAB_UNKNOWN_NODE, UNIDIC_FEATURE_FIELDS, TokenRecord

            self.missing.append(text)
            size = len(text.encode("utf-8"))
            features = ("補助記号", "一般") + (None,) * (len(UNIDIC_FEATURE_FIELDS) - 2)
            return (TokenRecord(0, size, size, 0, 0, MECAB_UNKNOWN_NODE, features),)
        return self._parses[text]


def _recorded_japanese_run(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, name: str, content: str, **settings: object
) -> tuple[list[Any], _RecordedUniDic]:
    """Each word curation offers on a ja run over ``content``, tagged by recorded UniDic parses.

    The tagger is wrapped in the engine's own ``LockedTagger``, as Android's
    shared tagger is, so the parse takes the same batch-or-line path it takes on
    a device.
    """
    from dataclasses import replace

    import anki_miner.services.definition_service as definition_service
    import anki_miner.services.subtitle_parser as subtitle_parser
    from android_bridge.tokenizer_contract import TaggerAdapter
    from anki_miner.presenters import NullPresenter
    from anki_miner.services.tagger import LockedTagger

    backend = _RecordedUniDic()
    tagger = LockedTagger(TaggerAdapter(backend))
    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: tagger)
    monkeypatch.setattr(definition_service, "DefinitionService", _AttestedEverywhere)
    subtitle = tmp_path / name
    subtitle.write_text(content, encoding="utf-8")
    config = replace(_japanese_config(tmp_path, **settings), include_known_words=True)
    adapters = SimpleNamespace(presenter=NullPresenter(), cancel_event=threading.Event())
    processor = mining._build_processor(config, adapters, SimpleNamespace(verify_card_target=lambda: None))
    curated: list[Any] = []

    def curate(words: list[Any]) -> None:
        curated.extend(words)
        return None  # cancel: phases 3-5 never run

    try:
        processor.process_episode(tmp_path / "episode.mkv", subtitle, curation_callback=curate)
    finally:
        processor.close()
    return curated, backend


def _srt(*cues: str) -> str:
    return "".join(
        f"{index}\n00:00:{2 * index:02d},000 --> 00:00:{2 * index + 1:02d},000\n{cue}\n\n"
        for index, cue in enumerate(cues, start=1)
    )


def test_a_japanese_run_mines_neither_a_sound_label_nor_a_chinese_credit_line(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop cd2abcf5b and 58c87cc64: ja's parser strips 〔…〕 sound labels and never tags a Chinese line."""
    _runtime_lane()

    words, backend = _recorded_japanese_run(
        monkeypatch, tmp_path, "episode.srt", _srt("〔ドアの開く音〕\n猫だ", "翻译：字幕组")
    )

    assert backend.missing == []
    assert {word.mined_form: word.sentence for word in words} == {"猫": "猫だ"}


_ASS_HEADER = """\
[Script Info]
ScriptType: v4.00+

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, \
Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, \
MarginV, Encoding
Style: Dial-JP,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,2,2,10,10,10,1
Style: Dial-CH,Arial,20,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,2,8,10,10,10,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
"""


def test_a_japanese_run_skips_the_chinese_style_of_a_bilingual_ass_file_whole(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop dfac94217: 中国人 holds no simplified character, but its style is the file's Chinese one."""
    _runtime_lane()
    chinese = ["这是什么", "我们走吧", "你说什么", "谢谢你", "没关系", "对不起", "中国人", "明白", "不要", "当然"]
    events = ["Dialogue: 0,0:00:01.00,0:00:02.00,Dial-JP,,0,0,0,,猫だ"]
    events += [
        f"Dialogue: 0,0:00:{2 * index + 3:02d}.00,0:00:{2 * index + 4:02d}.00,Dial-CH,,0,0,0,,{line}"
        for index, line in enumerate(chinese)
    ]

    words, backend = _recorded_japanese_run(
        monkeypatch, tmp_path, "episode.ass", _ASS_HEADER + "\n".join(events) + "\n"
    )

    assert backend.missing == []
    assert {word.mined_form for word in words} == {"猫"}


def test_a_japanese_run_reads_words_by_their_line_on_android_tokens(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop 6bec06679: 日本 before へ reads にほん and 明日 before は あした, not unidic's ニッポン and アス.

    The context reading rewrites the token with ``feature._replace``, so it runs
    only on a feature with fugashi's namedtuple protocol: the tokens
    ``adapt_tokens`` builds on the device must have it.
    """
    _runtime_lane()

    words, backend = _recorded_japanese_run(
        monkeypatch, tmp_path, "episode.srt", _srt("来年は日本へ行きたい", "明日は雨だ")
    )

    by_front = {word.mined_form: word for word in words}
    assert backend.missing == []
    assert by_front["来年"].sentence_furigana == "来年[らいねん]は 日本[にほん]へ 行[い]きたい"
    assert (by_front["明日"].expression_reading, by_front["明日"].sentence_furigana) == (
        "あした",
        "明日[あした]は 雨[あめ]だ",
    )


def test_the_japanese_parser_mines_no_piece_of_a_name(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    """Desktop 496a0d371: UniDic's name-forming 助 (雁|助) is no card; the ja parser alone runs the reject.

    Read off the parser the bridge composes: later in a run a name wordset can
    hide the piece anyway, so only the parse itself shows the seam.
    """
    _runtime_lane()
    import anki_miner.services.subtitle_parser as subtitle_parser
    from android_bridge.tokenizer_contract import TaggerAdapter
    from anki_miner.services.tagger import LockedTagger

    backend = _RecordedUniDic()
    tagger = LockedTagger(TaggerAdapter(backend))
    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: tagger)
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(_srt("父が雁助と会う"), encoding="utf-8")
    parser = _compose(monkeypatch, _japanese_config(tmp_path))["subtitle_parser"]

    fronts = [word.mined_form for word in parser.parse_subtitle_file(subtitle)]

    assert backend.missing == []
    assert fronts == ["父", "雁", "会う"]


def test_a_japanese_run_mines_yoriniyotte_as_one_word(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    """Desktop 1569ed92c: よりによって is on the kana word list, so the line does not card より and によって."""
    _runtime_lane()
    listed = {"によって", "よりによって"}
    monkeypatch.setattr(_AttestedEverywhere, "offline_terms_exist", lambda _self, terms: listed & set(terms))

    words, backend = _recorded_japanese_run(
        monkeypatch, tmp_path, "episode.srt", _srt("よりによって雨の日に来るとは")
    )

    fronts = {word.mined_form for word in words}
    assert backend.missing == []
    assert "よりによって" in fronts
    assert not {"より", "によって"} & fronts


@pytest.mark.parametrize(
    ("line", "misread", "mined"),
    [
        # Desktop f0ebb62da: UniDic reads the name ハク as the stem of the adjective ハクい.
        ("ハク様は川の向こうにいる", "ハクい", "川"),
        # Desktop caf1e8b8b: and あき as a form of the verb あく.
        ("今日あきちゃんに会った", "あく", "会う"),
    ],
)
def test_a_japanese_run_makes_no_card_of_a_name_before_a_name_suffix(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, line: str, misread: str, mined: str
) -> None:
    _runtime_lane()
    # The misread word is in the dictionary, so only the name rule keeps it off a card.
    monkeypatch.setattr(_AttestedEverywhere, "offline_terms_exist", lambda _self, terms: {misread} & set(terms))
    monkeypatch.setattr(
        _AttestedEverywhere,
        "offline_term_readings",
        lambda _self, terms: {term: [term] for term in terms if term == misread},
    )

    words, backend = _recorded_japanese_run(monkeypatch, tmp_path, "episode.srt", _srt(line))

    fronts = {word.mined_form for word in words}
    assert backend.missing == []
    assert misread not in fronts
    assert mined in fronts


@pytest.mark.parametrize(("max_unknown", "mined"), [(1, set()), (2, {"表", "出る"}), (3, {"表", "出る"})])
def test_a_line_with_two_unknown_words_cards_both_from_i_plus_two(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, max_unknown: int, mined: set[str]
) -> None:
    _runtime_lane()

    words, backend = _recorded_japanese_run(
        monkeypatch,
        tmp_path,
        "episode.srt",
        _srt("表へ出ろ"),
        use_i_plus_one_filter=True,
        sentence_rule_max_unknown=max_unknown,
    )

    assert backend.missing == []
    assert {word.mined_form for word in words} == mined


def test_a_line_expanded_sentence_keeps_the_parsers_corrected_furigana(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop db3be21e8: the expansion reads the parser's display stream, so お父さん stays とう, not ちち."""
    _runtime_lane()
    from dataclasses import replace

    import anki_miner.services.definition_service as definition_service
    import anki_miner.services.subtitle_parser as subtitle_parser
    from android_bridge.tokenizer_contract import TaggerAdapter
    from anki_miner.presenters import NullPresenter
    from anki_miner.services.tagger import LockedTagger

    backend = _RecordedUniDic()
    tagger = LockedTagger(TaggerAdapter(backend))
    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: tagger)
    monkeypatch.setattr(definition_service, "DefinitionService", _AttestedEverywhere)
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(_srt("ちょっと待って", "お父さんが来た"), encoding="utf-8")
    config = _japanese_config(tmp_path, bold_target_in_sentence=True)
    adapters = SimpleNamespace(presenter=NullPresenter(), cancel_event=threading.Event())
    processor = mining._build_processor(config, adapters, SimpleNamespace(verify_card_target=lambda: None))
    try:
        parser = processor.subtitle_parser
        word = next(word for word in parser.parse_subtitle_file(subtitle) if word.mined_form == "来る")
        expanded = processor.word_filter.expand_word_lines(
            replace(word, line_expansion=(1, 0)), parser.parse_raw_entries(subtitle)
        )
    finally:
        processor.close()

    assert backend.missing == []
    assert word.sentence_furigana == "お 父[とう]さんが 来[き]た"
    assert expanded.sentence_furigana == "ちょっと 待[ま]って お 父[とう]さんが 来[き]た"
    assert expanded.sentence_furigana_bolded.endswith("お 父[とう]さんが<b> 来[き]た</b>")


def test_the_translation_preview_keeps_a_line_the_script_gate_drops(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    """Desktop 5b770c92a: a translation track is another language, so ja's other-script gate skips it."""
    _runtime_lane()
    import anki_miner.services.subtitle_parser as subtitle_parser

    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())
    primary = tmp_path / "episode.srt"
    primary.write_text(_srt("猫だ"), encoding="utf-8")
    secondary = tmp_path / "translation.srt"
    secondary.write_text(_srt("猫だ！\nIt's a cat!"), encoding="utf-8")
    parser = _compose(monkeypatch, _japanese_config(tmp_path))["subtitle_parser"]
    request = SimpleNamespace(subtitle_path=primary, secondary_subtitle_path=secondary, secondary_subtitle_offset=0.0)
    preview = mining._SentencePreview(SimpleNamespace(subtitle_parser=parser), SimpleNamespace(), request)
    word = SimpleNamespace(line_expansion=(0, 0), start_time=2.0, end_time=3.0, sentence="猫だ")

    assert preview(word, default=True).translation == "猫だ！ It's a cat!"


def test_the_word_filter_holds_no_engine_the_parser_released(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    """Desktop b8f4ae41b: the filter reaches the engine through the parser, so S23's release frees it."""
    _runtime_lane()
    import gc
    import weakref

    from android_bridge.languages import release_other_taggers
    from anki_miner.languages import tagger_provider
    from anki_miner.presenters import NullPresenter

    monkeypatch.setattr(tagger_provider, "_TAGGERS", {})
    adapters = SimpleNamespace(presenter=NullPresenter(), cancel_event=threading.Event())
    processor = mining._build_processor(_hebrew_config(tmp_path), adapters, object())
    try:
        engine = weakref.ref(processor.subtitle_parser.tagger)
        processor.release_dictionary_resources()
        release_other_taggers("id")
        gc.collect()

        assert engine() is None
        # A reused processor re-acquires the engine through the parser.
        assert processor.word_filter.tagger is processor.subtitle_parser.tagger is not None
    finally:
        processor.close()


def test_japanese_composition_keeps_the_known_words_file_and_language(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    _runtime_lane()
    import anki_miner.services.subtitle_parser as subtitle_parser

    class JapaneseParser:
        # The S1a tagger needs an installed UniDic; the composition does not.
        def __init__(self, config: object, **lookups: object) -> None:
            self.tagger = object()

        def _tagger(self) -> object:
            return self.tagger

        def sentence_display_tokens(self, sentence: str) -> list[object]:
            return []

    monkeypatch.setattr(subtitle_parser, "SubtitleParserService", JapaneseParser)
    paths = AndroidPaths(initialized_bridge_home, tmp_path / "cache", tmp_path / "native")
    config = map_config_settings({"anki_note_type": "Lapis"}, paths).engine_config
    captured = _compose(monkeypatch, config)

    assert captured["known_word_db"]._db_path == initialized_bridge_home / "known_words.db"
    assert captured["known_word_db"]._language == "ja"
    assert captured["stats_service"].language == "ja"
    assert "profile" not in captured
    assert isinstance(captured["subtitle_parser"], JapaneseParser)
    assert captured["definition_service"]._lookup is None


# ---------------------------------------------------------------- expression audio ladder


class _RecordingPack:
    pack_id = "recording"

    def __init__(self) -> None:
        self.ladders: list[list[tuple[str, str]]] = []

    def fetch(self, mined_form: str, reading: str, cancelled_check: object = None) -> None:
        return None

    def fetch_candidates(self, candidates: list[tuple[str, str]], cancelled_check: object = None) -> None:
        self.ladders.append(list(candidates))
        return None


def test_the_chain_answers_candidates_for_with_the_profile_ladder() -> None:
    _runtime_lane()
    from anki_miner.languages.registry import get_profile
    from anki_miner.orchestration.audio_stage import _candidate_ladder

    profile = get_profile("he")
    chain = mining._ExpressionAudioSourceChain([], candidates=profile.audio.candidates)
    word = SimpleNamespace(mined_form="ספר", expression_reading="סֵפֶר")

    ladder = _candidate_ladder(chain, word)

    assert ladder == profile.audio.candidates(word)
    # The vocalised reading leads: the Hebrew ladder, not the kana one.
    assert ladder[0] == ("ספר", "סֵפֶר")


def test_a_hebrew_audio_stage_fetches_the_hebrew_ladder_end_to_end() -> None:
    """The engine's own AudioStage probes the chain's TYPE and feeds packs the profile ladder."""
    _runtime_lane()
    from anki_miner.languages.registry import get_profile
    from anki_miner.orchestration.audio_stage import _candidate_ladder

    pack = _RecordingPack()
    profile = get_profile("he")
    chain = mining._ExpressionAudioSourceChain([pack], candidates=profile.audio.candidates)
    word = SimpleNamespace(mined_form="ספר", expression_reading="סֵפֶר")

    assert chain.fetch_candidates(_candidate_ladder(chain, word)) is None
    assert pack.ladders == [profile.audio.candidates(word)]


def test_the_japanese_chain_keeps_the_engine_ladder() -> None:
    _runtime_lane()
    from anki_miner.services.audio_fetch_common import expression_audio_candidates

    chain = mining._ExpressionAudioSourceChain([])
    word = SimpleNamespace(mined_form="チップ", expression_reading="ちっぷ", lemma="チップ", lemma_reading="ちっぷ")
    assert chain.candidates_for(word) == expression_audio_candidates(word)


def test_the_built_chain_carries_the_active_profile_ladder(tmp_path: Path) -> None:
    _runtime_lane()
    from anki_miner.languages.registry import get_profile

    config = _hebrew_config(
        tmp_path,
        anki_fields={"expression_audio": "WordAudio"},
        expression_audio_chain=[{"kind": "pack", "pack_id": "absent-pack"}],
    )
    chain = mining._build_expression_audio_source_chain(config)
    assert chain is not None
    assert chain._candidates is get_profile("he").audio.candidates
    chain.close()


# ---------------------------------------------------------------- curation "mark known"


def _hebrew_word(surface: str) -> SimpleNamespace:
    return SimpleNamespace(
        surface=surface,
        lemma=surface,
        mined_form=surface,
        sentence=f"{surface}.",
        start_time=0.0,
        end_time=1.0,
        duration=1.0,
    )


def test_marked_known_words_land_in_the_run_languages_own_database(
    initialized_bridge_home: Path,
) -> None:
    """Desktop ``_mining_tab_base`` writes curation marks to the active language's file, keyed by its fold."""
    _runtime_lane()
    import json
    import sqlite3

    from android_bridge.jobs import JobRegistry, KnownWordsTarget
    from android_bridge.protocol import encode_message
    from anki_miner.languages.registry import get_profile

    db_path = initialized_bridge_home / "known_words.he.db"
    db_path.unlink(missing_ok=True)
    registry = JobRegistry()
    handle = registry.begin()
    emitted = threading.Event()
    request: dict[str, object] = {}
    returned: list[object] = []

    def emit(raw: str) -> None:
        request.update(json.loads(raw))
        emitted.set()

    pointed = "סֵפֶר"  # vocalised: the Hebrew fold strips the points
    thread = threading.Thread(
        target=lambda: returned.append(
            registry.await_curation(
                handle.run_id,
                [_hebrew_word(pointed), _hebrew_word("ילד")],
                emit,
                known_words_target=KnownWordsTarget(db_path, "he"),
            )
        )
    )
    thread.start()
    assert emitted.wait(1)
    payload = request["payload"]
    ids = [candidate["candidateId"] for candidate in payload["candidates"]]
    registry.resolve_curation(
        encode_message(
            "curation.response",
            {
                "runId": handle.run_id,
                "requestId": payload["requestId"],
                "selection": [{"candidateId": ids[1]}],
                "knownCandidateIds": [ids[0]],
            },
        )
    )
    thread.join(1)
    registry.finish(handle.run_id)

    rows = sqlite3.connect(db_path).execute("SELECT lemma, source FROM known_words").fetchall()
    assert rows == [(get_profile("he").dedup_fold(pointed), "user")]
    db_path.unlink()


def test_the_run_hands_curation_its_languages_known_words_target(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    _runtime_lane()
    from android_bridge.jobs import KnownWordsTarget

    config = _hebrew_config(tmp_path)
    assert mining._known_words_target(config) == KnownWordsTarget(initialized_bridge_home / "known_words.he.db", "he")


# ---------------------------------------------------------------- reading loader seams


def test_a_hebrew_novel_is_decoded_and_split_with_the_hebrew_seams(tmp_path: Path) -> None:
    """Desktop ``reading_queue_worker.load_reading_source``: the run's ladder, rules and parser seams."""
    _runtime_lane()
    import android_bridge.reading_mining as reading_mining
    from android_bridge.protocol import encode_message

    job = tmp_path / "reading-job-v1-a"
    job.mkdir()
    source = job / "book.txt"
    # cp1255, the Windows Hebrew codepage: not UTF-8, so only the Hebrew ladder decodes it.
    source.write_bytes("הילד קרא ספר. הוא אהב אותו.".encode("cp1255"))
    request = reading_mining._parse_request(
        encode_message(
            "mining.reading.run",
            {
                "sourceKind": "txt",
                "sourcePath": str(source),
                "imageArchivePath": None,
                "seriesName": None,
                "stagingRoot": str(tmp_path),
                "cacheDir": str(tmp_path),
                "nativeLibraryDir": "/native",
                "configSnapshot": {"settings": {"language": "he", "anki_note_type": "Basic"}},
            },
        )
    )
    config = _hebrew_config(tmp_path)
    loader_kwargs = reading_mining._reading_loader_kwargs(config, "txt")

    from anki_miner.languages.registry import get_profile

    profile = get_profile("he")
    assert loader_kwargs["encodings"] == profile.import_encodings
    assert loader_kwargs["rules"] is profile.sentence_rules
    assert loader_kwargs["normalize"] is profile.normalize

    document = reading_mining._load_document(request, lambda: False, loader_kwargs=loader_kwargs)
    assert [unit.text for unit in document.units] == ["הילד קרא ספר.", "הוא אהב אותו."]


def test_a_japanese_reading_run_passes_only_its_parsers_line_gate(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    """Desktop ``load_reading_source`` hands the loader the ja parser's line gate.

    The gate is the parser's own (4a7fa95d6, 58c87cc64): a romaji line and a
    Chinese line of a two-line cue both go. A volume keeps the loader's own
    manga-ocr block gate instead.
    """
    _runtime_lane()
    import android_bridge.reading_mining as reading_mining
    import anki_miner.services.subtitle_parser as subtitle_parser

    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())
    config = _japanese_config(tmp_path)
    for source_kind in ("txt", "text", "epub"):
        kwargs = reading_mining._reading_loader_kwargs(config, source_kind)
        assert set(kwargs) == {"has_target_script"}, source_kind
        gate = kwargs["has_target_script"]
        assert (gate("猫だ"), gate("neko da"), gate("这是中文字幕")) == (True, False, False), source_kind
    assert reading_mining._reading_loader_kwargs(config, "mokuro") == {}


def _language_config(tmp_path: Path, language: str) -> object:
    paths = AndroidPaths(Path(os.environ["ANKI_MINER_HOME"]), tmp_path / "cache", tmp_path / "native")
    return map_config_settings({"language": language, "anki_note_type": "Basic"}, paths).engine_config


def test_a_mokuro_volume_is_gated_on_the_mining_languages_script(tmp_path: Path) -> None:
    """Desktop ``load_reading_source``: a volume's blocks pass the language's script gate.

    Indonesian's parser keeps every line (no bilingual-cue gate), the case where
    the loader otherwise falls back to its Japanese block check. Indonesian now
    offers Manga OCR through a recogniser (``ocr_recognizer``) that reads its own
    script; only manga-ocr's own language keeps the loader's gate (German, which
    needs its model, is proven in ``languages/test_de.py``). Only the mokuro kind
    changes; an EPUB keeps the parser's seams.
    """
    _runtime_lane()
    import android_bridge.reading_mining as reading_mining
    from anki_miner.languages.registry import get_profile

    profile = get_profile("id")
    assert "manga_ocr" in profile.capabilities and profile.ocr_recognizer
    config = _language_config(tmp_path, "id")
    mokuro = reading_mining._reading_loader_kwargs(config, "mokuro")
    epub = reading_mining._reading_loader_kwargs(config, "epub")

    assert mokuro["has_target_script"] == profile.script.contains_target_script
    assert "has_target_script" not in epub
    assert {key: value for key, value in mokuro.items() if key != "has_target_script"} == epub


def _mokuro_request(tmp_path: Path, language: str, title: str, volume: str, blocks: list[object]) -> object:
    import json

    import android_bridge.reading_mining as reading_mining
    from android_bridge.protocol import encode_message

    job = tmp_path / "reading-job-v1-a"
    job.mkdir()
    source = job / "volume.mokuro"
    sidecar = {
        "version": "0.2.4",
        "title": title,
        "title_uuid": "title-fixture",
        "volume": volume,
        "volume_uuid": "volume-fixture",
        "pages": [{"version": "0.2.4", "img_width": 1, "img_height": 1, "img_path": "001.png", "blocks": blocks}],
    }
    source.write_text(json.dumps(sidecar, ensure_ascii=False), encoding="utf-8")
    return reading_mining._parse_request(
        encode_message(
            "mining.reading.run",
            {
                "sourceKind": "mokuro",
                "sourcePath": str(source),
                "imageArchivePath": None,
                "seriesName": None,
                "stagingRoot": str(tmp_path),
                "cacheDir": str(tmp_path),
                "nativeLibraryDir": "/native",
                "configSnapshot": {"settings": {"language": language, "anki_note_type": "Basic"}},
            },
        )
    )


def test_an_indonesian_mokuro_volume_yields_its_own_lines_and_drops_untouched_sfx(tmp_path: Path) -> None:
    _runtime_lane()
    import android_bridge.reading_mining as reading_mining

    blocks = [
        {"box": [1, 2, 30, 40], "lines": ["Saya suka", "kucing."]},
        # A translated volume's sound effect, left in Japanese.
        {"box": [5, 6, 35, 46], "lines": ["ドドド"]},
    ]
    request = _mokuro_request(tmp_path, "id", "Komik", "Jilid 1", blocks)
    loader_kwargs = reading_mining._reading_loader_kwargs(_language_config(tmp_path, "id"), "mokuro")

    document = reading_mining._load_document(request, lambda: False, loader_kwargs=loader_kwargs)

    # The balloon's OCR lines join with one space, as a space-delimited language's do.
    assert [unit.text for unit in document.units] == ["Saya suka kucing."]


@pytest.mark.parametrize("language", ["ja", "id"])
def test_a_subtitle_source_skips_non_dialogue_while_the_switch_resolves_on(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, language: str
) -> None:
    """Desktop ``load_reading_source``: F-08 reaches Reading's subtitle files as it reaches Video."""
    _runtime_lane()
    from dataclasses import replace

    import android_bridge.reading_mining as reading_mining
    import anki_miner.services.subtitle_parser as subtitle_parser

    # The loader's line gate is read off a parser built like the run's.
    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())

    config = _language_config(tmp_path, language)
    # Unset on Android until the setting lands, so the engine default decides.
    assert config.skip_opening_ending is True
    assert reading_mining._reading_loader_kwargs(config, "subtitle")["skip_non_dialogue"] is True
    for source_kind in ("txt", "text", "epub", "mokuro"):
        assert "skip_non_dialogue" not in reading_mining._reading_loader_kwargs(config, source_kind)

    switched_off = replace(config, skip_opening_ending=False)
    assert "skip_non_dialogue" not in reading_mining._reading_loader_kwargs(switched_off, "subtitle")


_ASS_WITH_AN_OPENING = """\
[Script Info]
ScriptType: v4.00+

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:01.00,0:00:03.00,OP,,0,0,0,,空に歌う
Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,猫を見る。
Dialogue: 0,0:00:07.00,0:00:09.00,Default,,0,0,0,,犬もいる。
"""


def test_a_japanese_subtitle_source_drops_its_opening_song(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    _runtime_lane()
    from dataclasses import replace

    import android_bridge.reading_mining as reading_mining
    import anki_miner.services.subtitle_parser as subtitle_parser
    from android_bridge.protocol import encode_message

    # The loader's line gate is read off a parser built like the run's.
    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())

    job = tmp_path / "reading-job-v1-a"
    job.mkdir()
    source = job / "episode.ass"
    source.write_text(_ASS_WITH_AN_OPENING, encoding="utf-8")
    request = reading_mining._parse_request(
        encode_message(
            "mining.reading.run",
            {
                "sourceKind": "subtitle",
                "sourcePath": str(source),
                "imageArchivePath": None,
                "seriesName": "Show",
                "stagingRoot": str(tmp_path),
                "cacheDir": str(tmp_path),
                "nativeLibraryDir": "/native",
                "configSnapshot": {"settings": {"anki_note_type": "Basic"}},
            },
        )
    )
    config = _language_config(tmp_path, "ja")

    skipped = reading_mining._load_document(
        request, lambda: False, loader_kwargs=reading_mining._reading_loader_kwargs(config, "subtitle")
    )
    kept = reading_mining._load_document(
        request,
        lambda: False,
        loader_kwargs=reading_mining._reading_loader_kwargs(replace(config, skip_opening_ending=False), "subtitle"),
    )

    assert [unit.text for unit in skipped.units] == ["猫を見る。", "犬もいる。"]
    assert [unit.text for unit in kept.units] == ["空に歌う", "猫を見る。", "犬もいる。"]


# ---------------------------------------------------------------- subtitle cues


_HEBREW_SRT = "1\n00:00:01,000 --> 00:00:02,500\nהילד קרא ספר.\n\n2\n00:00:04,000 --> 00:00:05,000\nשלום\n"


def _cues(payload: dict[str, object]) -> dict[str, object]:
    import json

    from android_bridge import boundary
    from android_bridge.protocol import encode_message

    return json.loads(boundary.dispatch(encode_message("subtitle.cues", payload)))


def test_the_japanese_cue_view_drops_a_chinese_line_and_a_sound_label(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    """Desktop 3de344645: the curator's cue text is cleaned as the ja run cleans it."""
    _runtime_lane()
    import anki_miner.services.subtitle_parser as subtitle_parser
    from android_bridge.languages import profile_parser

    monkeypatch.setattr(subtitle_parser, "get_shared_tagger", lambda: object())
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(_srt("猫だ\n这是中文字幕", "〔ドアの開く音〕\n待って"), encoding="utf-8")

    entries = profile_parser(_japanese_config(tmp_path)).parse_raw_entries(subtitle)

    assert [text for _start, _end, text in entries] == ["猫だ", "待って"]


def test_hebrew_workbench_cues_need_no_japanese_tokenizer(tmp_path: Path) -> None:
    """A ja display parser needs UniDic; a Hebrew user's cue view must not."""
    _runtime_lane()
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(_HEBREW_SRT, encoding="utf-8")

    hebrew = _cues({"runId": None, "subtitlePath": str(subtitle), "language": "he"})

    assert hebrew["type"] == "subtitle.cues.result", hebrew
    assert [cue["text"] for cue in hebrew["payload"]["cues"]] == ["הילד קרא ספר.", "שלום"]
    assert hebrew["payload"]["cues"][0]["start"] == 1.0


def test_workbench_cues_release_every_other_languages_tagger(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """The cue view builds its language's tagger, so it lets the last language's go first."""
    _runtime_lane()
    from anki_miner.languages import tagger_provider

    monkeypatch.setattr(tagger_provider, "_TAGGERS", {})
    tagger_provider.get_tagger("id")
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(_HEBREW_SRT, encoding="utf-8")

    hebrew = _cues({"runId": None, "subtitlePath": str(subtitle), "language": "he"})

    assert hebrew["type"] == "subtitle.cues.result", hebrew
    assert set(tagger_provider._TAGGERS) == {"he"}


def test_workbench_cues_refuse_an_unavailable_language(tmp_path: Path) -> None:
    _runtime_lane()
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(_HEBREW_SRT, encoding="utf-8")

    response = _cues({"runId": None, "subtitlePath": str(subtitle), "language": "eo"})

    assert response["payload"]["code"] == "unsupported_language"


def test_run_owned_cues_refuse_another_language(tmp_path: Path) -> None:
    _runtime_lane()
    from android_bridge.definitions import clear_run_dictionaries, register_run_dictionaries

    run_id = "run_" + "7" * 32
    subtitle = tmp_path / "episode.srt"
    subtitle.write_text(_HEBREW_SRT, encoding="utf-8")
    register_run_dictionaries(run_id, _hebrew_config(tmp_path))
    try:
        mismatched = _cues({"runId": run_id, "subtitlePath": str(subtitle), "language": "ja"})
        matched = _cues({"runId": run_id, "subtitlePath": str(subtitle), "language": "he"})
    finally:
        clear_run_dictionaries(run_id)

    assert mismatched["payload"]["code"] == "invalid_subtitle_cues_request"
    assert matched["type"] == "subtitle.cues.result"


# ---------------------------------------------------------------- audio track auto pick


def _streams() -> list[object]:
    import anki_miner.utils.audio_track_detector as detector

    def stream(index: int, tag: str, default: bool) -> object:
        return detector.AudioStream(
            global_index=index + 1,
            audio_index=index,
            language_tag=tag,
            title_tag=None,
            codec="aac",
            channels=2,
            is_default=default,
        )

    return [stream(0, "jpn", True), stream(1, "heb", False), stream(2, "iw", True)]


def _tracks(monkeypatch: pytest.MonkeyPatch, **extra: object) -> dict[str, object]:
    import json

    import anki_miner.utils.audio_track_detector as detector
    from android_bridge import boundary
    from android_bridge.protocol import encode_message

    monkeypatch.setattr(detector, "list_audio_streams", lambda *_args, **_kwargs: _streams())
    payload = {"videoPath": "/videos/ep1.mkv", "nativeLibraryDir": "/native", **extra}
    return json.loads(boundary.dispatch(encode_message("media.audiotracks", payload)))


def test_audio_track_auto_pick_follows_the_mining_language(monkeypatch: pytest.MonkeyPatch) -> None:
    _runtime_lane()
    # The default-disposition Hebrew track, tagged with the legacy "iw" code.
    assert _tracks(monkeypatch, language="he")["payload"]["autoAudioIndex"] == 2
    assert _tracks(monkeypatch, language="ja")["payload"]["autoAudioIndex"] == 0
    assert _tracks(monkeypatch)["payload"]["autoAudioIndex"] == 0
    assert _tracks(monkeypatch, language="th")["payload"]["autoAudioIndex"] is None


def test_audio_tracks_refuse_an_unavailable_language(monkeypatch: pytest.MonkeyPatch) -> None:
    _runtime_lane()
    response = _tracks(monkeypatch, language="eo")
    assert response["payload"]["code"] == "unsupported_language"


# ---------------------------------------------------------------- curation definition pane


def test_the_curation_pane_uses_the_run_languages_lookup_ladder(tmp_path: Path) -> None:
    _runtime_lane()
    from android_bridge import definitions
    from anki_miner.languages.registry import get_profile

    service = definitions._build_service(_hebrew_config(tmp_path))
    try:
        assert service._lookup is get_profile("he").lookup
    finally:
        service.close()


# ---------------------------------------------------------------- dictionary chain


def test_a_hebrew_indexed_chain_maps(tmp_path: Path) -> None:
    _runtime_lane()
    config = _hebrew_config(
        tmp_path,
        dictionary_chain=[{"kind": "indexed", "dict_id": "wty-he-en", "enabled": True}],
    )
    assert [entry.kind for entry in config.dictionary_chain] == ["indexed"]


# ---------------------------------------------------------------- device-voice word audio


def test_a_hebrew_chain_keeps_the_device_voice_in_its_place(tmp_path: Path) -> None:
    _runtime_lane()
    from anki_miner.config import AudioSourceEntry

    config = _hebrew_config(
        tmp_path,
        expression_audio_chain=[
            {"kind": "pack", "pack_id": "forvo-he"},
            {"kind": "android_tts", "enabled": False},
        ],
    )
    assert config.expression_audio_chain == (
        AudioSourceEntry(kind="pack", pack_id="forvo-he"),
        AudioSourceEntry(kind="android_tts", enabled=False),
    )


def test_every_profiles_synthetic_default_becomes_the_device_voice(tmp_path: Path) -> None:
    """Every vendored profile outside Japanese defaults its word audio to googletts or edgetts."""
    _runtime_lane()
    from anki_miner.config import AudioSourceEntry
    from anki_miner.languages.registry import available_languages

    paths = AndroidPaths(Path(os.environ["ANKI_MINER_HOME"]), tmp_path / "cache", tmp_path / "native")
    chains = {
        language: map_config_settings(
            {"language": language, "anki_note_type": "Basic"}, paths
        ).engine_config.expression_audio_chain
        for language in available_languages()
        if language != "ja"
    }
    assert {"he", "tr", "en", "pt", "sl", "ko", "vi", "yue", "zh"} <= set(chains)
    assert chains == {language: (AudioSourceEntry(kind="android_tts"),) for language in chains}


def test_a_wikimedia_first_default_chain_keeps_only_the_device_voice(tmp_path: Path) -> None:
    """Desktop's default chain leads with Wikimedia Commons, a network source Android cuts."""
    _runtime_lane()
    from android_bridge.languages import base_config
    from anki_miner.config import AudioSourceEntry

    assert [entry.kind for entry in base_config("de").expression_audio_chain] == ["wikimedia", "googletts"]
    paths = AndroidPaths(Path(os.environ["ANKI_MINER_HOME"]), tmp_path / "cache", tmp_path / "native")
    mapped = map_config_settings({"language": "de", "anki_note_type": "Basic"}, paths).engine_config

    assert mapped.expression_audio_chain == (AudioSourceEntry(kind="android_tts"),)


@pytest.mark.parametrize(
    "chain",
    [
        [{"kind": "android_tts"}, {"kind": "android_tts", "enabled": False}],
        [{"kind": "android_tts", "pack_id": "x"}],
    ],
    ids=["duplicate", "pack-id"],
)
def test_a_malformed_device_voice_entry_is_refused(tmp_path: Path, chain: list[object]) -> None:
    _runtime_lane()
    with pytest.raises(BridgeProtocolError) as error:
        _hebrew_config(tmp_path, expression_audio_chain=chain)
    assert error.value.code == "invalid_config_field"


def test_a_pack_named_like_the_device_voice_is_not_a_duplicate_of_it(tmp_path: Path) -> None:
    _runtime_lane()
    from anki_miner.config import AudioSourceEntry

    config = _hebrew_config(
        tmp_path,
        expression_audio_chain=[{"kind": "pack", "pack_id": "android_tts"}, {"kind": "android_tts"}],
    )
    assert config.expression_audio_chain == (
        AudioSourceEntry(kind="pack", pack_id="android_tts"),
        AudioSourceEntry(kind="android_tts"),
    )


def test_the_built_chain_speaks_with_the_device_voice_after_the_packs(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    _runtime_lane()
    from android_bridge.word_audio import AndroidWordAudioFetcher

    pack = SimpleNamespace(pack_id="forvo-he")

    class InstalledPack:
        packs: dict[str, object] = {}

        def __init__(self, root: object) -> None:
            pass

        def load(self) -> None:
            pass

        def build_fetcher_chain(self, config: object, cache_dir: object) -> list[object]:
            return [pack]

    monkeypatch.setattr("anki_miner.services.audio_packs.registry.AudioPackRegistry", InstalledPack)
    config = _hebrew_config(
        tmp_path,
        anki_fields={"expression_audio": "WordAudio"},
        expression_audio_chain=[{"kind": "pack", "pack_id": "forvo-he"}, {"kind": "android_tts"}],
    )
    chain = mining._build_expression_audio_source_chain(
        config,
        tts_callbacks=object(),
        run_id="run_00000000000000000000000000000000",
    )
    assert chain is not None
    first, second = chain._fetchers
    assert first._fetcher is pack
    assert isinstance(second, AndroidWordAudioFetcher)
    assert second.media_name("ספר", "").startswith("androidtts_he_")
    chain.close()

    # Without the run's callbacks (a test double, a pre-language caller) the
    # entry builds nothing rather than a source that cannot speak.
    silent = mining._build_expression_audio_source_chain(config)
    assert silent is not None
    assert [member._fetcher for member in silent._fetchers] == [pack]
    silent.close()


@pytest.mark.parametrize(("variety", "tag"), [("pt", "pt-PT"), ("br", "pt-BR")])
def test_a_portuguese_run_speaks_with_its_varietys_voice(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    variety: str,
    tag: str,
) -> None:
    _runtime_lane()
    from android_bridge.word_audio import AndroidWordAudioFetcher

    class NoPacks:
        packs: dict[str, object] = {}

        def __init__(self, root: object) -> None:
            pass

        def load(self) -> None:
            pass

        def build_fetcher_chain(self, config: object, cache_dir: object) -> list[object]:
            return []

    monkeypatch.setattr("anki_miner.services.audio_packs.registry.AudioPackRegistry", NoPacks)
    paths = AndroidPaths(Path(os.environ["ANKI_MINER_HOME"]), tmp_path / "cache", tmp_path / "native")
    config = map_config_settings(
        {
            "language": "pt",
            "anki_note_type": "Basic",
            "script_variant": variety,
            "anki_fields": {"expression_audio": "WordAudio"},
        },
        paths,
    ).engine_config
    chain = mining._build_expression_audio_source_chain(
        config,
        tts_callbacks=object(),
        run_id="run_00000000000000000000000000000000",
    )
    assert chain is not None
    (voice,) = chain._fetchers
    assert isinstance(voice, AndroidWordAudioFetcher)
    assert voice.media_name("livro", "").startswith(f"androidtts_{tag}_")
    chain.close()


def test_the_processor_hands_the_runs_callbacks_to_the_device_voice(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    _runtime_lane()
    import anki_miner.orchestration.episode_processor as episode_processor
    from android_bridge.word_audio import AndroidWordAudioFetcher

    monkeypatch.setattr(episode_processor, "EpisodeProcessor", _CapturedProcessor)
    config = _hebrew_config(
        tmp_path,
        anki_fields={"expression_audio": "WordAudio"},
        expression_audio_chain=[{"kind": "android_tts"}],
    )
    adapters = SimpleNamespace(
        presenter=SimpleNamespace(show_warning=lambda _message: None),
        cancel_event=threading.Event(),
        callbacks=object(),
        run_id="run_00000000000000000000000000000000",
    )
    processor = mining._build_processor(config, adapters, object())
    chain = processor.kwargs["expression_audio_fetcher"]
    assert [type(member) for member in chain._fetchers] == [AndroidWordAudioFetcher]
    chain.close()
