from __future__ import annotations

import ast
import json
import logging
import os
from dataclasses import fields, replace
from pathlib import Path

import android_bridge.config_map as config_map
import pytest
from android_bridge.config_map import (
    AndroidPaths,
    exposed_config_fields,
    map_config_json,
    map_config_settings,
)
from android_bridge.protocol import BridgeProtocolError, encode_message


def _paths(tmp_path: Path) -> AndroidPaths:
    return AndroidPaths(Path(os.environ["ANKI_MINER_HOME"]), tmp_path / "cache", tmp_path / "native")


#: Kotlin always sends the note type. The desktop default is "" (nothing chosen), which
#: config_map refuses, so a snapshot that should map names one.
_NOTE_TYPE = {"anki_note_type": "Lapis"}


def test_no_localaudio_source_survives_in_config_map() -> None:
    # The localhost:8765 localaudio server (AnkiConnect-Android) was removed:
    # expression audio comes only from imported local packs, so no URL template
    # or loopback-origin trust may reappear in the mapper.
    source = Path(config_map.__file__).read_text(encoding="utf-8")
    assert "8765" not in source
    assert "localaudio" not in source.lower()


@pytest.fixture(autouse=True)
def _bootstrap_mapper(initialized_bridge_home: Path) -> None:
    assert Path(os.environ["ANKI_MINER_HOME"]).resolve() == initialized_bridge_home.resolve()


def _path_overrides(paths: AndroidPaths) -> dict[str, Path]:
    home = paths.files_dir
    return {
        "media_temp_folder": paths.cache_dir / "anki_miner_temp",
        "jmdict_path": home / "JMdict_e",
        "dicts_root": home / "dicts",
        "audio_packs_root": home / "audio_packs",
        "pitch_accent_path": home / "pitch_accent.csv",
        "pitch_root": home / "pitch",
        "freqs_root": home / "freqs",
        "known_words_db_path": home / "known_words.db",
        "stats_db_path": home / "stats.db",
        "log_path": home / "anki_miner.log",
        "ffmpeg_location": paths.native_library_dir / "libffmpeg.so",
        "ffprobe_location": paths.native_library_dir / "libffprobe.so",
        "asr_models_root": home / "asr_models",
        "cuda_libs_root": home / "cuda_libs",
        "onnx_pack_root": home / "onnx_pack",
        "bin_root": home / "bin",
        "themes_root": home / "themes",
    }


def test_strip_subtitle_annotations_is_no_longer_exposed() -> None:
    """The engine removed the field; annotation stripping is unconditional."""
    from anki_miner.config import AnkiMinerConfig

    assert "strip_subtitle_annotations" not in exposed_config_fields()
    assert not hasattr(AnkiMinerConfig(), "strip_subtitle_annotations")


def test_an_empty_snapshot_is_refused_because_the_desktop_note_type_is_blank(tmp_path: Path) -> None:
    from anki_miner.config import AnkiMinerConfig

    assert AnkiMinerConfig().anki_note_type == ""
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings({}, _paths(tmp_path))
    assert error.value.code == "invalid_config_field"
    assert str(error.value).startswith("anki_note_type:")


def test_a_note_type_alone_keeps_all_147_desktop_defaults_except_targeted_android_overrides(
    tmp_path: Path,
) -> None:
    from anki_miner.config import AnkiMinerConfig

    paths = _paths(tmp_path)
    mapped = map_config_settings(dict(_NOTE_TYPE), paths)
    base = AnkiMinerConfig()
    expected = replace(
        base,
        **_NOTE_TYPE,
        **_path_overrides(paths),
        # Android drops the desktop network source defaults: expression audio
        # comes only from imported local packs, so the default chain is empty.
        expression_audio_chain=(),
        reading_tts_enabled=False,
        reading_tts_google_enabled=False,
        reading_tts_papago_enabled=False,
    )

    desktop_fields = fields(AnkiMinerConfig)
    assert len(desktop_fields) == 147
    assert {field.name: getattr(mapped.engine_config, field.name) for field in desktop_fields} == {
        field.name: getattr(expected, field.name) for field in desktop_fields
    }
    assert mapped.android_tts_enabled is False
    # Desktop 3.12.0's two switches: unset, both stay at the desktop default.
    assert mapped.engine_config.ignore_suspended_cards is False
    assert mapped.engine_config.mine_number_counters is False
    # Desktop 3.14.0's four Japanese Word Filters: unset, all stay at the desktop default.
    # mine_person_names is never mapped: with no part-of-speech filter it could change nothing.
    assert mapped.engine_config.mine_grammar_points is True
    assert mapped.engine_config.mine_interjections is False
    assert mapped.engine_config.mine_person_names is False
    assert mapped.engine_config.mine_te_auxiliaries is True


def test_ffmpeg_binary_verification_logs_non_executable_and_missing_paths(
    caplog: pytest.LogCaptureFixture,
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    paths = _paths(tmp_path)
    paths.native_library_dir.mkdir()
    ffmpeg = paths.native_library_dir / "libffmpeg.so"
    ffmpeg.write_bytes(b"not executable")
    ffmpeg.chmod(0o644)
    caplog.set_level(logging.ERROR, logger="android_bridge.config_map")

    map_config_settings(dict(_NOTE_TYPE), paths)

    failures = [record for record in caplog.records if "ffmpeg_binary_verification_failed" in record.msg]
    assert len(failures) == 2
    assert all(record.exc_info for record in failures)
    assert all("outcome=fail" in record.getMessage() for record in failures)
    assert any(
        "tool=ffmpeg" in failure.getMessage() and "reason=not_executable" in failure.getMessage()
        for failure in failures
    )
    assert any(
        "tool=ffprobe" in failure.getMessage() and "reason=stat_failed" in failure.getMessage() for failure in failures
    )

    caplog.clear()
    original_resolve = Path.resolve

    def fail_native_binary_resolution(path: Path, strict: bool = False) -> Path:
        if path.name == "libffmpeg.so":
            raise RuntimeError("simulated symlink loop")
        if path.name == "libffprobe.so":
            raise OSError("simulated resolution failure")
        return original_resolve(path, strict=strict)

    monkeypatch.setattr(Path, "resolve", fail_native_binary_resolution)

    mapped = map_config_settings(dict(_NOTE_TYPE), paths)

    assert mapped.engine_config.ffmpeg_location == ffmpeg
    assert mapped.engine_config.ffprobe_location == paths.native_library_dir / "libffprobe.so"
    resolution_failures = [record for record in caplog.records if "ffmpeg_binary_verification_failed" in record.msg]
    assert len(resolution_failures) == 2
    assert {record.exc_info[0] for record in resolution_failures if record.exc_info} == {
        OSError,
        RuntimeError,
    }
    messages = [record.getMessage() for record in resolution_failures]
    assert any(f"tool=ffmpeg path={ffmpeg} reason=stat_failed" in message for message in messages)
    assert any(
        f"tool=ffprobe path={paths.native_library_dir / 'libffprobe.so'} reason=stat_failed" in message
        for message in messages
    )


def test_typed_fields_and_entries_are_reconstructed(tmp_path: Path) -> None:
    from anki_miner.config import AudioSourceEntry, ChainEntry, FreqEntry

    snapshot = map_config_settings(
        {
            **_NOTE_TYPE,
            "anki_fields": {"expression_audio": "WordAudio"},
            "allowed_pos": ["名詞", "動詞"],
            "excluded_wordsets": ["given-names", "place-names"],
            "blacklist_path": str(tmp_path / "files" / "blacklist.txt"),
            "dictionary_chain": [
                {"kind": "indexed", "dict_id": "jmdict-english"},
                {"kind": "indexed", "dict_id": "jitendex", "enabled": False},
            ],
            "frequency_chain": [{"source_id": "bccwj", "enabled": True}],
            "expression_audio_chain": [{"kind": "pack", "pack_id": "my-pack"}],
        },
        _paths(tmp_path),
    )
    config = snapshot.engine_config

    assert config.allowed_pos == ("名詞", "動詞")
    assert config.excluded_wordsets == ("given-names", "place-names")
    assert isinstance(config.blacklist_path, Path)
    assert config.dictionary_chain == (
        ChainEntry(kind="indexed", dict_id="jmdict-english"),
        ChainEntry(kind="indexed", dict_id="jitendex", enabled=False),
    )
    assert config.frequency_chain == (FreqEntry(source_id="bccwj"),)
    assert config.expression_audio_chain == (AudioSourceEntry(kind="pack", pack_id="my-pack"),)
    assert config.anki_fields["expression_audio"] == "WordAudio"
    assert config.anki_fields["word"] == "Expression"


# Wikimedia Commons word audio (desktop F-12) is a network source Android does not port.
@pytest.mark.parametrize("kind", ["jpod101", "googletts", "custom", "custom_json", "wikimedia"])
@pytest.mark.parametrize("language", ["ja", "de"])
def test_network_expression_audio_kinds_are_rejected(kind: str, language: str, tmp_path: Path) -> None:
    if language != "ja":
        pytest.importorskip("pysubs2", reason="runtime dependency lane: the profile registry imports the parser")
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings(
            {"language": language, "expression_audio_chain": [{"kind": kind, "pack_id": None}]},
            _paths(tmp_path),
        )
    assert error.value.code == "unsupported_audio_source"


def test_animated_screenshots_are_accepted_with_their_tuning(tmp_path: Path) -> None:
    mapped = map_config_settings(
        {
            **_NOTE_TYPE,
            "screenshot_animated": True,
            "screenshot_animated_format": "webp",
            "screenshot_animated_clip_duration": 2.0,
            "screenshot_animated_quality": 30,
        },
        _paths(tmp_path),
    ).engine_config

    assert mapped.screenshot_animated is True
    assert mapped.screenshot_animated_format == "webp"
    assert mapped.screenshot_animated_clip_duration == 2.0
    assert mapped.screenshot_animated_quality == 30
    # A snapshot without fps/height (every store from before they were settings) keeps the
    # desktop defaults, so an upgrader's clips do not change.
    assert mapped.screenshot_animated_fps == 20
    assert mapped.screenshot_animated_height == 720
    assert mapped.screenshot_animated_match_audio is False


def test_animated_screenshots_default_to_off(tmp_path: Path) -> None:
    mapped = map_config_settings(dict(_NOTE_TYPE), _paths(tmp_path)).engine_config

    assert mapped.screenshot_animated is False


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("screenshot_animated_clip_duration", 12.0),
        ("screenshot_animated_clip_duration", 0.1),
        ("screenshot_animated_quality", 101),
        ("screenshot_animated_quality", -1),
        ("screenshot_animated_format", "gif"),
        # Desktop checks only that each is an int; ffmpeg's fps and scale filters need it positive.
        ("screenshot_animated_fps", 0),
        ("screenshot_animated_fps", True),
        ("screenshot_animated_fps", 1.5),
        ("screenshot_animated_height", 0),
        ("screenshot_animated_height", -720),
    ],
)
def test_animated_screenshot_tuning_outside_the_supported_range_is_rejected(
    tmp_path: Path,
    field: str,
    value: object,
) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings({**_NOTE_TYPE, field: value}, _paths(tmp_path))
    assert error.value.code == "invalid_config_field"
    assert str(error.value).startswith(f"{field}:")


def test_animated_fps_and_height_reach_the_engine(tmp_path: Path) -> None:
    """Desktop's Size presets set both; the snapshot's values are never replaced (Small here)."""
    mapped = map_config_settings(
        {
            **_NOTE_TYPE,
            "screenshot_animated": True,
            "screenshot_animated_fps": 12,
            "screenshot_animated_height": 480,
        },
        _paths(tmp_path),
    ).engine_config

    assert mapped.screenshot_animated_fps == 12
    assert mapped.screenshot_animated_height == 480
    assert type(mapped.screenshot_animated_fps) is int


def test_match_audio_is_settable(tmp_path: Path) -> None:
    """Desktop offers this control, so Android forwards it instead of pinning it off."""
    mapped = map_config_settings(
        {**_NOTE_TYPE, "screenshot_animated": True, "screenshot_animated_match_audio": True},
        _paths(tmp_path),
    )

    assert mapped.engine_config.screenshot_animated_match_audio is True


def test_match_audio_defaults_off_when_the_snapshot_omits_it(tmp_path: Path) -> None:
    mapped = map_config_settings({**_NOTE_TYPE, "screenshot_animated": True}, _paths(tmp_path))

    assert mapped.engine_config.screenshot_animated_match_audio is False


def test_android_tts_flag_satisfies_vendored_gate_without_enabling_papago(
    tmp_path: Path,
) -> None:
    mapped = map_config_settings({**_NOTE_TYPE, "reading_tts_enabled": True}, _paths(tmp_path))

    assert mapped.android_tts_enabled is True
    assert mapped.engine_config.reading_tts_enabled is True
    # Compatibility-only provider bit for AudioStage.reading_tts_active. The
    # Android reading bridge directly injects its Kotlin callback adapter.
    assert mapped.engine_config.reading_tts_google_enabled is True
    assert mapped.engine_config.reading_tts_papago_enabled is False


def test_android_tts_composition_has_no_desktop_network_fetcher_imports() -> None:
    source_root = Path(__file__).resolve().parents[3] / "app/src/main/python/android_bridge"
    imported_modules: set[str] = set()
    for filename in ("config_map.py", "mining.py", "reading_mining.py", "sentence_audio.py"):
        tree = ast.parse((source_root / filename).read_text(encoding="utf-8"))
        imported_modules.update(
            alias.name for node in ast.walk(tree) if isinstance(node, ast.Import) for alias in node.names
        )
        imported_modules.update(node.module or "" for node in ast.walk(tree) if isinstance(node, ast.ImportFrom))

    forbidden = ("gtts", "google_translate", "papago", "sentence_tts_fetcher")
    assert all(not any(part in module for part in forbidden) for module in imported_modules)


def test_sentence_length_caps_alone_reach_the_engine(tmp_path: Path) -> None:
    """The engine filters on the caps alone; Kotlin folds the old toggle into them."""
    mapped = map_config_settings(
        {**_NOTE_TYPE, "max_sentence_duration_seconds": 8.5, "max_sentence_chars": 40},
        _paths(tmp_path),
    )

    assert mapped.engine_config.max_sentence_duration_seconds == 8.5
    assert mapped.engine_config.max_sentence_chars == 40
    assert not hasattr(mapped.engine_config, "use_sentence_length_filter")


@pytest.mark.parametrize("toggle", [True, False])
def test_legacy_sentence_length_toggle_is_an_unknown_field(toggle: bool, tmp_path: Path) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings(
            {"use_sentence_length_filter": toggle, "max_sentence_chars": 40},
            _paths(tmp_path),
        )
    assert error.value.code == "unknown_config_field"


# A.5's wave-B rows: engine fields Android now sets, each to a non-default value.
# ``secondary_subtitle_enabled`` is the sixth wave-B row and stays Kotlin-only: the
# engine now reads it (F-04 picks a translation track itself, through the deferred
# audio_condenser), so the bridge must never map it.
_WAVE_B_FIELDS = {
    "merge_incomplete_cues": True,
    "strict_card_order": False,
    "min_frequency_rank": 500,
    "frequency_keep_unranked": True,
    "known_words_match_kana_variants": False,
}


def test_wave_b_fields_are_exposed_and_the_exposed_set_is_pinned() -> None:
    from anki_miner.config import AnkiMinerConfig

    exposed = exposed_config_fields()
    assert set(_WAVE_B_FIELDS) <= exposed
    assert "secondary_subtitle_enabled" not in exposed
    assert "sync_anki_after_run" not in exposed
    assert "use_sentence_length_filter" not in exposed
    # 49 after Wave B, plus Wave C's language, script_variant and reading_tone_color,
    # minus jisho_delay (desktop v3.8.0 removed Jisho), plus the animated Size pair.
    assert {"language", "script_variant", "reading_tone_color"} <= exposed
    assert {"screenshot_animated_fps", "screenshot_animated_height"} <= exposed
    assert "language_stash" not in exposed
    assert "jisho_delay" not in exposed
    # Plus the 2026-10 feature batch's five switches (_FEATURE_BATCH_FIELDS).
    assert set(_FEATURE_BATCH_FIELDS) <= exposed
    # Plus desktop 3.12.0's two switches (_DESKTOP_3_12_FIELDS).
    assert set(_DESKTOP_3_12_FIELDS) <= exposed
    # Plus three of desktop 3.14.0's Japanese Word Filters (_DESKTOP_3_14_FIELDS).
    assert set(_DESKTOP_3_14_FIELDS) <= exposed
    assert "mine_person_names" not in exposed
    # Plus desktop 3.15.0's i+N of the sentence rule.
    assert "sentence_rule_max_unknown" in exposed
    assert len(exposed) == 64
    assert exposed <= {field.name for field in fields(AnkiMinerConfig)}


# Desktop's 2026-10 feature batch, each set to its non-default value. Four default on for a fresh
# install; Kotlin stores them off for an upgrader, so the snapshot carries an explicit False.
# ``known_from_reviewed_cards`` reads AndroidAnkiAdapter.get_reviewed_vocabulary.
_FEATURE_BATCH_FIELDS = {
    "pick_best_sentence": False,
    "skip_opening_ending": False,
    "normalize_audio_loudness": False,
    "crop_manga_to_text": False,
    "known_from_reviewed_cards": True,
}


def test_feature_batch_fields_reach_the_engine_config(tmp_path: Path) -> None:
    from anki_miner.config import AnkiMinerConfig

    defaults = AnkiMinerConfig()
    assert {name: getattr(defaults, name) for name in _FEATURE_BATCH_FIELDS} == {
        name: not value for name, value in _FEATURE_BATCH_FIELDS.items()
    }

    mapped = map_config_settings({**_NOTE_TYPE, **_FEATURE_BATCH_FIELDS}, _paths(tmp_path))

    assert {name: getattr(mapped.engine_config, name) for name in _FEATURE_BATCH_FIELDS} == _FEATURE_BATCH_FIELDS


# Desktop 3.12.0's two switches, each set to its non-default value. Both are off for every install.
# ``ignore_suspended_cards`` reaches AndroidAnkiAdapter's known scan; ``mine_number_counters`` the
# Japanese parser.
_DESKTOP_3_12_FIELDS = {
    "ignore_suspended_cards": True,
    "mine_number_counters": True,
}


def test_desktop_3_12_fields_reach_the_engine_config(tmp_path: Path) -> None:
    from anki_miner.config import AnkiMinerConfig

    defaults = AnkiMinerConfig()
    assert {name: getattr(defaults, name) for name in _DESKTOP_3_12_FIELDS} == {
        name: not value for name, value in _DESKTOP_3_12_FIELDS.items()
    }

    mapped = map_config_settings({**_NOTE_TYPE, **_DESKTOP_3_12_FIELDS}, _paths(tmp_path))

    assert {name: getattr(mapped.engine_config, name) for name in _DESKTOP_3_12_FIELDS} == _DESKTOP_3_12_FIELDS


# Three of desktop 3.14.0's Japanese Word Filters, each set to its non-default value.
_DESKTOP_3_14_FIELDS = {
    "mine_grammar_points": False,
    "mine_interjections": True,
    "mine_te_auxiliaries": False,
}


def test_desktop_3_14_fields_reach_the_engine_config(tmp_path: Path) -> None:
    from anki_miner.config import AnkiMinerConfig

    defaults = AnkiMinerConfig()
    assert {name: getattr(defaults, name) for name in _DESKTOP_3_14_FIELDS} == {
        name: not value for name, value in _DESKTOP_3_14_FIELDS.items()
    }

    mapped = map_config_settings({**_NOTE_TYPE, **_DESKTOP_3_14_FIELDS}, _paths(tmp_path))

    assert {name: getattr(mapped.engine_config, name) for name in _DESKTOP_3_14_FIELDS} == _DESKTOP_3_14_FIELDS


@pytest.mark.parametrize("max_unknown", [1, 2, 3])
def test_the_sentence_rules_unknown_word_limit_reaches_the_engine_config(tmp_path: Path, max_unknown: int) -> None:
    mapped = map_config_settings({**_NOTE_TYPE, "sentence_rule_max_unknown": max_unknown}, _paths(tmp_path))

    assert mapped.engine_config.sentence_rule_max_unknown == max_unknown


@pytest.mark.parametrize("max_unknown", [0, 4, True, 1.5, "2"])
def test_a_sentence_rule_limit_the_engine_would_clamp_is_rejected(tmp_path: Path, max_unknown: object) -> None:
    with pytest.raises(BridgeProtocolError) as caught:
        map_config_settings({**_NOTE_TYPE, "sentence_rule_max_unknown": max_unknown}, _paths(tmp_path))
    assert caught.value.code == "invalid_config_field"


def test_wave_b_fields_reach_the_engine_config(tmp_path: Path) -> None:
    from anki_miner.config import AnkiMinerConfig

    defaults = AnkiMinerConfig()
    assert {name: getattr(defaults, name) for name in _WAVE_B_FIELDS} == {
        "merge_incomplete_cues": False,
        "strict_card_order": True,
        "min_frequency_rank": 0,
        "frequency_keep_unranked": False,
        "known_words_match_kana_variants": True,
    }

    mapped = map_config_settings({**_NOTE_TYPE, **_WAVE_B_FIELDS}, _paths(tmp_path))

    assert {name: getattr(mapped.engine_config, name) for name in _WAVE_B_FIELDS} == _WAVE_B_FIELDS
    assert type(mapped.engine_config.min_frequency_rank) is int


def test_an_inverted_frequency_band_is_passed_through_like_desktop(tmp_path: Path) -> None:
    """The engine and desktop's run-file overlay accept any band; only the GUI keeps it ordered."""
    mapped = map_config_settings(
        {**_NOTE_TYPE, "min_frequency_rank": 9000, "max_frequency_rank": 100}, _paths(tmp_path)
    )

    assert mapped.engine_config.min_frequency_rank == 9000
    assert mapped.engine_config.max_frequency_rank == 100


@pytest.mark.parametrize("stored", [True, False])
def test_persisted_dedup_value_round_trips_unchanged(stored: bool, tmp_path: Path) -> None:
    """The engine default flipped to False; a value the snapshot carries is never replaced."""
    mapped = map_config_settings({**_NOTE_TYPE, "deduplicate_sentences": stored}, _paths(tmp_path))

    assert mapped.engine_config.deduplicate_sentences is stored


def test_conflicting_tts_aliases_are_rejected(tmp_path: Path) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings(
            {"reading_tts_enabled": True},
            _paths(tmp_path),
            android_tts_enabled=False,
        )
    assert error.value.code == "conflicting_android_tts_flags"


@pytest.mark.parametrize(
    ("settings", "code"),
    [
        ({"youtube_max_duration_s": 10}, "unknown_config_field"),
        ({"audio_bitrate": True}, "invalid_config_field"),
        # Desktop v3.8.0 removed Jisho: the delay is a retired field like any other, and the
        # chain takes indexed dictionaries only.
        ({"jisho_delay": 1.0}, "unknown_config_field"),
        ({"dictionary_chain": [{"kind": "jisho", "dict_id": None}]}, "invalid_config_field"),
        ({"blacklist_path": "relative.txt"}, "invalid_config_field"),
        ({"blacklist_path": ""}, "invalid_config_field"),
        ({"anki_fields": {"invented": "Field"}}, "invalid_config_field"),
        ({"anki_deck_name": ""}, "invalid_config_field"),
        ({"anki_note_type": " Lapis"}, "invalid_config_field"),
        ({"anki_note_type": "Lapis\n"}, "invalid_config_field"),
        ({"anki_note_type": "Lapis\u200e"}, "invalid_config_field"),
        ({"anki_note_type": "Cafe\u0301"}, "invalid_config_field"),
        ({"anki_fields": {"glossary": " Glossary"}}, "invalid_config_field"),
        ({"excluded_decks": [""]}, "invalid_config_field"),
        ({"excluded_decks": ["Known", "Known"]}, "invalid_config_field"),
        ({"excluded_decks": ["Known "]}, "invalid_config_field"),
        ({"excluded_wordsets": ["../escape"]}, "invalid_config_field"),
        ({"excluded_wordsets": ["surnames", "surnames"]}, "invalid_config_field"),
        ({"frequency_chain": [{"source_id": "../escape"}]}, "invalid_config_field"),
        ({"min_frequency_rank": -1}, "invalid_config_field"),
        ({"min_frequency_rank": True}, "invalid_config_field"),
        ({"min_frequency_rank": 1.5}, "invalid_config_field"),
        ({"merge_incomplete_cues": 1}, "invalid_config_field"),
        ({"strict_card_order": "true"}, "invalid_config_field"),
        ({"frequency_keep_unranked": None}, "invalid_config_field"),
        ({"known_words_match_kana_variants": 0}, "invalid_config_field"),
        ({"pick_best_sentence": "false"}, "invalid_config_field"),
        ({"known_from_reviewed_cards": 1}, "invalid_config_field"),
        ({"ignore_suspended_cards": "true"}, "invalid_config_field"),
        ({"mine_number_counters": None}, "invalid_config_field"),
        ({"secondary_subtitle_enabled": True}, "unknown_config_field"),
        # Desktop's AnkiConnect sync after a run (AI-03) is not ported.
        ({"sync_anki_after_run": True}, "unknown_config_field"),
        ({"sync_anki_after_run": False}, "unknown_config_field"),
    ],
)
def test_unknown_or_wrongly_typed_settings_fail_closed(
    settings: dict[str, object],
    code: str,
    tmp_path: Path,
) -> None:
    # A valid note type, so only the case's own field can fail: a blank one fails every snapshot
    # with the same code. The note-type cases override it.
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings({**_NOTE_TYPE, **settings}, _paths(tmp_path))
    assert error.value.code == code
    if code == "invalid_config_field":
        ((field, _value),) = settings.items()
        assert str(error.value).startswith(field), str(error.value)


def test_public_json_entry_point_requires_versioned_snapshot(tmp_path: Path) -> None:
    paths = _paths(tmp_path)
    raw = encode_message(
        "config.snapshot",
        {"settings": {**_NOTE_TYPE, "audio_format": "opus"}, "androidTtsEnabled": True},
    )

    mapped = map_config_json(
        raw,
        str(paths.files_dir),
        str(paths.cache_dir),
        str(paths.native_library_dir),
    )

    assert mapped.engine_config.audio_format == "opus"
    assert mapped.android_tts_enabled is True


def test_draft_integer_floats_normalize_for_schema_and_config_fields(
    tmp_path: Path,
) -> None:
    paths = _paths(tmp_path)
    raw = '{"schemaVersion":1.0,"type":"config.snapshot","payload":{"settings":{"anki_note_type":"Lapis","audio_bitrate":128.0}}}'

    mapped = map_config_json(
        raw,
        str(paths.files_dir),
        str(paths.cache_dir),
        str(paths.native_library_dir),
    )

    assert mapped.engine_config.audio_bitrate == 128
    assert type(mapped.engine_config.audio_bitrate) is int


def test_blank_field_and_active_marker_mappings_are_preserved(tmp_path: Path) -> None:
    mapped = map_config_settings(
        {
            **_NOTE_TYPE,
            "anki_fields": {"word": "", "sentence": ""},
            "card_type": "click",
            "card_type_marker_fields": {"click": ""},
        },
        _paths(tmp_path),
    )
    config = mapped.engine_config

    assert config.anki_fields["word"] == ""
    assert config.anki_fields["sentence"] == ""
    assert config.card_type_marker_fields["click"] == ""


def test_android_marker_map_shuts_out_the_engine_jpmn_defaults(tmp_path: Path) -> None:
    # What Kotlin emits once the user picks a mode: every mode named, only the active one filled.
    # An omitted key would let the overlay reinstate IsClickCard and friends on a note type that
    # may not have them.
    mapped = map_config_settings(
        {
            **_NOTE_TYPE,
            "card_type": "click",
            "card_type_marker_fields": {
                "word_and_sentence": "",
                "click": "MyClickMarker",
                "sentence": "",
                "audio": "",
            },
        },
        _paths(tmp_path),
    )
    config = mapped.engine_config

    assert config.card_type == "click"
    assert config.card_type_marker_fields["click"] == "MyClickMarker"
    assert config.card_type_marker_fields["audio"] == ""


def test_duplicate_anki_destinations_are_rejected_at_snapshot_boundary(tmp_path: Path) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings(
            {"anki_fields": {"word": "Sentence", "sentence": "Sentence"}},
            _paths(tmp_path),
        )

    assert error.value.code == "invalid_config_field"
    assert "Sentence" in str(error.value)
    assert "word" in str(error.value)
    assert "sentence" in str(error.value)


def test_active_card_marker_cannot_overwrite_word_at_snapshot_boundary(tmp_path: Path) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings(
            {
                **_NOTE_TYPE,
                "card_type": "click",
                "card_type_marker_fields": {"click": "Expression"},
            },
            _paths(tmp_path),
        )

    assert error.value.code == "invalid_config_field"
    assert "Expression" in str(error.value)
    assert "word" in str(error.value)
    assert "card_type_marker_fields.click" in str(error.value)


def test_nonintegral_float_is_not_an_integer_config_field(tmp_path: Path) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings({**_NOTE_TYPE, "audio_bitrate": 1.5}, _paths(tmp_path))
    assert error.value.code == "invalid_config_field"
    assert str(error.value).startswith("audio_bitrate:")


def test_checked_in_schema_allowlist_matches_mapper() -> None:
    schema_path = (
        Path(__file__).resolve().parents[3] / "app/src/main/python/android_bridge/schemas/config-snapshot.schema.json"
    )
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    schema_fields = set(schema["$defs"]["settings"]["properties"])

    assert schema_fields == set(exposed_config_fields()) | {"reading_tts_enabled"}


def test_checked_in_schema_has_exact_mapping_keys_chain_shapes_and_absolute_paths() -> None:
    from anki_miner.config import AnkiMinerConfig

    schema_path = (
        Path(__file__).resolve().parents[3] / "app/src/main/python/android_bridge/schemas/config-snapshot.schema.json"
    )
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    definitions = schema["$defs"]
    defaults = AnkiMinerConfig()

    assert definitions["ankiFields"]["additionalProperties"] is False
    assert set(defaults.anki_fields) <= set(definitions["ankiFields"]["properties"])
    assert set(definitions["cardTypeMarkerFields"]["properties"]) == set(defaults.card_type_marker_fields)
    assert definitions["indexedDictionary"]["required"] == ["kind", "dict_id"]
    assert definitions["frequencySource"]["required"] == ["source_id"]
    assert definitions["audioPack"]["properties"]["kind"] == {"const": "pack"}
    assert definitions["androidTtsAudio"]["properties"]["kind"] == {"const": "android_tts"}
    assert definitions["androidTtsAudio"]["additionalProperties"] is False
    assert definitions["absolutePathOrNull"]["oneOf"][1]["pattern"] == "^/"
    assert definitions["settings"]["properties"]["excluded_decks"]["uniqueItems"] is True
    assert definitions["settings"]["properties"]["anki_deck_name"] == {"$ref": "#/$defs/canonicalTargetName"}
    assert definitions["ankiFields"]["properties"]["word"] == {"$ref": "#/$defs/optionalMappedField"}
    assert definitions["ankiFields"]["properties"]["glossary"] == {"$ref": "#/$defs/optionalMappedField"}


@pytest.mark.parametrize(
    "value",
    [
        "\u001cMining",
        "Mining\u001c",
        "\u1e0a\u0323",
    ],
    ids=["python-whitespace-leading", "python-whitespace-trailing", "nfc-trap"],
)
def test_canonical_names_follow_pinned_unicode_contract(value: str, tmp_path: Path) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings({**_NOTE_TYPE, "anki_deck_name": value}, _paths(tmp_path))
    assert error.value.code == "invalid_config_field"
    assert str(error.value).startswith("anki_deck_name:")


def test_contract_validators_do_not_use_host_unicode_or_strip_tables() -> None:
    source_root = Path(__file__).resolve().parents[3] / "app/src/main/python/android_bridge"
    for filename in ("config_map.py", "anki_adapter.py"):
        source = (source_root / filename).read_text(encoding="utf-8")
        tree = ast.parse(source)
        imported_roots = {
            alias.name.split(".", 1)[0]
            for node in ast.walk(tree)
            if isinstance(node, ast.Import)
            for alias in node.names
        } | {(node.module or "").split(".", 1)[0] for node in ast.walk(tree) if isinstance(node, ast.ImportFrom)}
        forbidden_calls = [
            node.func.attr
            for node in ast.walk(tree)
            if isinstance(node, ast.Call)
            and isinstance(node.func, ast.Attribute)
            and node.func.attr in {"strip", "lstrip", "rstrip"}
        ]

        assert "unicodedata" not in imported_roots, filename
        assert forbidden_calls == [], filename


def test_the_device_voice_is_not_a_japanese_audio_source(tmp_path: Path) -> None:
    with pytest.raises(BridgeProtocolError) as error:
        map_config_settings(
            {"expression_audio_chain": [{"kind": "android_tts", "enabled": True}]},
            _paths(tmp_path),
        )
    assert error.value.code == "unsupported_audio_source"


def test_a_japanese_snapshot_without_a_chain_still_mines_no_word_audio(tmp_path: Path) -> None:
    assert map_config_settings(dict(_NOTE_TYPE), _paths(tmp_path)).engine_config.expression_audio_chain == ()
