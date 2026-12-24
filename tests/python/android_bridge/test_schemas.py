from __future__ import annotations

import json
import queue
import threading
from copy import deepcopy
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import pytest
from android_bridge.anki_limits import (
    ANKI_ENVELOPE_LIMITS_V1,
    ANKI_LIMITS_V1,
)
from android_bridge.callbacks import CallbackAdapters
from android_bridge.config_map import (
    AndroidPaths,
    exposed_config_fields,
    map_config_json,
    map_config_settings,
)
from android_bridge.jobs import JobRegistry
from android_bridge.protocol import BridgeProtocolError, decode_envelope, encode_message
from jsonschema import Draft202012Validator
from jsonschema.exceptions import ValidationError
from referencing import Registry, Resource

SCHEMA_ROOT = Path(__file__).resolve().parents[3] / "app/src/main/python/android_bridge/schemas"
SOURCE_PATH_CORPUS = (
    Path(__file__).resolve().parents[3] / "app/src/test/resources/contracts/anki_media_source_path_v1.json"
)
MINING_PROTOCOL_CORPUS = (
    Path(__file__).resolve().parents[3] / "app/src/test/resources/contracts/mining_protocol_v1.json"
)
ENGINE_EVENTS_CORPUS = Path(__file__).resolve().parents[3] / "app/src/test/resources/contracts/engine_events_v1.json"
TOKENIZER_PROTOCOL_CORPUS = (
    Path(__file__).resolve().parents[3] / "app/src/test/resources/contracts/tokenizer_protocol_v1.json"
)


def _load_schema(name: str) -> dict[str, Any]:
    return json.loads((SCHEMA_ROOT / name).read_text(encoding="utf-8"))


def _source_path_cases() -> list[dict[str, Any]]:
    corpus = json.loads(SOURCE_PATH_CORPUS.read_text(encoding="utf-8"))
    assert corpus["version"] == 1
    cases: list[dict[str, Any]] = []
    for raw_case in corpus["cases"]:
        case = dict(raw_case)
        recipe = case.pop("pathRecipe", None)
        if recipe is not None:
            case["path"] = recipe["prefix"] + recipe["unit"] * recipe["repeat"]
        cases.append(case)
    return cases


@pytest.fixture(scope="module")
def schemas() -> dict[str, dict[str, Any]]:
    return {
        "envelope": _load_schema("bridge-envelope.schema.json"),
        "config": _load_schema("config-snapshot.schema.json"),
        "curation": _load_schema("curation.schema.json"),
        "anki": _load_schema("anki.schema.json"),
        "mining": _load_schema("mining.schema.json"),
        "engine_events": _load_schema("engine-events.schema.json"),
        "tokenizer": _load_schema("tokenizer.schema.json"),
        "dictionary": _load_schema("dictionary.schema.json"),
        "subtitle_cues": _load_schema("subtitle-cues.schema.json"),
        "audio_tracks": _load_schema("audio-tracks.schema.json"),
        "note_type_fill": _load_schema("note-type-fill.schema.json"),
    }


def _cross_schema_registry(schemas: dict[str, dict[str, Any]]) -> Registry:
    registry = Registry()
    for name in ("config", "mining", "engine_events"):
        schema = schemas[name]
        registry = registry.with_resource(schema["$id"], Resource.from_contents(schema))
    return registry


def _validated_payload(
    raw: str,
    expected_type: str,
    *,
    envelope_validator: Draft202012Validator,
    payload_validator: Draft202012Validator,
) -> dict[str, Any]:
    decoded = decode_envelope(raw, expected_type=expected_type)
    envelope_validator.validate(json.loads(raw))
    payload_validator.validate(decoded.payload)
    return decoded.payload


def _full_config_payload(home: Path) -> dict[str, Any]:
    settings: dict[str, Any] = {
        "anki_deck_name": "Japanese::Mining",
        "anki_note_type": "Lapis",
        "anki_fields": {
            "word": "Expression",
            "sentence": "Sentence",
            "definition": "MainDefinition",
            "glossary": "Glossary",
            "picture": "Picture",
            "audio": "SentenceAudio",
            "expression_furigana": "ExpressionFurigana",
            "expression_reading": "ExpressionReading",
            "sentence_furigana": "SentenceFurigana",
            "sentence_reading": "SentenceReading",
            "pitch_position": "PitchPosition",
            "pitch_category": "PitchCategory",
            "pitch_graph": "PitchGraph",
            "pitch_text": "PitchText",
            "frequency": "Frequency",
            "frequency_sort": "FrequencySort",
            "source": "Source",
            "expression_audio": "ExpressionAudio",
            "sentence_translation": "Translation",
            "language": "Language",
        },
        "card_type": "word_and_sentence",
        "card_type_marker_fields": {
            "word_and_sentence": "IsWordAndSentenceCard",
            "click": "IsClickCard",
            "sentence": "IsSentenceCard",
            "audio": "IsAudioCard",
        },
        "anki_tags": "auto-mined mobile",
        "excluded_decks": ["Japanese::Known"],
        "audio_padding": 0.4,
        "screenshot_offset": 1.2,
        "audio_format": "opus",
        "audio_bitrate": 128,
        "screenshot_animated": True,
        "screenshot_animated_format": "webp",
        "screenshot_animated_clip_duration": 2.0,
        "screenshot_animated_quality": 30,
        "screenshot_animated_match_audio": False,
        "screenshot_animated_fps": 12,
        "screenshot_animated_height": 480,
        "subtitle_offset": -0.2,
        "allowed_pos": ["名詞", "動詞"],
        "excluded_subtypes": ["数詞"],
        "excluded_wordsets": ["given-names"],
        "dictionary_chain": [
            {"kind": "indexed", "dict_id": "jmdict-english", "enabled": True},
            {"kind": "indexed", "dict_id": "jitendex", "enabled": False},
        ],
        "expression_audio_chain": [{"kind": "pack", "pack_id": "local-audio", "enabled": True}],
        "reading_tts_enabled": True,
        "pitch_category_format": "romaji",
        "min_frequency_rank": 500,
        "max_frequency_rank": 20000,
        "frequency_keep_unranked": True,
        "frequency_chain": [{"source_id": "bccwj", "enabled": True}],
        "pitch_chain": [{"source_id": "kanjium", "enabled": True}],
        "use_known_words_db": True,
        "known_words_match_kana_variants": False,
        "exclude_hiragana_only_words": True,
        "exclude_katakana_only_words": False,
        "blacklist_path": str(home / "blacklist.txt"),
        "whitelist_path": str(home / "whitelist.txt"),
        "use_blacklist": True,
        "use_whitelist": True,
        "subtitle_regex_filter": "^♪+$",
        "subtitle_regex_replacement": "",
        "use_subtitle_regex_filter": True,
        "bold_target_in_sentence": True,
        "strict_card_order": True,
        "deduplicate_sentences": True,
        "use_i_plus_one_filter": False,
        "sentence_rule_max_unknown": 2,
        "max_sentence_duration_seconds": 12.0,
        "max_sentence_chars": 80,
        "merge_incomplete_cues": True,
        "pick_best_sentence": True,
        "skip_opening_ending": True,
        "normalize_audio_loudness": True,
        "crop_manga_to_text": True,
        "known_from_reviewed_cards": False,
        "ignore_suspended_cards": False,
        "mine_number_counters": False,
        "mine_grammar_points": True,
        "mine_interjections": False,
        "mine_te_auxiliaries": True,
        "reading_min_occurrence": 2,
        "max_parallel_workers": 4,
        "language": "ja",
        "script_variant": "",
        "reading_tone_color": False,
    }
    assert set(settings) == set(exposed_config_fields()) | {"reading_tts_enabled"}
    return {"settings": settings, "androidTtsEnabled": True}


def test_all_checked_in_schemas_self_validate_as_draft_2020_12(
    schemas: dict[str, dict[str, Any]],
) -> None:
    for schema in schemas.values():
        assert schema["$schema"] == "https://json-schema.org/draft/2020-12/schema"
        Draft202012Validator.check_schema(schema)


def test_dictionary_schema_accepts_valid_and_rejects_invalid_requests_and_results(
    schemas: dict[str, dict[str, Any]],
) -> None:
    validator = Draft202012Validator(schemas["dictionary"])
    run_id = "run_" + "a" * 32
    valid_request = {"runId": run_id, "term": "猫", "fallbackTerm": None}
    valid_result = {
        "runId": run_id,
        "term": "猫",
        "matchedTerm": "猫",
        "entries": [{"source": "Jitendex", "html": "<div>cat</div>"}],
    }
    validator.validate(valid_request)
    validator.validate({**valid_request, "partOfSpeech": "名詞"})
    with pytest.raises(ValidationError):
        validator.validate({**valid_request, "partOfSpeech": 1})
    validator.validate(valid_result)

    invalid_request = {"runId": run_id, "term": "猫"}
    invalid_result = {
        "runId": run_id,
        "term": "猫",
        "matchedTerm": "猫",
        "entries": [{"source": "Jitendex", "html": "<div>cat</div>", "extra": True}],
    }
    with pytest.raises(ValidationError):
        validator.validate(invalid_request)
    with pytest.raises(ValidationError):
        validator.validate(invalid_result)

    blank_request = {"runId": run_id, "term": "  ", "fallbackTerm": None}
    with pytest.raises(ValidationError):
        validator.validate(blank_request)


@pytest.mark.parametrize("field", ["term", "fallbackTerm"])
def test_dictionary_contract_rejects_terms_over_256_utf8_bytes(
    schemas: dict[str, dict[str, Any]],
    field: str,
) -> None:
    run_id = "run_" + "a" * 32
    oversized = "猫" * 86
    payload = {"runId": run_id, "term": "猫", "fallbackTerm": None}
    payload[field] = oversized

    Draft202012Validator(schemas["dictionary"]).validate(payload)
    with pytest.raises(BridgeProtocolError, match="256 UTF-8 bytes"):
        encode_message("dictionary.define", payload)


def test_subtitle_cues_schema_accepts_valid_and_rejects_invalid_requests_and_results(
    schemas: dict[str, dict[str, Any]],
) -> None:
    validator = Draft202012Validator(schemas["subtitle_cues"])
    run_id = "run_" + "a" * 32
    valid_request = {"runId": None, "subtitlePath": "/tmp/episode.srt"}
    valid_result = {
        "runId": run_id,
        "subtitlePath": "/tmp/episode.srt",
        "cues": [{"start": 1.0, "end": 2.5, "text": "こんにちは"}],
    }
    validator.validate(valid_request)
    validator.validate(valid_result)

    validator.validate({**valid_request, "language": "he"})

    invalid_request = {"runId": "not-a-run", "subtitlePath": "/tmp/episode.srt"}
    invalid_result = {
        "runId": run_id,
        "subtitlePath": "/tmp/episode.srt",
        "cues": [{"start": -1.0, "end": 2.5, "text": "こんにちは"}],
    }
    with pytest.raises(ValidationError):
        validator.validate({**valid_request, "language": "Hebrew"})
    with pytest.raises(ValidationError):
        validator.validate(invalid_request)
    with pytest.raises(ValidationError):
        validator.validate(invalid_result)


def test_subtitle_cues_contract_rejects_reversed_intervals(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "subtitlePath": "/tmp/episode.srt",
        "cues": [{"start": 2.0, "end": 1.0, "text": "x"}],
    }

    Draft202012Validator(schemas["subtitle_cues"]).validate(payload)
    with pytest.raises(BridgeProtocolError, match="end >= start >= 0"):
        encode_message("subtitle.cues.result", payload)


def test_note_type_fill_schema_accepts_valid_and_rejects_invalid_requests_and_results(
    schemas: dict[str, dict[str, Any]],
) -> None:
    validator = Draft202012Validator(schemas["note_type_fill"])
    preset = {
        "id": "senren",
        "name": "Senren",
        "pitchCategoryFormat": "romaji",
        "cardTypeMarkerFields": {
            "word_and_sentence": "",
            "click": "",
            "sentence": "sentenceCard",
            "audio": "audioCard",
        },
        "supportedCardTypes": ["", "sentence", "audio"],
        "boldTargetInSentence": False,
    }
    validator.validate({"fieldNames": ["word", "sentence"], "language": "ja"})
    validator.validate({"preset": preset, "fields": {"word": "word", "sentence_reading": ""}, "extraFields": {}})
    validator.validate({"preset": None, "fields": {"word": "Front"}, "extraFields": {"pos": "POS"}})

    for invalid in (
        {"fieldNames": ["word"]},
        {"fieldNames": ["word"], "language": "Japanese"},
        {"fieldNames": ["word", "word"], "language": "ja"},
        {"preset": {**preset, "supportedCardTypes": ["sentence"]}, "fields": {}, "extraFields": {}},
        {"preset": {**preset, "url": "https://example.invalid"}, "fields": {}, "extraFields": {}},
        {"preset": {**preset, "pitchCategoryFormat": "kana"}, "fields": {}, "extraFields": {}},
        {"preset": None, "fields": {"Word": "Front"}, "extraFields": {}},
        {"preset": None, "fields": {}},
    ):
        with pytest.raises(ValidationError):
            validator.validate(invalid)


def test_audio_tracks_schema_accepts_valid_and_rejects_invalid_requests_and_results(
    schemas: dict[str, dict[str, Any]],
) -> None:
    validator = Draft202012Validator(schemas["audio_tracks"])
    valid_request = {"videoPath": "/videos/ep1.mkv", "nativeLibraryDir": "/native"}
    valid_result = {
        "videoPath": "/videos/ep1.mkv",
        "autoAudioIndex": 1,
        "tracks": [
            {
                "audioIndex": 0,
                "globalIndex": 1,
                "languageTag": "eng",
                "title": None,
                "codec": "aac",
                "channels": 2,
                "isDefault": True,
            },
            {
                "audioIndex": 1,
                "globalIndex": 2,
                "languageTag": "jpn",
                "title": None,
                "codec": "aac",
                "channels": 2,
                "isDefault": False,
            },
        ],
    }
    validator.validate(valid_request)
    validator.validate(valid_result)
    validator.validate({**valid_request, "language": "he"})
    with pytest.raises(ValidationError):
        validator.validate({**valid_request, "language": "iw-IL"})

    invalid_request = {"videoPath": "/videos/ep1.mkv"}
    invalid_result = {
        "videoPath": "/videos/ep1.mkv",
        "autoAudioIndex": None,
        "tracks": [
            {
                "audioIndex": -1,
                "globalIndex": 0,
                "languageTag": None,
                "title": None,
                "codec": None,
                "channels": None,
                "isDefault": False,
            }
        ],
    }
    with pytest.raises(ValidationError):
        validator.validate(invalid_request)
    with pytest.raises(ValidationError):
        validator.validate(invalid_result)


def test_kotlin_facing_config_mining_and_event_integers_have_explicit_bounds(
    schemas: dict[str, dict[str, Any]],
) -> None:
    def integer_nodes(value: object) -> list[dict[str, Any]]:
        found: list[dict[str, Any]] = []
        if isinstance(value, dict):
            node_type = value.get("type")
            if node_type == "integer" or (isinstance(node_type, list) and "integer" in node_type):
                found.append(value)
            for child in value.values():
                found.extend(integer_nodes(child))
        elif isinstance(value, list):
            for child in value:
                found.extend(integer_nodes(child))
        return found

    for schema_name in ("config", "curation", "mining", "engine_events", "tokenizer"):
        nodes = integer_nodes(schemas[schema_name])
        assert nodes, schema_name
        for node in nodes:
            assert "minimum" in node, (schema_name, node)
            assert "maximum" in node, (schema_name, node)


def test_mining_protocol_valid_and_rejected_corpora_freeze_complete_messages(
    schemas: dict[str, dict[str, Any]],
) -> None:
    corpus = json.loads(MINING_PROTOCOL_CORPUS.read_text(encoding="utf-8"))
    assert corpus["version"] == 1
    validator = Draft202012Validator(schemas["mining"], registry=_cross_schema_registry(schemas))

    valid_types: set[str] = set()
    for case in corpus["valid"]:
        message = case["message"]
        errors = list(validator.iter_errors(message))
        assert errors == [], f"{case['name']}: {errors}"
        raw = json.dumps(message, ensure_ascii=False, separators=(",", ":"))
        decoded = decode_envelope(raw, expected_type=message["type"])
        assert decoded.payload == message["payload"]
        valid_types.add(message["type"])

    assert valid_types == {
        "mining.reading.run",
        "mining.video.run",
        "job.registration.request",
        "job.registration.accepted",
        "mining.terminal",
        "language.profiles",
        "language.profiles.result",
    }
    for case in corpus["invalid"]:
        assert list(validator.iter_errors(case["message"])), case["name"]


def test_mining_schema_accepts_text_only_with_text_suffix(
    schemas: dict[str, dict[str, Any]],
) -> None:
    validator = Draft202012Validator(schemas["mining"], registry=_cross_schema_registry(schemas))

    def message(source_kind: str, source_path: str) -> dict[str, Any]:
        return {
            "schemaVersion": 1,
            "type": "mining.reading.run",
            "payload": {
                "sourceKind": source_kind,
                "sourcePath": source_path,
                "imageArchivePath": None,
                "seriesName": None,
                "stagingRoot": "/cache",
                "cacheDir": "/cache",
                "nativeLibraryDir": "/native",
                "configSnapshot": {"settings": {}},
            },
        }

    assert list(validator.iter_errors(message("text", "/cache/job/pasted.text"))) == []
    assert list(validator.iter_errors(message("text", "/cache/job/pasted.txt")))
    assert list(validator.iter_errors(message("txt", "/cache/job/pasted.text")))


@pytest.mark.parametrize("audio_only", [False, True])
def test_video_run_schema_requires_boolean_audio_only(
    schemas: dict[str, dict[str, Any]],
    audio_only: bool,
) -> None:
    validator = Draft202012Validator(schemas["mining"], registry=_cross_schema_registry(schemas))
    message = {
        "schemaVersion": 1,
        "type": "mining.video.run",
        "payload": {
            "videoPath": "/cache/input.media",
            "subtitlePath": "/cache/subtitle.srt",
            "secondarySubtitlePath": None,
            "secondarySubtitleOffsetMs": 0,
            "episodeName": "Episode",
            "seriesName": "Series",
            "sourceLabel": None,
            "audioTrackOverride": None,
            "audioOnly": audio_only,
            "cacheDir": "/cache",
            "nativeLibraryDir": "/native",
            "configSnapshot": {"settings": {}},
        },
    }

    assert list(validator.iter_errors(message)) == []

    missing = deepcopy(message)
    del missing["payload"]["audioOnly"]
    assert list(validator.iter_errors(missing))

    non_boolean = deepcopy(message)
    non_boolean["payload"]["audioOnly"] = 1
    assert list(validator.iter_errors(non_boolean))


def test_terminal_error_fault_id_is_optional_and_opaque(
    schemas: dict[str, dict[str, Any]],
) -> None:
    validator = Draft202012Validator(schemas["mining"], registry=_cross_schema_registry(schemas))

    def terminal(error: dict[str, Any]) -> dict[str, Any]:
        return {
            "schemaVersion": 1,
            "type": "mining.terminal",
            "payload": {
                "runId": "run_" + "a" * 32,
                "outcome": "failed",
                "result": None,
                "error": error,
            },
        }

    base = {"code": "internal_error", "message": "Internal mining failure"}
    assert list(validator.iter_errors(terminal(base))) == []
    assert list(validator.iter_errors(terminal({**base, "faultId": "f0123abcd"}))) == []
    for malformed in ("f7a3c91", "f0123abcde", "0123abcd", "fZZZZZZZZ", "F7A3C91E", ""):
        assert list(validator.iter_errors(terminal({**base, "faultId": malformed}))), malformed


def test_tokenizer_protocol_corpus_freezes_complete_messages(
    schemas: dict[str, dict[str, Any]],
) -> None:
    corpus = json.loads(TOKENIZER_PROTOCOL_CORPUS.read_text(encoding="utf-8"))
    assert corpus["version"] == 1
    validator = Draft202012Validator(schemas["tokenizer"])

    valid_types: set[str] = set()
    for case in corpus["valid"]:
        message = case["message"]
        errors = list(validator.iter_errors(message))
        assert errors == [], f"{case['name']}: {errors}"
        raw = json.dumps(message, ensure_ascii=False, separators=(",", ":"))
        decoded = decode_envelope(raw, expected_type=message["type"])
        assert decoded.payload == message["payload"]
        valid_types.add(message["type"])

    assert valid_types == {"tokenizer.configure", "tokenizer.ready"}
    for case in corpus["invalid"]:
        assert list(validator.iter_errors(case["message"])), case["name"]


def test_engine_event_valid_and_rejected_corpora_freeze_callback_messages(
    schemas: dict[str, dict[str, Any]],
) -> None:
    corpus = json.loads(ENGINE_EVENTS_CORPUS.read_text(encoding="utf-8"))
    assert corpus["version"] == 1
    validator = Draft202012Validator(schemas["engine_events"], registry=_cross_schema_registry(schemas))

    valid_types: set[str] = set()
    presenter_kinds: set[str] = set()
    for case in corpus["valid"]:
        message = case["message"]
        errors = list(validator.iter_errors(message))
        assert errors == [], f"{case['name']}: {errors}"
        raw = json.dumps(message, ensure_ascii=False, separators=(",", ":"))
        decoded = decode_envelope(raw, expected_type=message["type"])
        assert decoded.payload == message["payload"]
        valid_types.add(message["type"])
        if message["type"] == "presenter.event":
            presenter_kinds.add(message["payload"]["kind"])

    assert valid_types == {
        "progress.start",
        "progress.update",
        "progress.complete",
        "progress.error",
        "presenter.event",
    }
    assert presenter_kinds == {
        "info",
        "success",
        "warning",
        "error",
        "validation",
        "processingResult",
    }
    for case in corpus["invalid"]:
        assert list(validator.iter_errors(case["message"])), case["name"]


def test_progress_stage_contract_rejects_index_above_total(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "index": 2,
        "total": 1,
        "name": "Extracting media",
    }
    message = {"schemaVersion": 1, "type": "progress.stage", "payload": payload}

    Draft202012Validator(
        schemas["engine_events"],
        registry=_cross_schema_registry(schemas),
    ).validate(message)
    with pytest.raises(BridgeProtocolError, match="1 <= index <= total <= 32"):
        encode_message("progress.stage", payload)


def test_every_progress_and_presenter_emitter_matches_engine_event_schema(
    schemas: dict[str, dict[str, Any]],
) -> None:
    raw_events: list[str] = []

    class Callbacks:
        def onStart(self, raw: str) -> None:
            raw_events.append(raw)

        def onProgress(self, raw: str) -> None:
            raw_events.append(raw)

        def onStage(self, raw: str) -> None:
            raw_events.append(raw)

        def onComplete(self, raw: str) -> None:
            raw_events.append(raw)

        def onError(self, raw: str) -> None:
            raw_events.append(raw)

        def onPresenterEvent(self, raw: str) -> None:
            raw_events.append(raw)

    registry = JobRegistry()
    handle = registry.begin()
    adapters = CallbackAdapters(Callbacks(), registry, handle)
    adapters.progress.on_start(10, "Parsing")
    adapters.progress.on_progress(3, "字幕")
    adapters.progress.on_stage(3, 5, "Extracting media")
    adapters.progress.on_complete()
    adapters.progress.on_error("line 3", "bad input")
    adapters.presenter.show_info("Ready")
    adapters.presenter.show_success("Created")
    adapters.presenter.show_warning("Missing optional data")
    adapters.presenter.show_error("Failed")
    adapters.presenter.show_validation_result(
        {
            "ankiconnectOk": True,
            "ffmpegOk": True,
            "deckExists": True,
            "noteTypeExists": True,
            "issues": [],
            "ffprobeOk": True,
        }
    )
    # The real engine dataclass, not a hand-rolled dict: protocol.processing_result_to_json
    # emits every dataclass field by reflection, so only the real type proves the
    # wire shape still matches the schema after an engine re-pin.
    from anki_miner.models.processing import ProcessingResult

    adapters.presenter.show_processing_result(
        ProcessingResult(
            total_words_found=1,
            new_words_found=1,
            cards_created=0,
            video_file="/video.mkv",
            subtitle_file="/subtitle.srt",
        )
    )

    validator = Draft202012Validator(schemas["engine_events"], registry=_cross_schema_registry(schemas))
    assert len(raw_events) == 11
    for raw in raw_events:
        validator.validate(json.loads(raw))


def test_whitelist_coverage_never_crosses_the_result_wire(
    schemas: dict[str, dict[str, Any]],
) -> None:
    """A run with a whitelist in effect still produces a terminal Kotlin can decode.

    The engine stamps ``whitelist_coverage`` (frozensets) on every result while a
    whitelist is active. Serialised, it would either fail on the frozensets or
    add a key the exact-key Kotlin decoder rejects; either way the run would read
    as failed after its cards were written.
    """
    from android_bridge import mining
    from anki_miner.models.processing import ProcessingResult, WhitelistCoverage

    result = ProcessingResult(
        total_words_found=2,
        new_words_found=1,
        cards_created=1,
        card_ids=[7],
        mined_forms=["猫"],
        video_file="/video.mkv",
        subtitle_file="/subtitle.srt",
        whitelist_coverage=WhitelistCoverage(
            entries=frozenset({"猫", "犬"}),
            mined=frozenset({"猫"}),
            known=frozenset({"犬"}),
        ),
    )

    _outcome, raw_terminal = mining._result_terminal("run_" + "a" * 32, result)
    terminal = json.loads(raw_terminal)
    Draft202012Validator(schemas["mining"], registry=_cross_schema_registry(schemas)).validate(terminal)
    assert "whitelistCoverage" not in terminal["payload"]["result"]
    assert terminal["payload"]["result"]["cardIds"] == [7]

    raw_events: list[str] = []

    class Callbacks:
        def onPresenterEvent(self, raw: str) -> None:
            raw_events.append(raw)

    registry = JobRegistry()
    adapters = CallbackAdapters(Callbacks(), registry, registry.begin())
    adapters.presenter.show_processing_result(result)

    assert len(raw_events) == 1
    event = json.loads(raw_events[0])
    Draft202012Validator(schemas["engine_events"], registry=_cross_schema_registry(schemas)).validate(event)
    assert "whitelistCoverage" not in event["payload"]["result"]


def test_not_mined_report_and_its_language_cross_the_result_wire(
    schemas: dict[str, dict[str, Any]],
) -> None:
    """Every result carries both since v3.8.0: the terminal and the presenter event validate.

    ``not_mined`` maps an Enum to frozensets, which has no JSON form of its own;
    the bridge sends its ordered groups instead, and Kotlin decodes a result
    against an exact key set.
    """
    from android_bridge import mining
    from anki_miner.models.processing import NotMinedReason, NotMinedReport, ProcessingResult

    result = ProcessingResult(
        total_words_found=2,
        new_words_found=1,
        cards_created=1,
        card_ids=[7],
        mined_forms=["猫"],
        mined_forms_language="ja",
        video_file="/video.mkv",
        subtitle_file="/subtitle.srt",
        not_mined=NotMinedReport.from_drops({"犬": NotMinedReason.KNOWN}, mined=frozenset({"猫"})),
    )

    _outcome, raw_terminal = mining._result_terminal("run_" + "a" * 32, result)
    terminal = json.loads(raw_terminal)
    Draft202012Validator(schemas["mining"], registry=_cross_schema_registry(schemas)).validate(terminal)
    assert terminal["payload"]["result"]["notMined"] == [{"reason": "known", "forms": ["犬"]}]
    assert terminal["payload"]["result"]["minedFormsLanguage"] == "ja"
    assert terminal["payload"]["result"]["minedForms"] == ["猫"]

    raw_events: list[str] = []

    class Callbacks:
        def onPresenterEvent(self, raw: str) -> None:
            raw_events.append(raw)

    registry = JobRegistry()
    adapters = CallbackAdapters(Callbacks(), registry, registry.begin())
    adapters.presenter.show_processing_result(result)

    event = json.loads(raw_events[0])
    Draft202012Validator(schemas["engine_events"], registry=_cross_schema_registry(schemas)).validate(event)
    assert event["payload"]["result"]["notMined"] == [{"reason": "known", "forms": ["犬"]}]


def test_not_mined_reason_enum_is_the_engines_in_declaration_order(
    schemas: dict[str, dict[str, Any]],
) -> None:
    """Kotlin pins its ``NotMinedReason`` to this enum; the engine is the authority for both."""
    from anki_miner.models.processing import NotMinedReason

    group = schemas["mining"]["$defs"]["notMinedGroup"]
    assert group["properties"]["reason"]["enum"] == [reason.value for reason in NotMinedReason]


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("notMined", [{"reason": "typo", "forms": ["猫"]}]),
        ("notMined", [{"reason": "known", "forms": []}]),
        ("notMined", [{"reason": "known", "forms": ["猫"], "extra": True}]),
        ("minedFormsLanguage", "JA"),
        ("minedFormsLanguage", "japanese"),
    ],
)
def test_processing_result_schema_rejects_a_malformed_report_or_language(
    schemas: dict[str, dict[str, Any]],
    field: str,
    value: object,
) -> None:
    from android_bridge import mining
    from anki_miner.models.processing import ProcessingResult

    _outcome, raw_terminal = mining._result_terminal("run_" + "a" * 32, ProcessingResult(1, 0, 0))
    terminal = json.loads(raw_terminal)
    validator = Draft202012Validator(schemas["mining"], registry=_cross_schema_registry(schemas))
    validator.validate(terminal)
    terminal["payload"]["result"][field] = value
    assert list(validator.iter_errors(terminal))


def test_anki_limits_v1_manifest_freezes_exact_units_and_values() -> None:
    assert ANKI_LIMITS_V1 == {
        "schemaVersion": 1,
        "units": {
            "codePoints": "Unicode scalar values counted by JSON Schema maxLength",
            "items": "array entries",
            "utf8Bytes": ("bytes after strict UTF-8 encoding of the decoded string or complete JSON envelope"),
        },
        "wire": {"numericTokenMaxChars": 1000},
        "names": {
            "deck": {"maxCodePoints": 1024, "maxUtf8Bytes": 1024},
            "model": {"maxCodePoints": 1024, "maxUtf8Bytes": 1024},
            "field": {"maxCodePoints": 256, "maxUtf8Bytes": 256},
            "targetFields": {"maxItems": 64, "maxTotalUtf8Bytes": 16384},
            "excludedDecks": {"maxItems": 256, "maxTotalUtf8Bytes": 65536},
        },
        "targetModel": {
            "allowedType": 0,
            "maxTemplates": 64,
            "cssMaxUtf8Bytes": 262144,
            "latexPreMaxUtf8Bytes": 262144,
            "latexPostMaxUtf8Bytes": 262144,
            "templateQuestionFormatMaxUtf8Bytes": 262144,
            "templateAnswerFormatMaxUtf8Bytes": 262144,
            "templateBrowserQuestionFormatMaxUtf8Bytes": 262144,
            "templateBrowserAnswerFormatMaxUtf8Bytes": 262144,
            "providerTextTotalMaxUtf8Bytes": 4194304,
        },
        "verifyTarget": {
            "requestEnvelopeMaxUtf8Bytes": 65536,
            "resultEnvelopeMaxUtf8Bytes": 65536,
        },
        "scanFirstFields": {
            "requestEnvelopeMaxUtf8Bytes": 16777216,
            "resultEnvelopeMaxUtf8Bytes": 2097152,
            "duplicateKeyMaxCodePoints": 4096,
            "duplicateFirstFieldMaxCodePoints": 16384,
            "duplicateCandidatesMaxItems": 100,
            "duplicateHitsPerCandidateMaxItems": 100,
            "duplicateHitsTotalMaxItems": 1000,
            "firstFieldMaxCodePoints": 65536,
            "firstFieldMaxUtf8Bytes": 65536,
            "duplicateHitsTotalMaxUtf8Bytes": 1048576,
            "knownPageMaxItems": 256,
            "knownPageMaxUtf8Bytes": 262144,
            "knownTotalScannedExcludedRows": 1000000,
            "knownCursorMaxCodePoints": 1024,
            "knownCursorMaxUtf8Bytes": 1024,
            "noteTypesMaxItems": 1024,
            "noteTypesMaxUtf8Bytes": 524288,
        },
        "storeMedia": {
            "requestEnvelopeMaxUtf8Bytes": 2097152,
            "resultEnvelopeMaxUtf8Bytes": 524288,
            "maxAssets": 50,
            "maxAssetBytes": 67108864,
            "maxTotalBytes": 67108864,
            "filenameMaxCodePoints": 1024,
            "filenameMaxUtf8Bytes": 1024,
            "sourcePathMaxCodePoints": 4096,
            "sourcePathMaxUtf8Bytes": 4096,
        },
        "createNotes": {
            "requestEnvelopeMaxUtf8Bytes": 524288,
            "resultEnvelopeMaxUtf8Bytes": 524288,
            "maxNotes": 100,
            "maxFieldsPerNote": 64,
            "maxCardsPerNote": 64,
            "fieldNameMaxUtf8Bytes": 256,
            "fieldValueMaxCodePoints": 98304,
            "fieldValueMaxUtf8Bytes": 98304,
            "maxTagsPerNote": 64,
            "tagMaxCodePoints": 256,
            "tagMaxUtf8Bytes": 256,
            "tagsPerNoteMaxUtf8Bytes": 8192,
            "noteContentMaxUtf8Bytes": 131072,
            "callbackContentMaxUtf8Bytes": 393216,
            "maxMediaBindingsPerNote": 8000,
            "maxMediaBindingsTotal": 8000,
        },
        "releaseRunState": {
            "requestEnvelopeMaxUtf8Bytes": 16384,
            "resultEnvelopeMaxUtf8Bytes": 16384,
        },
        "createCall": {
            "maxSourceItems": 2000,
            "sourceMaxUtf8Bytes": 16777216,
            "builtNotesMaxUtf8Bytes": 16777216,
            "maxMediaReferences": 8000,
            "mediaWorkMaxBytes": 536870912,
        },
    }
    assert ANKI_ENVELOPE_LIMITS_V1 == {
        "verifyTarget": (65536, 65536),
        "scanFirstFields": (16777216, 2097152),
        "storeMedia": (2097152, 524288),
        "createNotes": (524288, 524288),
        "releaseRunState": (16384, 16384),
    }
    assert ANKI_LIMITS_V1["names"]["targetFields"]["maxItems"] == (ANKI_LIMITS_V1["createNotes"]["maxFieldsPerNote"])
    assert ANKI_LIMITS_V1["names"]["field"]["maxUtf8Bytes"] == (ANKI_LIMITS_V1["createNotes"]["fieldNameMaxUtf8Bytes"])
    assert ANKI_LIMITS_V1["targetModel"]["allowedType"] == 0
    assert ANKI_LIMITS_V1["targetModel"]["maxTemplates"] == ANKI_LIMITS_V1["createNotes"]["maxCardsPerNote"]


_SchemaPath = tuple[str | int, ...]
_ManifestPath = tuple[str, ...]
_LimitBinding = tuple[_ManifestPath, _SchemaPath, int]


# Every numeric upper bound or numeric wire constant in anki.schema.json is
# listed exactly once. The final integer is an explicit derivation offset;
# occurrence indexes are the only derived values (maxItems - 1).
_ANKI_SCHEMA_LIMIT_BINDINGS: tuple[_LimitBinding, ...] = (
    (
        ("names", "deck", "maxCodePoints"),
        ("$defs", "deckName", "allOf", 1, "maxLength"),
        0,
    ),
    (
        ("names", "model", "maxCodePoints"),
        ("$defs", "modelName", "allOf", 1, "maxLength"),
        0,
    ),
    (
        ("names", "field", "maxCodePoints"),
        ("$defs", "fieldName", "allOf", 1, "maxLength"),
        0,
    ),
    (("storeMedia", "filenameMaxCodePoints"), ("$defs", "filename", "maxLength"), 0),
    (
        ("storeMedia", "filenameMaxCodePoints"),
        ("$defs", "mediaBasename", "maxLength"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateKeyMaxCodePoints"),
        ("$defs", "duplicateKey", "maxLength"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateFirstFieldMaxCodePoints"),
        ("$defs", "duplicateCandidate", "properties", "firstField", "maxLength"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateFirstFieldMaxCodePoints"),
        ("$defs", "createDuplicateCandidate", "properties", "firstField", "maxLength"),
        0,
    ),
    (
        ("createNotes", "maxNotes"),
        ("$defs", "createDuplicateCandidate", "properties", "occurrence", "maximum"),
        -1,
    ),
    (
        ("names", "targetFields", "maxItems"),
        ("$defs", "verifyTargetRequest", "properties", "requiredFields", "maxItems"),
        0,
    ),
    (
        ("names", "targetFields", "maxItems"),
        ("$defs", "verifyTargetResult", "properties", "fieldNames", "maxItems"),
        0,
    ),
    (
        ("names", "excludedDecks", "maxItems"),
        ("$defs", "knownVocabularyScope", "properties", "excludedDecks", "maxItems"),
        0,
    ),
    (
        ("scanFirstFields", "knownPageMaxItems"),
        (
            "$defs",
            "knownVocabularyScope",
            "properties",
            "limits",
            "properties",
            "maxScannedNotes",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "knownPageMaxItems"),
        (
            "$defs",
            "knownVocabularyScope",
            "properties",
            "limits",
            "properties",
            "maxItems",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "firstFieldMaxUtf8Bytes"),
        (
            "$defs",
            "knownVocabularyScope",
            "properties",
            "limits",
            "properties",
            "maxItemUtf8Bytes",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "knownPageMaxUtf8Bytes"),
        (
            "$defs",
            "knownVocabularyScope",
            "properties",
            "limits",
            "properties",
            "maxTotalUtf8Bytes",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "knownCursorMaxCodePoints"),
        ("$defs", "knownVocabularyCursor", "properties", "token", "maxLength"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateCandidatesMaxItems"),
        ("$defs", "duplicateScope", "properties", "candidates", "maxItems"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateCandidatesMaxItems"),
        ("$defs", "duplicateScope", "properties", "occurrences", "maxItems"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateCandidatesMaxItems"),
        ("$defs", "duplicateScope", "properties", "occurrences", "items", "maximum"),
        -1,
    ),
    (
        ("scanFirstFields", "duplicateHitsPerCandidateMaxItems"),
        (
            "$defs",
            "duplicateScope",
            "properties",
            "limits",
            "properties",
            "maxHitsPerCandidate",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "duplicateHitsTotalMaxItems"),
        (
            "$defs",
            "duplicateScope",
            "properties",
            "limits",
            "properties",
            "maxTotalHits",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "firstFieldMaxUtf8Bytes"),
        (
            "$defs",
            "duplicateScope",
            "properties",
            "limits",
            "properties",
            "maxItemUtf8Bytes",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "duplicateHitsTotalMaxUtf8Bytes"),
        (
            "$defs",
            "duplicateScope",
            "properties",
            "limits",
            "properties",
            "maxTotalUtf8Bytes",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "noteTypesMaxItems"),
        ("$defs", "knownVocabularyScope", "properties", "fieldOrdinals", "maxItems"),
        0,
    ),
    (
        ("names", "targetFields", "maxItems"),
        ("$defs", "knownFieldOrdinals", "properties", "ordinals", "maxItems"),
        0,
    ),
    (
        ("names", "targetFields", "maxItems"),
        ("$defs", "knownFieldOrdinals", "properties", "ordinals", "items", "maximum"),
        -1,
    ),
    (
        ("scanFirstFields", "noteTypesMaxItems"),
        ("$defs", "noteTypesScope", "properties", "limits", "properties", "maxItems", "const"),
        0,
    ),
    (
        ("scanFirstFields", "noteTypesMaxUtf8Bytes"),
        ("$defs", "noteTypesScope", "properties", "limits", "properties", "maxTotalUtf8Bytes", "const"),
        0,
    ),
    (
        ("scanFirstFields", "knownPageMaxItems"),
        ("$defs", "scanFirstFieldsResult", "properties", "notes", "maxItems"),
        0,
    ),
    (
        ("names", "targetFields", "maxItems"),
        ("$defs", "knownNote", "properties", "fields", "maxItems"),
        0,
    ),
    (
        ("scanFirstFields", "firstFieldMaxCodePoints"),
        ("$defs", "knownNote", "properties", "fields", "items", "maxLength"),
        0,
    ),
    (
        ("scanFirstFields", "noteTypesMaxItems"),
        ("$defs", "noteTypesResult", "properties", "noteTypes", "maxItems"),
        0,
    ),
    (
        ("names", "targetFields", "maxItems"),
        ("$defs", "noteTypeFields", "properties", "fieldNames", "maxItems"),
        0,
    ),
    (
        ("scanFirstFields", "knownPageMaxItems"),
        ("$defs", "scanFirstFieldsResult", "properties", "scannedNotes", "maximum"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateCandidatesMaxItems"),
        (
            "$defs",
            "duplicateLookupResult",
            "properties",
            "rawFirstFieldHits",
            "maxItems",
        ),
        0,
    ),
    (
        ("scanFirstFields", "duplicateHitsPerCandidateMaxItems"),
        (
            "$defs",
            "duplicateLookupResult",
            "properties",
            "rawFirstFieldHits",
            "items",
            "maxItems",
        ),
        0,
    ),
    (
        ("scanFirstFields", "firstFieldMaxCodePoints"),
        (
            "$defs",
            "duplicateLookupResult",
            "properties",
            "rawFirstFieldHits",
            "items",
            "items",
            "properties",
            "firstField",
            "maxLength",
        ),
        0,
    ),
    (
        ("storeMedia", "sourcePathMaxCodePoints"),
        ("$defs", "mediaAsset", "properties", "sourcePath", "maxLength"),
        0,
    ),
    (
        ("storeMedia", "maxAssetBytes"),
        ("$defs", "mediaAsset", "properties", "expectedSizeBytes", "maximum"),
        0,
    ),
    (
        ("storeMedia", "maxAssets"),
        ("$defs", "storeMediaLimits", "properties", "maxAssets", "const"),
        0,
    ),
    (
        ("storeMedia", "maxAssetBytes"),
        ("$defs", "storeMediaLimits", "properties", "maxAssetBytes", "const"),
        0,
    ),
    (
        ("storeMedia", "maxTotalBytes"),
        ("$defs", "storeMediaLimits", "properties", "maxTotalBytes", "const"),
        0,
    ),
    (
        ("storeMedia", "maxAssets"),
        ("$defs", "storeMediaRequest", "properties", "assets", "maxItems"),
        0,
    ),
    (
        ("storeMedia", "maxAssets"),
        ("$defs", "storeMediaResult", "properties", "results", "maxItems"),
        0,
    ),
    (
        ("createNotes", "maxFieldsPerNote"),
        ("$defs", "note", "properties", "fields", "maxProperties"),
        0,
    ),
    (
        ("createNotes", "fieldValueMaxCodePoints"),
        ("$defs", "note", "properties", "fields", "additionalProperties", "maxLength"),
        0,
    ),
    (
        ("createNotes", "maxTagsPerNote"),
        ("$defs", "note", "properties", "tags", "maxItems"),
        0,
    ),
    (
        ("createNotes", "maxMediaBindingsPerNote"),
        ("$defs", "note", "properties", "mediaBindings", "maxItems"),
        0,
    ),
    (
        ("createNotes", "tagMaxCodePoints"),
        ("$defs", "note", "properties", "tags", "items", "allOf", 1, "maxLength"),
        0,
    ),
    (
        ("createNotes", "maxNotes"),
        ("$defs", "createNotesLimits", "properties", "maxNotes", "const"),
        0,
    ),
    (
        ("createNotes", "maxFieldsPerNote"),
        ("$defs", "createNotesLimits", "properties", "maxFieldsPerNote", "const"),
        0,
    ),
    (
        ("createNotes", "maxCardsPerNote"),
        ("$defs", "createNotesLimits", "properties", "maxCardsPerNote", "const"),
        0,
    ),
    (
        ("createNotes", "fieldNameMaxUtf8Bytes"),
        ("$defs", "createNotesLimits", "properties", "maxFieldNameUtf8Bytes", "const"),
        0,
    ),
    (
        ("createNotes", "fieldValueMaxUtf8Bytes"),
        ("$defs", "createNotesLimits", "properties", "maxFieldValueUtf8Bytes", "const"),
        0,
    ),
    (
        ("createNotes", "maxTagsPerNote"),
        ("$defs", "createNotesLimits", "properties", "maxTagsPerNote", "const"),
        0,
    ),
    (
        ("createNotes", "tagMaxUtf8Bytes"),
        ("$defs", "createNotesLimits", "properties", "maxTagUtf8Bytes", "const"),
        0,
    ),
    (
        ("createNotes", "tagsPerNoteMaxUtf8Bytes"),
        (
            "$defs",
            "createNotesLimits",
            "properties",
            "maxTagsUtf8BytesPerNote",
            "const",
        ),
        0,
    ),
    (
        ("createNotes", "noteContentMaxUtf8Bytes"),
        (
            "$defs",
            "createNotesLimits",
            "properties",
            "maxNoteContentUtf8Bytes",
            "const",
        ),
        0,
    ),
    (
        ("createNotes", "callbackContentMaxUtf8Bytes"),
        (
            "$defs",
            "createNotesLimits",
            "properties",
            "maxTotalContentUtf8Bytes",
            "const",
        ),
        0,
    ),
    (
        ("createNotes", "maxMediaBindingsPerNote"),
        (
            "$defs",
            "createNotesLimits",
            "properties",
            "maxMediaBindingsPerNote",
            "const",
        ),
        0,
    ),
    (
        ("createNotes", "maxMediaBindingsTotal"),
        (
            "$defs",
            "createNotesLimits",
            "properties",
            "maxMediaBindingsTotal",
            "const",
        ),
        0,
    ),
    (
        ("createNotes", "requestEnvelopeMaxUtf8Bytes"),
        ("$defs", "createNotesLimits", "properties", "maxEnvelopeUtf8Bytes", "const"),
        0,
    ),
    (
        ("scanFirstFields", "duplicateHitsPerCandidateMaxItems"),
        (
            "$defs",
            "createSnapshotLimits",
            "properties",
            "maxNoteIdsPerCandidate",
            "const",
        ),
        0,
    ),
    (
        ("scanFirstFields", "duplicateHitsTotalMaxItems"),
        ("$defs", "createSnapshotLimits", "properties", "maxTotalNoteIds", "const"),
        0,
    ),
    (
        ("createNotes", "maxNotes"),
        ("$defs", "createNotesRequest", "properties", "notes", "maxItems"),
        0,
    ),
    (
        ("createNotes", "maxNotes"),
        ("$defs", "createNotesResult", "properties", "results", "maxItems"),
        0,
    ),
)


def _path_value(root: Any, path: tuple[str | int, ...]) -> Any:
    value = root
    for component in path:
        value = value[component]
    return value


def _numeric_schema_bound_paths(value: Any, path: _SchemaPath = ()) -> set[_SchemaPath]:
    result: set[_SchemaPath] = set()
    if isinstance(value, dict):
        for key, child in value.items():
            child_path = (*path, key)
            if key in {"maxLength", "maxItems", "maxProperties", "maximum", "const"} and type(child) is int:
                result.add(child_path)
            result.update(_numeric_schema_bound_paths(child, child_path))
    elif isinstance(value, list):
        for index, child in enumerate(value):
            result.update(_numeric_schema_bound_paths(child, (*path, index)))
    return result


def _schema_limit_mismatches(schema: dict[str, Any]) -> list[str]:
    mismatches: list[str] = []
    for manifest_path, schema_path, offset in _ANKI_SCHEMA_LIMIT_BINDINGS:
        expected = _path_value(ANKI_LIMITS_V1, manifest_path) + offset
        actual = _path_value(schema, schema_path)
        if actual != expected:
            mismatches.append(
                f"{'/'.join(map(str, schema_path))}: {actual} != {expected} from {'/'.join(manifest_path)}"
            )
    return mismatches


def test_every_anki_schema_numeric_bound_is_mapped_to_limits_manifest(
    schemas: dict[str, dict[str, Any]],
) -> None:
    schema_paths = [binding[1] for binding in _ANKI_SCHEMA_LIMIT_BINDINGS]
    assert len(schema_paths) == len(set(schema_paths))
    assert set(schema_paths) == _numeric_schema_bound_paths(schemas["anki"])
    assert _schema_limit_mismatches(schemas["anki"]) == []


def test_anki_schema_limit_drift_is_reported_at_the_exact_path(
    schemas: dict[str, dict[str, Any]],
) -> None:
    drifted = deepcopy(schemas["anki"])
    drifted["$defs"]["knownVocabularyCursor"]["properties"]["token"]["maxLength"] += 1

    assert _schema_limit_mismatches(drifted) == [
        "$defs/knownVocabularyCursor/properties/token/maxLength: 1025 != 1024 "
        "from scanFirstFields/knownCursorMaxCodePoints"
    ]


def test_create_notes_card_limit_is_required_and_exact(
    schemas: dict[str, dict[str, Any]],
) -> None:
    limits_schema = schemas["anki"]["$defs"]["createNotesLimits"]
    limits = {
        "maxNotes": 100,
        "maxFieldsPerNote": 64,
        "maxCardsPerNote": 64,
        "maxFieldNameUtf8Bytes": 256,
        "maxFieldValueUtf8Bytes": 98304,
        "maxTagsPerNote": 64,
        "maxTagUtf8Bytes": 256,
        "maxTagsUtf8BytesPerNote": 8192,
        "maxNoteContentUtf8Bytes": 131072,
        "maxTotalContentUtf8Bytes": 393216,
        "maxMediaBindingsPerNote": 8000,
        "maxMediaBindingsTotal": 8000,
        "maxEnvelopeUtf8Bytes": 524288,
    }
    validator = Draft202012Validator(limits_schema)
    validator.validate(limits)

    for invalid in (63, 65, None):
        candidate = dict(limits)
        if invalid is None:
            candidate.pop("maxCardsPerNote")
        else:
            candidate["maxCardsPerNote"] = invalid
        with pytest.raises(ValidationError):
            validator.validate(candidate)


def test_provider_model_text_limits_are_explicit_local_constants() -> None:
    target = ANKI_LIMITS_V1["targetModel"]
    per_value_keys = {
        "cssMaxUtf8Bytes",
        "latexPreMaxUtf8Bytes",
        "latexPostMaxUtf8Bytes",
        "templateQuestionFormatMaxUtf8Bytes",
        "templateAnswerFormatMaxUtf8Bytes",
        "templateBrowserQuestionFormatMaxUtf8Bytes",
        "templateBrowserAnswerFormatMaxUtf8Bytes",
    }

    assert {target[key] for key in per_value_keys} == {262144}
    assert target["providerTextTotalMaxUtf8Bytes"] == 4194304


def test_note_media_bindings_and_release_acknowledgement_are_strict(
    schemas: dict[str, dict[str, Any]],
) -> None:
    note_validator = Draft202012Validator(
        {
            "$schema": schemas["anki"]["$schema"],
            "$ref": "#/$defs/note",
            "$defs": schemas["anki"]["$defs"],
        }
    )
    note = {
        "clientNoteId": "note_" + "d" * 32,
        "fields": {"Expression": "猫"},
        "tags": [],
        "mediaBindings": [
            {
                "assetId": "asset_" + "c" * 32,
                "actualFilename": "voice_provider.opus",
            }
        ],
        "duplicateCandidate": {
            "key": "猫",
            "firstField": "猫",
            "occurrence": 0,
        },
    }
    note_validator.validate(note)

    for mutation in ("missing", "unknown", "markup", "mixedCaseMarkup"):
        invalid = deepcopy(note)
        if mutation == "missing":
            invalid.pop("mediaBindings")
        elif mutation == "unknown":
            invalid["mediaBindings"][0]["unexpected"] = True
        elif mutation == "markup":
            invalid["mediaBindings"][0]["actualFilename"] = "[sound:x.opus]"
        else:
            invalid["mediaBindings"][0]["actualFilename"] = "<ImG src=x>"
        with pytest.raises(ValidationError):
            note_validator.validate(invalid)

    release_validator = Draft202012Validator(
        {
            "$schema": schemas["anki"]["$schema"],
            "$ref": "#/$defs/releaseRunStateRequest",
            "$defs": schemas["anki"]["$defs"],
        }
    )
    release = {
        "runId": "run_" + "a" * 32,
        "requestId": "anki_" + "b" * 32,
        "acknowledgeTerminalResponses": False,
    }
    release_validator.validate(release)
    for invalid_value in (None, 0, "false"):
        invalid = dict(release)
        if invalid_value is None:
            invalid.pop("acknowledgeTerminalResponses")
        else:
            invalid["acknowledgeTerminalResponses"] = invalid_value
        with pytest.raises(ValidationError):
            release_validator.validate(invalid)


def test_schema_code_point_bound_is_distinct_from_runtime_utf8_bound(
    schemas: dict[str, dict[str, Any]],
) -> None:
    path_limit = ANKI_LIMITS_V1["storeMedia"]["sourcePathMaxUtf8Bytes"]
    multibyte_path = "/" + "界" * (path_limit // 3 + 1)
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "anki_" + "b" * 32,
        "assets": [
            {
                "assetId": "asset_" + "c" * 32,
                "sourcePath": multibyte_path,
                "preferredName": "media",
                "requestedFilename": "media.opus",
                "purpose": "card",
                "mediaKind": "audio",
                "expectedSizeBytes": 0,
                "expectedSha256": "0" * 64,
            }
        ],
        "limits": {
            "maxAssets": 50,
            "maxAssetBytes": 67108864,
            "maxTotalBytes": 67108864,
        },
    }

    assert len(multibyte_path) < path_limit
    assert len(multibyte_path.encode("utf-8")) > path_limit
    Draft202012Validator(schemas["anki"]).validate(payload)

    payload["assets"][0]["sourcePath"] = "/" + "x" * path_limit
    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["anki"]).validate(payload)


@pytest.mark.parametrize(
    "case",
    _source_path_cases(),
    ids=lambda case: case["id"],
)
def test_media_source_path_schema_matches_shared_contract_corpus(
    case: dict[str, Any], schemas: dict[str, dict[str, Any]]
) -> None:
    source_path_schema = schemas["anki"]["$defs"]["mediaAsset"]["properties"]["sourcePath"]
    errors = list(Draft202012Validator(source_path_schema).iter_errors(case["path"]))

    assert (not errors) is case["schemaValid"]


def test_representative_full_config_message_validates_and_maps(
    schemas: dict[str, dict[str, Any]],
    initialized_bridge_home: Path,
    tmp_path: Path,
) -> None:
    payload = _full_config_payload(initialized_bridge_home)
    raw = encode_message("config.snapshot", payload)
    validated = _validated_payload(
        raw,
        "config.snapshot",
        envelope_validator=Draft202012Validator(schemas["envelope"]),
        payload_validator=Draft202012Validator(schemas["config"]),
    )
    mapped = map_config_json(
        raw,
        str(initialized_bridge_home),
        str(tmp_path / "cache"),
        str(tmp_path / "native"),
    )

    assert validated == payload
    assert mapped.engine_config.audio_format == "opus"
    # Expression audio comes only from imported local packs; the snapshot's
    # pack order is the source-priority order, with nothing injected ahead.
    assert mapped.engine_config.expression_audio_chain[0].kind == "pack"
    assert mapped.engine_config.expression_audio_chain[0].pack_id == "local-audio"
    assert len(mapped.engine_config.expression_audio_chain) == 1
    assert mapped.engine_config.anki_fields["sentence_translation"] == "Translation"
    assert mapped.engine_config.min_frequency_rank == 500
    assert mapped.engine_config.merge_incomplete_cues is True
    assert mapped.android_tts_enabled is True


def test_config_schema_accepts_blank_desktop_field_mappings(
    schemas: dict[str, dict[str, Any]],
) -> None:
    Draft202012Validator(schemas["config"]).validate(
        {
            "settings": {
                "anki_fields": {"word": "", "sentence": ""},
                "card_type": "click",
                "card_type_marker_fields": {"click": ""},
            }
        }
    )


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("screenshot_animated", "yes"),
        ("screenshot_animated_format", "gif"),
        ("screenshot_animated_clip_duration", 12.0),
        ("screenshot_animated_clip_duration", 0.1),
        ("screenshot_animated_quality", 101),
        ("screenshot_animated_quality", -1),
        ("screenshot_animated_fps", 0),
        ("screenshot_animated_fps", 1.5),
        ("screenshot_animated_height", 0),
    ],
)
def test_config_schema_rejects_out_of_range_animated_screenshot_settings(
    schemas: dict[str, dict[str, Any]],
    initialized_bridge_home: Path,
    field: str,
    value: Any,
) -> None:
    payload = _full_config_payload(initialized_bridge_home)
    payload["settings"][field] = value

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["config"]).validate(payload)


def test_config_schema_matches_excluded_wordset_runtime_domain(
    schemas: dict[str, dict[str, Any]],
) -> None:
    excluded_wordsets = schemas["config"]["$defs"]["settings"]["properties"]["excluded_wordsets"]
    assert excluded_wordsets["maxItems"] == 4
    assert excluded_wordsets["uniqueItems"] is True
    assert set(excluded_wordsets["items"]["enum"]) == {
        "surnames",
        "given-names",
        "place-names",
        "org-product",
    }

    validator = Draft202012Validator(schemas["config"])
    for value in (["surnames", "surnames"], ["unknown"]):
        with pytest.raises(ValidationError):
            validator.validate({"settings": {"excluded_wordsets": value}})


@dataclass
class _FakeWord:
    surface: str = "猫"
    lemma: str = "猫"
    sentence: str = "猫だ"
    start_time: float = 1.0
    end_time: float = 2.0
    duration: float = 1.0
    reading: str = "ねこ"
    expression_reading: str = "ねこ"
    sentence_furigana: str = ""
    sentence_reading: str = "ねこだ"
    pos: str | None = "名詞"
    frequency_rank: int | None = 100
    occurrence_count: int = 1
    sentence_candidates: list[_FakeWord] = field(default_factory=list)

    @property
    def mined_form(self) -> str:
        return self.surface


def _curation_request_payload(
    *,
    frequency_rank: int | None = 100,
    occurrence_count: int = 1,
) -> dict[str, Any]:
    return {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "audioIndex": None,
        "candidates": [
            {
                "candidateId": "candidate_" + "c" * 32,
                "minedForm": "猫",
                "surface": "猫",
                "lemma": "猫",
                "reading": "ねこ",
                "expressionReading": "ねこ",
                "partOfSpeech": "名詞",
                "frequencyRank": frequency_rank,
                "occurrenceCount": occurrence_count,
                "defaultSentenceId": "sentence_" + "d" * 32,
                "sentences": [
                    {
                        "sentenceId": "sentence_" + "d" * 32,
                        "sentence": "猫だ。",
                        "sentenceFurigana": "",
                        "sentenceReading": "ねこだ。",
                        "startTime": 1.0,
                        "endTime": 2.0,
                        "duration": 1.0,
                    }
                ],
            }
        ],
    }


def _curation_request_with_sentence_fields(sentence_fields: dict[str, Any]) -> dict[str, Any]:
    payload = _curation_request_payload()
    payload["candidates"][0]["sentences"][0].update(sentence_fields)
    return payload


def test_curation_schema_accepts_sentence_with_full_page_context(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = _curation_request_with_sentence_fields(
        {"imageEntry": "pages/003.png", "blockBox": [1, 2, 30, 40], "locationLabel": "p.3"}
    )

    Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize(
    "sentence_fields",
    [
        {"imageEntry": "pages/003.png"},
        {"blockBox": [1, 2, 30, 40]},
        {"locationLabel": "p.3"},
        {"imageEntry": "pages/003.png", "blockBox": [1, 2, 30], "locationLabel": "p.3"},
        {"imageEntry": "", "blockBox": [1, 2, 30, 40], "locationLabel": "p.3"},
    ],
    ids=[
        "image-entry-only",
        "block-box-only",
        "location-label-only",
        "block-box-three-elements",
        "empty-image-entry",
    ],
)
def test_curation_schema_rejects_partial_or_invalid_page_context(
    schemas: dict[str, dict[str, Any]],
    sentence_fields: dict[str, Any],
) -> None:
    payload = _curation_request_with_sentence_fields(sentence_fields)

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


def test_curation_schema_accepts_a_sentence_preview(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = _curation_request_with_sentence_fields({"linesBefore": 1, "linesAfter": 2, "translation": "A cat."})

    Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize("audio_index", [None, 0, 3])
def test_curation_schema_accepts_the_run_audio_index(
    schemas: dict[str, dict[str, Any]],
    audio_index: int | None,
) -> None:
    payload = _curation_request_payload()
    payload["audioIndex"] = audio_index

    Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize("audio_index", [-1, 1.5, "1", "missing"])
def test_curation_schema_rejects_an_invalid_or_missing_audio_index(
    schemas: dict[str, dict[str, Any]],
    audio_index: object,
) -> None:
    payload = _curation_request_payload()
    if audio_index == "missing":
        del payload["audioIndex"]
    else:
        payload["audioIndex"] = audio_index

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize(
    "sentence_fields",
    [{"linesBefore": 0}, {"linesAfter": 101}, {"linesAfter": 1.5}, {"translation": ""}, {"translation": None}],
    ids=["zero-count", "count-over-bound", "fractional-count", "empty-translation", "null-translation"],
)
def test_curation_schema_rejects_an_invalid_sentence_preview(
    schemas: dict[str, dict[str, Any]],
    sentence_fields: dict[str, Any],
) -> None:
    payload = _curation_request_with_sentence_fields(sentence_fields)

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize(
    "payload",
    [
        _curation_request_payload(occurrence_count=-1),
        _curation_request_payload(frequency_rank=9223372036854775808),
    ],
    ids=["negative-occurrence-count", "frequency-rank-overflow"],
)
def test_curation_schema_rejects_candidate_integers_kotlin_cannot_carry(
    schemas: dict[str, dict[str, Any]],
    payload: dict[str, Any],
) -> None:
    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize("paged", [False, True], ids=["response", "page-response"])
def test_curation_schema_rejects_duplicate_known_candidate_ids(
    schemas: dict[str, dict[str, Any]],
    paged: bool,
) -> None:
    candidate_id = "candidate_" + "c" * 32
    payload: dict[str, Any] = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [],
        "knownCandidateIds": [candidate_id, candidate_id],
    }
    if paged:
        payload["pageIndex"] = 0

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


def test_generated_curation_request_and_omitted_sentence_id_validate(
    schemas: dict[str, dict[str, Any]],
) -> None:
    registry = JobRegistry()
    handle = registry.begin()
    word = _FakeWord()
    emitted = threading.Event()
    request: list[str] = []
    returned: list[object] = []

    def wait_for_curation() -> None:
        returned.append(
            registry.await_curation(
                handle.run_id,
                [word],
                lambda raw: (request.append(raw), emitted.set()),
            )
        )

    thread = threading.Thread(target=wait_for_curation, daemon=True)
    thread.start()
    try:
        assert emitted.wait(1)
        envelope_validator = Draft202012Validator(schemas["envelope"])
        curation_validator = Draft202012Validator(schemas["curation"])
        request_payload = _validated_payload(
            request[0],
            "curation.request",
            envelope_validator=envelope_validator,
            payload_validator=curation_validator,
        )
        response = encode_message(
            "curation.response",
            {
                "runId": handle.run_id,
                "requestId": request_payload["requestId"],
                "selection": [{"candidateId": request_payload["candidates"][0]["candidateId"]}],
            },
        )
        _validated_payload(
            response,
            "curation.response",
            envelope_validator=envelope_validator,
            payload_validator=curation_validator,
        )
        registry.resolve_curation(response)
        thread.join(1)
    finally:
        try:
            if thread.is_alive():
                registry.cancel(handle.run_id)
        finally:
            thread.join(1)

    assert not thread.is_alive()
    assert returned == [[word]]
    assert returned[0][0] is word


def test_generated_paged_curation_messages_validate(
    schemas: dict[str, dict[str, Any]],
) -> None:
    registry = JobRegistry()
    handle = registry.begin()
    words = [_FakeWord(surface=str(index), lemma=str(index)) for index in range(101)]
    requests: queue.Queue[str] = queue.Queue()
    returned: list[object] = []
    thread = threading.Thread(
        target=lambda: returned.append(registry.await_curation(handle.run_id, words, requests.put)),
        daemon=True,
    )
    envelope_validator = Draft202012Validator(schemas["envelope"])
    curation_validator = Draft202012Validator(schemas["curation"])
    thread.start()
    try:
        for page_index in range(2):
            request_payload = _validated_payload(
                requests.get(timeout=1),
                "curation.page.request",
                envelope_validator=envelope_validator,
                payload_validator=curation_validator,
            )
            response = encode_message(
                "curation.page.response",
                {
                    "runId": handle.run_id,
                    "requestId": request_payload["requestId"],
                    "pageIndex": page_index,
                    "selection": [],
                },
            )
            _validated_payload(
                response,
                "curation.page.response",
                envelope_validator=envelope_validator,
                payload_validator=curation_validator,
            )
            registry.resolve_curation(response)
            accepted = encode_message(
                "curation.page.accepted",
                {
                    "runId": handle.run_id,
                    "requestId": request_payload["requestId"],
                    "pageIndex": page_index,
                    "finalPage": page_index == 1,
                },
            )
            _validated_payload(
                accepted,
                "curation.page.accepted",
                envelope_validator=envelope_validator,
                payload_validator=curation_validator,
            )
        thread.join(1)
    finally:
        if thread.is_alive():
            registry.cancel(handle.run_id)
        thread.join(1)

    assert returned == [[]]


@pytest.mark.parametrize("sentence_id", [None, ""])
def test_null_or_empty_sentence_id_is_schema_invalid(
    schemas: dict[str, dict[str, Any]],
    sentence_id: object,
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [
            {
                "candidateId": "candidate_" + "c" * 32,
                "sentenceId": sentence_id,
            }
        ],
    }

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize(
    "payload",
    [
        {"settings": {"unknown_field": True}},
        {"settings": {"dictionary_chain": [{"kind": "indexed", "enabled": True}]}},
        {"settings": {"frequency_chain": [{"source_id": "freq", "unexpected": True}]}},
        {"settings": {"expression_audio_chain": [{"kind": "jpod101", "pack_id": "not-local"}]}},
        {"settings": {"blacklist_path": "relative/blacklist.txt"}},
        {"settings": {"whitelist_path": ""}},
        {"settings": {"anki_deck_name": ""}},
        {"settings": {"anki_note_type": " Lapis"}},
        {"settings": {"anki_note_type": "Lapis\u200e"}},
        {"settings": {"anki_fields": {"glossary": " Glossary"}}},
        {"settings": {"excluded_decks": [""]}},
        {"settings": {"excluded_decks": ["Known", "Known"]}},
        {"settings": {"min_frequency_rank": -1}},
        {"settings": {"merge_incomplete_cues": 1}},
        {"settings": {"use_sentence_length_filter": True}},
        {"settings": {"secondary_subtitle_enabled": True}},
    ],
)
def test_invalid_config_shapes_are_rejected_by_schema(
    schemas: dict[str, dict[str, Any]],
    payload: dict[str, Any],
) -> None:
    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["config"]).validate(payload)


def test_unknown_curation_map_key_is_schema_invalid(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [
            {
                "candidateId": "candidate_" + "c" * 32,
                "unexpected": True,
            }
        ],
    }

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


def test_selection_line_expansion_bounds_validate(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [
            {
                "candidateId": "candidate_" + "c" * 32,
                "linesBefore": 1,
                "linesAfter": 100,
            }
        ],
    }

    Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize(
    "expansion",
    [
        {"linesBefore": 0},
        {"linesBefore": None},
        {"linesAfter": 101},
        {"linesAfter": "2"},
    ],
)
def test_selection_line_expansion_out_of_bounds_is_schema_invalid(
    schemas: dict[str, dict[str, Any]],
    expansion: dict[str, Any],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [{"candidateId": "candidate_" + "c" * 32, **expansion}],
    }

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


def test_selection_clip_window_with_both_keys_validates(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [
            {
                "candidateId": "candidate_" + "c" * 32,
                "clipStart": 12.4,
                "clipEnd": 15.0,
            }
        ],
    }

    Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize("clip", [{"clipStart": 12.4}, {"clipEnd": 15.0}])
def test_selection_clip_window_requires_both_keys(
    schemas: dict[str, dict[str, Any]],
    clip: dict[str, Any],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [{"candidateId": "candidate_" + "c" * 32, **clip}],
    }

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


def test_selection_clip_window_non_number_is_schema_invalid(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "curation_" + "b" * 32,
        "selection": [
            {
                "candidateId": "candidate_" + "c" * 32,
                "clipStart": "12.4",
                "clipEnd": 15.0,
            }
        ],
    }

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["curation"]).validate(payload)


@pytest.mark.parametrize(
    "payload",
    [
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "deckName": "Japanese::Mining",
            "modelName": "Lapis",
            "requiredFields": ["Expression", "Sentence"],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "deckName": "Japanese::Mining",
            "modelName": "Lapis",
            "requiredFields": [],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "deckId": 1,
            "modelId": 2,
            "fieldNames": ["Expression", "Sentence"],
            "deckCreated": False,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "scope": {
                "kind": "knownVocabulary",
                "excludedDecks": ["Japanese::Known"],
                "fieldOrdinals": [{"modelId": 1700000000001, "ordinals": [0, 2, 8]}],
                "cursor": None,
                "limits": {
                    "maxScannedNotes": 256,
                    "maxItems": 256,
                    "maxItemUtf8Bytes": 65536,
                    "maxTotalUtf8Bytes": 262144,
                },
            },
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "scope": {
                "kind": "duplicates",
                "modelName": "Lapis",
                "firstFieldName": "Expression",
                "candidates": [
                    {"key": "猫", "firstField": "猫"},
                    {"key": "犬", "firstField": "<b>犬</b>"},
                ],
                "occurrences": [0, 1],
                "invalidateBaselineToken": None,
                "limits": {
                    "maxHitsPerCandidate": 100,
                    "maxTotalHits": 1000,
                    "maxItemUtf8Bytes": 65536,
                    "maxTotalUtf8Bytes": 1048576,
                },
            },
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "notes": [
                {"modelId": 1, "fields": ["<b>猫</b>"]},
                {"modelId": 1700000000001, "fields": ["犬が走る。", "[sound:dog.mp3]犬", ""]},
            ],
            "scannedNotes": 2,
            "nextCursor": {"ordinal": 1, "token": "opaque-page-token"},
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "scope": {"kind": "noteTypes", "limits": {"maxItems": 1024, "maxTotalUtf8Bytes": 524288}},
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "noteTypes": [
                {"modelId": 1700000000001, "name": "Migaku Japanese", "fieldNames": ["Sentence", "Target Word"]},
            ],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "rawFirstFieldHits": [
                [{"noteId": 10, "firstField": "<b>猫</b>"}],
                [],
            ],
            "baselineToken": "baseline_" + "e" * 32,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "assets": [
                {
                    "assetId": "asset_" + "c" * 32,
                    "sourcePath": "/data/user/0/app/cache/audio.opus",
                    "preferredName": "猫_ab12cd34ef56",
                    "requestedFilename": "猫_ab12cd34ef56.opus",
                    "purpose": "card",
                    "mediaKind": "audio",
                    "expectedSizeBytes": 5,
                    "expectedSha256": "0" * 64,
                }
            ],
            "limits": {
                "maxAssets": 50,
                "maxAssetBytes": 67108864,
                "maxTotalBytes": 67108864,
            },
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "results": [
                {
                    "assetId": "asset_" + "c" * 32,
                    "status": "stored",
                    "actualFilename": "猫_ab12cd34ef56_provider.opus",
                },
                {
                    "assetId": "asset_" + "d" * 32,
                    "status": "failed",
                    "error": {
                        "code": "media_store_failed",
                        "message": "media insert failed",
                        "retryable": True,
                    },
                },
            ],
            "error": None,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "results": [
                {
                    "assetId": "asset_" + "c" * 32,
                    "status": "uncertain",
                }
            ],
            "error": {
                "code": "post_commit_uncertain",
                "message": "media insert outcome is unknown",
                "retryable": False,
            },
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "deckName": "Japanese::Mining",
            "modelName": "Lapis",
            "firstFieldName": "Expression",
            "baselineToken": "baseline_" + "e" * 32,
            "duplicateScope": {
                "kind": "collection",
                "limits": {
                    "maxNoteIdsPerCandidate": 100,
                    "maxTotalNoteIds": 1000,
                },
            },
            "limits": {
                "maxNotes": 100,
                "maxFieldsPerNote": 64,
                "maxCardsPerNote": 64,
                "maxFieldNameUtf8Bytes": 256,
                "maxFieldValueUtf8Bytes": 98304,
                "maxTagsPerNote": 64,
                "maxTagUtf8Bytes": 256,
                "maxTagsUtf8BytesPerNote": 8192,
                "maxNoteContentUtf8Bytes": 131072,
                "maxTotalContentUtf8Bytes": 393216,
                "maxMediaBindingsPerNote": 8000,
                "maxMediaBindingsTotal": 8000,
                "maxEnvelopeUtf8Bytes": 524288,
            },
            "notes": [
                {
                    "clientNoteId": "note_" + "d" * 32,
                    "fields": {"Expression": "猫", "Sentence": "猫だ"},
                    "tags": ["auto-mined"],
                    "mediaBindings": [],
                    "duplicateCandidate": {
                        "key": "猫",
                        "firstField": "猫",
                        "occurrence": 0,
                    },
                }
            ],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "results": [
                {
                    "clientNoteId": "note_" + "d" * 32,
                    "status": "created",
                    "noteId": 123,
                }
            ],
            "error": None,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "acknowledgeTerminalResponses": True,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "state": "released",
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "state": "deferred",
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "state": "absent",
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "operation": "releaseRunState",
            "code": "internal_error",
            "message": "registry cleanup callback failed",
            "retryable": False,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "operation": "verifyTarget",
            "code": "post_commit_uncertain",
            "message": "deck creation outcome could not be proven",
            "retryable": False,
        },
    ],
)
def test_representative_anki_callback_payloads_validate(
    schemas: dict[str, dict[str, Any]], payload: dict[str, Any]
) -> None:
    Draft202012Validator(schemas["anki"]).validate(payload)


def test_verify_target_result_rejects_deck_created_true(
    schemas: dict[str, dict[str, Any]],
) -> None:
    payload = {
        "runId": "run_" + "a" * 32,
        "requestId": "anki_" + "b" * 32,
        "deckId": 1,
        "modelId": 2,
        "fieldNames": ["Expression"],
        "deckCreated": True,
    }

    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["anki"]).validate(payload)


@pytest.mark.parametrize(
    "payload",
    [
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "deckName": "Mining",
            "modelName": "Lapis",
            "requiredFields": ["Expression"],
            "unexpected": True,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "scope": {
                "kind": "duplicates",
                "modelName": "Lapis",
            },
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "assets": [
                {
                    "assetId": "asset_" + "c" * 32,
                    "sourcePath": "relative/file.mp3",
                    "preferredName": "../file.mp3",
                    "requestedFilename": "file.mp3",
                    "purpose": "card",
                    "mediaKind": "audio",
                }
            ],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "results": [
                {
                    "assetId": "asset_" + "c" * 32,
                    "status": "uncertain",
                    "actualFilename": "must-not-be-known.opus",
                }
            ],
            "error": {
                "code": "post_commit_uncertain",
                "message": "unknown outcome",
                "retryable": False,
            },
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "results": [
                {
                    "clientNoteId": "note_" + "d" * 32,
                    "status": "notAttempted",
                    "noteId": 1,
                }
            ],
            "error": None,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "deckName": " Mining",
            "modelName": "Lapis",
            "requiredFields": ["Expression"],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "deckName": "Mining",
            "modelName": "Lapis\u200e",
            "requiredFields": ["Expression"],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "results": [
                {
                    "assetId": "asset_" + "c" * 32,
                    "status": "stored",
                    "actualFilename": "[sound:clip.opus]",
                }
            ],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "results": [
                {
                    "assetId": "asset_" + "c" * 32,
                    "status": "failed",
                    "error": {
                        "code": "permission_required",
                        "message": "grant permission",
                        "retryable": False,
                    },
                }
            ],
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "released": True,
        },
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "state": "pending",
        },
    ],
)
def test_anki_callback_schema_is_closed(schemas: dict[str, dict[str, Any]], payload: dict[str, Any]) -> None:
    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["anki"]).validate(payload)


# Reviewed marks on the known-vocabulary scan (desktop F-01): the request opts in with the constant
# markReviewed, absent when off, and every returned note then says whether it has a reviewed card.
def _marked_known_scan(**scope: object) -> dict[str, Any]:
    return {
        "runId": "run_" + "a" * 32,
        "requestId": "anki_" + "b" * 32,
        "scope": {
            "kind": "knownVocabulary",
            "excludedDecks": [],
            "fieldOrdinals": [],
            "cursor": None,
            "limits": {
                "maxScannedNotes": 256,
                "maxItems": 256,
                "maxItemUtf8Bytes": 65536,
                "maxTotalUtf8Bytes": 262144,
            },
            "markReviewed": True,
            **scope,
        },
    }


def _marked_known_page(*notes: dict[str, Any]) -> dict[str, Any]:
    return {
        "runId": "run_" + "a" * 32,
        "requestId": "anki_" + "b" * 32,
        "notes": list(notes),
        "scannedNotes": len(notes),
        "nextCursor": None,
    }


def test_known_scan_reviewed_marks_validate(schemas: dict[str, dict[str, Any]]) -> None:
    validator = Draft202012Validator(schemas["anki"])

    validator.validate(_marked_known_scan())
    validator.validate(_marked_known_scan(ignoreSuspended=True))
    validator.validate(
        _marked_known_page(
            {"modelId": 1, "fields": ["猫"], "reviewed": True},
            {"modelId": 1, "fields": ["犬"], "reviewed": False},
        )
    )


@pytest.mark.parametrize(
    "payload",
    [
        _marked_known_scan(markReviewed=False),
        _marked_known_scan(markReviewed="true"),
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "scope": {
                "kind": "noteTypes",
                "limits": {"maxItems": 1024, "maxTotalUtf8Bytes": 524288},
                "markReviewed": True,
            },
        },
        _marked_known_page({"modelId": 1, "fields": ["猫"], "reviewed": 1}),
        _marked_known_page({"modelId": 1, "fields": ["猫"], "reviewed": None}),
        _marked_known_scan(ignoreSuspended=False),
        _marked_known_scan(ignoreSuspended="true"),
        {
            "runId": "run_" + "a" * 32,
            "requestId": "anki_" + "b" * 32,
            "scope": {
                "kind": "noteTypes",
                "limits": {"maxItems": 1024, "maxTotalUtf8Bytes": 524288},
                "ignoreSuspended": True,
            },
        },
    ],
    ids=[
        "mark-false",
        "mark-string",
        "mark-on-note-types",
        "reviewed-integer",
        "reviewed-null",
        "suspended-false",
        "suspended-string",
        "suspended-on-note-types",
    ],
)
def test_known_scan_reviewed_marks_are_strict(schemas: dict[str, dict[str, Any]], payload: dict[str, Any]) -> None:
    with pytest.raises(ValidationError):
        Draft202012Validator(schemas["anki"]).validate(payload)


@pytest.mark.parametrize("literal", ["NaN", "Infinity", "-Infinity"])
def test_validation_pipeline_rejects_non_rfc_numeric_messages(literal: str) -> None:
    raw = '{"schemaVersion":1,"type":"config.snapshot","payload":{"settings":{"subtitle_offset":' + literal + "}}}"

    with pytest.raises(BridgeProtocolError) as error:
        decode_envelope(raw, expected_type="config.snapshot")
    assert error.value.code == "non_finite_number"


def test_provider_identity_uniqueness_is_documented_runtime_refinement(
    schemas: dict[str, dict[str, Any]],
    initialized_bridge_home: Path,
    tmp_path: Path,
) -> None:
    payload = {
        "settings": {
            "frequency_chain": [
                {"source_id": "same-source", "enabled": True},
                {"source_id": "same-source", "enabled": False},
            ]
        }
    }
    Draft202012Validator(schemas["config"]).validate(payload)
    assert "runtime semantic refinement" in schemas["config"]["$comment"]

    with pytest.raises(BridgeProtocolError, match="duplicate source"):
        map_config_settings(
            payload["settings"],
            paths=_android_paths(initialized_bridge_home, tmp_path),
        )


def _android_paths(home: Path, tmp_path: Path) -> AndroidPaths:
    return AndroidPaths(home, tmp_path / "cache", tmp_path / "native")
