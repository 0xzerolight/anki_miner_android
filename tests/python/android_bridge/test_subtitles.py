from __future__ import annotations

import json
import os
import re
import subprocess
import sys
from pathlib import Path
from types import ModuleType, SimpleNamespace

import pytest
from android_bridge import boundary
from android_bridge.protocol import encode_message

SRT = "1\n00:00:01,000 --> 00:00:02,500\nこんにちは\n\n2\n00:00:04,000 --> 00:00:05,000\n<i>さようなら</i>\n"


def _ja_script_gate(text: str) -> bool:
    """Stands in for ja's ``contains_target_script``, which the profile registry holds."""
    del text
    return True


def dispatch_json(message: dict[str, object]) -> dict[str, object]:
    return json.loads(boundary.dispatch(encode_message(message["type"], message["payload"])))


def _install_subtitle_parser(
    monkeypatch: pytest.MonkeyPatch,
    parser_type: type[object],
) -> None:
    import anki_miner

    try:
        from pysubs2.formats import autodetect_format as _autodetect_format  # noqa: F401
    except ModuleNotFoundError:
        pysubs2 = ModuleType("pysubs2")
        formats = ModuleType("pysubs2.formats")
        exceptions = ModuleType("pysubs2.exceptions")
        exceptions.__dict__["FormatAutodetectionError"] = type("FormatAutodetectionError", (Exception,), {})

        def autodetect_format(fragment: str) -> str:
            if "http://www.w3.org/ns/ttml" in fragment:
                return "ttml"
            if re.search(r"V4\+ Styles", fragment, re.IGNORECASE):
                return "ass"
            if re.search(r"V4 Styles", fragment, re.IGNORECASE):
                return "ssa"
            if fragment.lstrip().startswith("WEBVTT"):
                return "vtt"
            timestamp = re.compile(r"(\d{1,2}):(\d{1,2}):(\d{1,2})[.,](\d{1,3})")
            if any(len(timestamp.findall(line)) == 2 for line in fragment.splitlines()):
                return "srt"
            raise ValueError("unknown subtitle format")

        formats.__dict__["autodetect_format"] = autodetect_format
        pysubs2.__dict__["formats"] = formats
        monkeypatch.setitem(sys.modules, "pysubs2", pysubs2)
        monkeypatch.setitem(sys.modules, "pysubs2.formats", formats)
        monkeypatch.setitem(sys.modules, "pysubs2.exceptions", exceptions)
        # The real module subclasses pysubs2's FormatBase, which this lane lacks.
        lrc_format = ModuleType("anki_miner.services.lrc_format")
        lrc_format.__dict__["register_lrc_format"] = lambda: None
        monkeypatch.setitem(sys.modules, "anki_miner.services.lrc_format", lrc_format)

    # Common host tests intentionally omit runtime pip packages. Match the
    # tokenizer-selection suites: load only the engine seam this bridge calls.
    services = ModuleType("anki_miner.services")
    services.__path__ = [str(Path(anki_miner.__file__).parent / "services")]
    parser_module = ModuleType("anki_miner.services.subtitle_parser")
    parser_module.SubtitleParserService = parser_type
    parser_module.clean_subtitle_text = lambda text, **_kwargs: " ".join(text.split())
    monkeypatch.setitem(sys.modules, "anki_miner.services", services)
    monkeypatch.setitem(sys.modules, "anki_miner.services.subtitle_parser", parser_module)
    # The ja display parser takes ja's script gate off its profile (desktop
    # create_profile_parser); the profile registry imports the real parser.
    from android_bridge import languages

    monkeypatch.setattr(
        languages,
        "get_profile",
        lambda code: SimpleNamespace(script=SimpleNamespace(contains_target_script=_ja_script_gate)),
    )


@pytest.fixture
def configured_tokenizer_bridge(
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> Path:
    from anki_miner.utils.ja_normalize import is_chinese_line, strip_caption_labels

    class _Parser:
        def __init__(
            self, config: object, *, has_target_script: object, skip_line: object, strip_labels: object
        ) -> None:
            # Romaji and Chinese lines of a two-line cue, and 〔…〕 sound labels,
            # stay out of the cue text, as in the run (4a7fa95d6, 3de344645).
            assert has_target_script is _ja_script_gate
            assert skip_line is is_chinese_line
            assert strip_labels is strip_caption_labels
            self.config = config

        def parse_raw_entries(self, path: Path) -> list[tuple[float, float, str]]:
            assert path.read_text(encoding="utf-8") == SRT
            offset = self.config.subtitle_offset
            return [
                (max(0.0, 1.0 + offset), max(0.0, 2.5 + offset), "こんにちは"),
                (max(0.0, 4.0 + offset), max(0.0, 5.0 + offset), "さようなら"),
            ]

    _install_subtitle_parser(monkeypatch, _Parser)
    return initialized_bridge_home


def test_cues_without_run_parse_offset_zero(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
) -> None:
    del configured_tokenizer_bridge
    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )
    assert result["type"] == "subtitle.cues.result"
    cues = result["payload"]["cues"]
    assert cues[0] == {"start": 1.0, "end": 2.5, "text": "こんにちは"}
    assert len(cues) == 2


def test_cues_with_registered_run_uses_run_offset(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
) -> None:
    del configured_tokenizer_bridge
    from dataclasses import replace

    from android_bridge import definitions
    from anki_miner.config.config import AnkiMinerConfig

    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    run_id = "run_" + "a" * 32
    definitions.register_run_dictionaries(
        run_id,
        replace(AnkiMinerConfig(), subtitle_offset=2.0),
    )
    try:
        result = dispatch_json(
            {
                "type": "subtitle.cues",
                "payload": {"runId": run_id, "subtitlePath": str(sub)},
            }
        )
        assert result["payload"]["cues"][0]["start"] == 3.0
    finally:
        definitions.clear_run_dictionaries(run_id)


@pytest.mark.parametrize(
    ("skip_opening_ending", "texts"),
    [(True, ["猫が好き", "犬もいる"]), (False, ["猫が好き", "歌の歌詞", "犬もいる"])],
)
def test_cues_with_registered_run_leave_out_its_opening_chapter(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
    skip_opening_ending: bool,
    texts: list[str],
) -> None:
    for module in ("pysubs2", "charset_normalizer", "requests"):
        pytest.importorskip(module, reason="runtime dependency lane")
    del initialized_bridge_home
    from dataclasses import replace

    import anki_miner.services.subtitle_cleaner as cleaner
    from android_bridge import definitions, subtitles
    from anki_miner.config.config import AnkiMinerConfig
    from anki_miner.services.subtitle_parser import SubtitleParserService
    from anki_miner.utils.audio_track_detector import Chapter

    video = tmp_path / "ep.mkv"
    video.write_bytes(b"")
    sub = tmp_path / "ep.srt"
    sub.write_text(
        "1\n00:00:01,000 --> 00:00:02,000\n猫が好き\n\n"
        "2\n00:00:04,000 --> 00:00:05,000\n歌の歌詞\n\n"
        "3\n00:00:08,000 --> 00:00:09,000\n犬もいる\n",
        encoding="utf-8",
    )
    # Media time: only the lyric is inside once the run's 2 s offset is applied;
    # read as file time the chapter would hold the last line instead.
    monkeypatch.setattr(cleaner, "list_chapters", lambda *_args, **_kwargs: [Chapter(5.5, 9.0, "Opening")])
    # The real parser; raw cue parsing never uses the tagger.
    monkeypatch.setattr(subtitles, "_build_parser", lambda config: SubtitleParserService(config, defer_tagger=True))
    run_id = "run_" + "b" * 32
    definitions.register_run_dictionaries(
        run_id,
        replace(AnkiMinerConfig(), subtitle_offset=2.0, skip_opening_ending=skip_opening_ending),
        video_path=video,
    )
    try:
        result = dispatch_json(
            {
                "type": "subtitle.cues",
                "payload": {"runId": run_id, "subtitlePath": str(sub)},
            }
        )
    finally:
        definitions.clear_run_dictionaries(run_id)

    assert result["type"] == "subtitle.cues.result", result
    assert [cue["text"] for cue in result["payload"]["cues"]] == texts
    assert definitions.get_run_video_path(run_id) is None


def test_cues_unknown_run_rejected(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
) -> None:
    del configured_tokenizer_bridge
    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {
                "runId": "run_" + "0" * 32,
                "subtitlePath": str(sub),
            },
        }
    )
    assert result["payload"]["code"] == "subtitle_cues_run_unknown"


def test_cues_payload_field_check(configured_tokenizer_bridge: Path) -> None:
    del configured_tokenizer_bridge
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"subtitlePath": "/x.srt"},
        }
    )
    assert result["payload"]["code"] == "invalid_subtitle_cues_request"


def test_cues_relative_path_rejected(configured_tokenizer_bridge: Path) -> None:
    del configured_tokenizer_bridge
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": "ep.srt"},
        }
    )
    assert result["payload"]["code"] == "invalid_subtitle_cues_request"


def test_cues_bad_suffix_rejected(configured_tokenizer_bridge: Path) -> None:
    del configured_tokenizer_bridge
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": "/tmp/ep.txt"},
        }
    )
    assert result["payload"]["code"] == "invalid_subtitle_cues_request"


def test_cues_missing_file_parse_failed(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
) -> None:
    del configured_tokenizer_bridge
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {
                "runId": None,
                "subtitlePath": str(tmp_path / "absent.srt"),
            },
        }
    )
    assert result["payload"]["code"] == "subtitle_cues_parse_failed"


def test_cues_oversized_file_too_large(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del configured_tokenizer_bridge
    from android_bridge import subtitles

    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    monkeypatch.setattr(subtitles, "MAX_SUBTITLE_BYTES", 1)
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )
    assert result["payload"]["code"] == "subtitle_cues_too_large"


def test_cues_count_limit_rejects_before_parser_materialization(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del configured_tokenizer_bridge
    from android_bridge import subtitles

    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    monkeypatch.setattr(subtitles, "MAX_CUES", 1)
    parser_built = False

    def forbidden_parser(_config: object) -> object:
        nonlocal parser_built
        parser_built = True
        raise AssertionError("oversized cue graph reached parser construction")

    monkeypatch.setattr(subtitles, "_build_parser", forbidden_parser)
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )

    assert result["payload"]["code"] == "subtitle_cues_too_large"
    assert parser_built is False


def test_cues_text_limit_rejects_before_parser_materialization(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del configured_tokenizer_bridge
    from android_bridge import subtitles

    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    monkeypatch.setattr(subtitles, "MAX_RESULT_UTF8_BYTES", 1)
    parser_built = False

    def forbidden_parser(_config: object) -> object:
        nonlocal parser_built
        parser_built = True
        raise AssertionError("oversized cue text reached parser construction")

    monkeypatch.setattr(subtitles, "_build_parser", forbidden_parser)
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )

    assert result["payload"]["code"] == "subtitle_cues_too_large"
    assert parser_built is False


def test_arrow_in_cue_text_is_not_counted_as_another_cue(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del initialized_bridge_home
    from android_bridge import subtitles

    class _Parser:
        def __init__(self, config: object, **seams: object) -> None:
            del seams
            self.config = config
            self._filter_pattern = None

        def parse_raw_entries(self, path: Path) -> list[tuple[float, float, str]]:
            del path
            return [(1.0, 2.0, "left --> right")]

    _install_subtitle_parser(monkeypatch, _Parser)
    monkeypatch.setattr(subtitles, "MAX_CUES", 1)
    sub = tmp_path / "ep.srt"
    sub.write_text("1\n00:00:01,000 --> 00:00:02,000\nleft --> right\n", encoding="utf-8")

    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )

    assert result["type"] == "subtitle.cues.result"
    assert result["payload"]["cues"] == [{"start": 1.0, "end": 2.0, "text": "left --> right"}]


def test_regex_expansion_limit_rejects_before_parser_materialization(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del initialized_bridge_home
    from dataclasses import replace

    from android_bridge import subtitles
    from anki_miner.config.config import AnkiMinerConfig

    parser_called = False

    class _Parser:
        def __init__(self, config: object, **seams: object) -> None:
            del seams
            self.config = config
            self._filter_pattern = re.compile("a")

        def parse_raw_entries(self, path: Path) -> list[tuple[float, float, str]]:
            nonlocal parser_called
            del path
            parser_called = True
            return [(1.0, 2.0, "aaaaaa")]

    config = replace(
        AnkiMinerConfig(),
        use_subtitle_regex_filter=True,
        subtitle_regex_filter="a",
        subtitle_regex_replacement="aaaaaa",
    )
    _install_subtitle_parser(monkeypatch, _Parser)
    monkeypatch.setattr(subtitles, "MAX_RESULT_UTF8_BYTES", 5)
    monkeypatch.setattr(subtitles, "_resolve_config", lambda _run_id, _language: config)
    sub = tmp_path / "ep.srt"
    sub.write_text("1\n00:00:01,000 --> 00:00:02,000\na\n", encoding="utf-8")

    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )

    assert result["payload"]["code"] == "subtitle_cues_too_large"
    assert parser_called is False


def test_disguised_unsupported_format_rejects_before_parser_materialization(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del configured_tokenizer_bridge
    from android_bridge import subtitles

    parser_built = False

    def forbidden_parser(_config: object) -> object:
        nonlocal parser_built
        parser_built = True
        raise AssertionError("unsupported format reached parser construction")

    monkeypatch.setattr(subtitles, "_build_parser", forbidden_parser)
    sub = tmp_path / "disguised.srt"
    sub.write_text(
        '<tt xmlns="http://www.w3.org/ns/ttml"><body><p '
        'begin="00:00:01.000" end="00:00:02.000">secret</p></body></tt>',
        encoding="utf-8",
    )

    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )

    assert result["payload"]["code"] == "subtitle_cues_parse_failed"
    assert parser_built is False


def test_cue_preflight_preserves_decode_failure_when_fallbacks_fail(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from android_bridge import subtitles

    sub = tmp_path / "ep.srt"
    sub.write_bytes(b"\x81")
    sniffed: list[object] = []

    def detect(data: object) -> None:
        # The engine detector takes the sniffed bytes; a path makes
        # charset-normalizer raise TypeError instead of naming nothing.
        assert isinstance(data, bytes)
        sniffed.append(data)
        return None

    subtitle_encoding = ModuleType("anki_miner.utils.subtitle_encoding")
    subtitle_encoding.__dict__["_detect_encoding"] = detect
    subtitle_encoding.__dict__["_read_head"] = lambda path: path.read_bytes()
    monkeypatch.setitem(
        sys.modules,
        "anki_miner.utils.subtitle_encoding",
        subtitle_encoding,
    )

    with pytest.raises(UnicodeDecodeError):
        subtitles._preflight_cue_budgets(sub)
    assert sniffed == [b"\x81"]


def test_cue_preflight_names_a_utf16_subtitle_through_the_engine_detector(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    pytest.importorskip("pysubs2", reason="runtime dependency lane")
    pytest.importorskip("charset_normalizer", reason="runtime dependency lane")
    del initialized_bridge_home
    from android_bridge import subtitles

    sub = tmp_path / "ep.srt"
    sub.write_bytes(SRT.encode("utf-16"))

    encoding = subtitles._preflight_cue_budgets(sub)

    assert sub.read_bytes().decode(encoding).lstrip("\ufeff") == SRT


def test_cues_of_a_bom_prefixed_webvtt_with_hourless_times(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    for module in ("pysubs2", "charset_normalizer", "requests"):
        pytest.importorskip(module, reason="runtime dependency lane")
    del initialized_bridge_home
    from android_bridge import subtitles
    from anki_miner.services.subtitle_parser import SubtitleParserService

    # The real parser; raw cue parsing never uses the tagger.
    monkeypatch.setattr(subtitles, "_build_parser", lambda config: SubtitleParserService(config, defer_tagger=True))
    sub = tmp_path / "ep.vtt"
    sub.write_text("WEBVTT\n\n00:01.000 --> 00:02.500\nこんにちは\n", encoding="utf-8-sig")

    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )

    assert result["type"] == "subtitle.cues.result", result
    assert result["payload"]["cues"] == [{"start": 1.0, "end": 2.5, "text": "こんにちは"}]


def test_cues_oversized_text_too_large(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del configured_tokenizer_bridge
    from android_bridge import subtitles

    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    monkeypatch.setattr(subtitles, "MAX_RESULT_UTF8_BYTES", 1)
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )
    assert result["payload"]["code"] == "subtitle_cues_too_large"


def test_cues_unconfigured_tokenizer(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del initialized_bridge_home

    class _UnconfiguredParser:
        def __init__(self, config: object, **seams: object) -> None:
            del config, seams
            raise RuntimeError("Android tokenizer backend has not been configured")

    _install_subtitle_parser(monkeypatch, _UnconfiguredParser)
    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )
    assert result["payload"]["code"] == "subtitle_cues_tokenizer_unconfigured"


def test_cues_parse_runtime_error_is_parse_failed(
    tmp_path: Path,
    configured_tokenizer_bridge: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    del configured_tokenizer_bridge
    from android_bridge import subtitles

    class _Parser:
        def parse_raw_entries(self, path: Path) -> list[tuple[float, float, str]]:
            del path
            raise RuntimeError("parse failed after construction")

    sub = tmp_path / "ep.srt"
    sub.write_text(SRT, encoding="utf-8")
    monkeypatch.setattr(subtitles, "_build_parser", lambda config: _Parser())
    result = dispatch_json(
        {
            "type": "subtitle.cues",
            "payload": {"runId": None, "subtitlePath": str(sub)},
        }
    )
    assert result["payload"]["code"] == "subtitle_cues_parse_failed"


def test_cues_engine_default_offset_is_zero() -> None:
    from anki_miner.config.config import AnkiMinerConfig

    assert AnkiMinerConfig().subtitle_offset == 0.0


_LRC_CUES_SCRIPT = """
import json, os, sys
os.makedirs(sys.argv[1])
from android_bridge.bootstrap import initialize
initialize(sys.argv[1])
from android_bridge import boundary, subtitles
from android_bridge.protocol import encode_message

if len(sys.argv) > 3:
    # No tokenizer here: configuring one imports the engine parser, which registers .lrc itself.
    assert "anki_miner.services.lrc_format" not in sys.modules
    subtitles.MAX_CUES = int(sys.argv[3])
    def forbidden_parser(_config):
        raise AssertionError("oversized cue graph reached parser construction")
    subtitles._build_parser = forbidden_parser
else:
    import android_bridge.unidic_resource as resource
    resource.require_registered_unidic = lambda: object()
    import android_bridge.tokenizer_s1a as adapter
    adapter.create_s1a_tagger = lambda _registration: (lambda text: [])
    from android_bridge.tokenizer_selection import configure_tokenizer_backend
    configure_tokenizer_backend("s1a")
print(boundary.dispatch(encode_message("subtitle.cues", {"runId": None, "subtitlePath": sys.argv[2]})))
"""


def _lrc_cues_in_a_fresh_process(tmp_path: Path, lyrics: bytes, *limit: str) -> dict[str, object]:
    """An earlier test's parser import registers ``.lrc`` for the whole process, so run in a new one."""

    for module in ("pysubs2", "charset_normalizer", "requests"):
        pytest.importorskip(module, reason="runtime dependency lane")
    song = tmp_path / "song.lrc"
    song.write_bytes(lyrics)
    env = dict(os.environ)
    env["PYTHONPATH"] = str(Path(__file__).resolve().parents[3] / "app" / "src" / "main" / "python")
    env.pop("ANKI_MINER_HOME", None)
    result = subprocess.run(
        [sys.executable, "-c", _LRC_CUES_SCRIPT, str(tmp_path / "home"), str(song), *limit],
        check=False,
        capture_output=True,
        text=True,
        env=env,
    )
    assert result.returncode == 0, result.stderr
    return json.loads(result.stdout.splitlines()[-1])


_LRC = "[ti:歌]\n[00:01.00][00:20.00]猫が好き\n[00:04.50]犬もいる\n[00:06.00]\n"


@pytest.mark.parametrize("encoding", ["utf-8", "utf-8-sig", "cp932"])
def test_lrc_cues_repeat_a_line_at_each_of_its_stamps(tmp_path: Path, encoding: str) -> None:
    result = _lrc_cues_in_a_fresh_process(tmp_path, _LRC.encode(encoding))

    assert result["type"] == "subtitle.cues.result", result
    assert result["payload"]["cues"] == [
        {"start": 1.0, "end": 4.5, "text": "猫が好き"},
        {"start": 4.5, "end": 6.0, "text": "犬もいる"},
        {"start": 20.0, "end": 25.0, "text": "猫が好き"},
    ]


def test_lrc_over_the_cue_limit_is_refused_before_the_parser_is_built(tmp_path: Path) -> None:
    # Two lines, three cues: the limit counts stamps, not lines.
    result = _lrc_cues_in_a_fresh_process(tmp_path, _LRC.encode("utf-8"), "2")

    assert result["payload"]["code"] == "subtitle_cues_too_large"
