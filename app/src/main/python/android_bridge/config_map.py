"""Strict Android settings snapshot -> frozen desktop engine config mapping."""

from __future__ import annotations

import logging
import math
import os
import re
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, replace
from pathlib import Path
from typing import cast

from .bootstrap import require_initialized
from .languages import JAPANESE, accepted_script_variants, base_config, get_profile, validated_language
from .protocol import (
    BridgeProtocolError,
    decode_message,
    normalize_integral_json_number,
)
from .unicode_contract import (
    has_leading_or_trailing_python_whitespace,
    is_category_c,
    is_nfc,
)

logger = logging.getLogger(__name__)

_RESOURCE_ID_RE = re.compile(r"^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,126}[A-Za-z0-9_-])?$")

# Mirrored from ``anki_miner.services.anki_note_builder.REQUIRED_FIELD_KEYS``.
# Keeping this bridge-side copy avoids importing the eager ``services`` package
# before Android bootstrap. ``AndroidAnkiAdapter`` checks it against the engine
# constant when the engine is first touched, so desktop drift fails closed.
_REQUIRED_ANKI_FIELD_KEYS = frozenset(
    {
        "word",
        "sentence",
        "definition",
        "picture",
        "audio",
        "expression_furigana",
        "sentence_furigana",
    }
)

_STRING_FIELDS = frozenset(
    {
        "anki_deck_name",
        "anki_note_type",
        "anki_tags",
        "subtitle_regex_filter",
        "subtitle_regex_replacement",
    }
)
_BOOL_FIELDS = frozenset(
    {
        "use_known_words_db",
        "exclude_hiragana_only_words",
        "exclude_katakana_only_words",
        "use_blacklist",
        "use_whitelist",
        "use_subtitle_regex_filter",
        "bold_target_in_sentence",
        "deduplicate_sentences",
        "use_i_plus_one_filter",
        "screenshot_animated",
        "screenshot_animated_match_audio",
        "merge_incomplete_cues",
        "strict_card_order",
        "frequency_keep_unranked",
        "known_words_match_kana_variants",
        # Language-scoped; only a profile's card render hook reads it (zh). Kotlin
        # shows its toggle only where the profile has the tone_color capability.
        "reading_tone_color",
        # Desktop's 2026-10 feature batch. The first four default on for a fresh
        # install; Kotlin stores them off for an upgrader (desktop
        # keep_legacy_feature_switches). known_from_reviewed_cards reads
        # AndroidAnkiAdapter.get_reviewed_vocabulary.
        "pick_best_sentence",
        "skip_opening_ending",
        "normalize_audio_loudness",
        "crop_manga_to_text",
        "known_from_reviewed_cards",
        # Desktop 3.12.0, off for every install. ignore_suspended_cards reaches
        # AndroidAnkiAdapter's known scan (ignoreSuspended) and its admission;
        # mine_number_counters the Japanese parser.
        "ignore_suspended_cards",
        "mine_number_counters",
        # Desktop 3.14.0's Japanese Word Filters, the same default for every
        # install; only the Japanese parser reads them.
        "mine_grammar_points",
        "mine_interjections",
        "mine_te_auxiliaries",
    }
)
_FLOAT_RANGES: Mapping[str, tuple[float | None, float | None]] = {
    "audio_padding": (0.0, None),
    "screenshot_offset": (0.0, None),
    "subtitle_offset": (None, None),
    "max_sentence_duration_seconds": (0.0, None),
    # Desktop's own GUI range (media_settings_panel.py).  The engine caps the
    # clip at the word's own duration regardless.
    "screenshot_animated_clip_duration": (0.5, 10.0),
}
_INT_RANGES: Mapping[str, tuple[int | None, int | None]] = {
    "audio_bitrate": (1, None),
    # The two ends of one band; 0 leaves that end open. The engine takes any
    # pair, so an inverted band is the settings screen's to prevent, as on desktop.
    "min_frequency_rank": (0, None),
    "max_frequency_rank": (0, None),
    "max_sentence_chars": (0, None),
    # The N of the sentence rule's i+N; the engine clamps silently outside it.
    "sentence_rule_max_unknown": (1, 3),
    "reading_min_occurrence": (1, None),
    # The engine raises outside 1..20 in __post_init__, so the wire boundary
    # rejects what would otherwise blow up config construction mid-run.
    "max_parallel_workers": (1, 20),
    "screenshot_animated_quality": (0, 100),
    # Desktop's Size presets (media_settings_panel.py). Desktop checks only that each is an int;
    # ffmpeg's fps and scale filters need it positive.
    "screenshot_animated_fps": (1, None),
    "screenshot_animated_height": (1, None),
}
_LITERAL_FIELDS: Mapping[str, frozenset[str]] = {
    "card_type": frozenset({"", "word_and_sentence", "click", "sentence", "audio"}),
    "audio_format": frozenset({"mp3", "opus"}),
    "pitch_category_format": frozenset({"jp", "romaji"}),
    # The user's choice, downgraded by Kotlin to webp where the device's MIME
    # table cannot name a .avif file: AnkiDroid would store the clip as .bin,
    # which the engine has no way to detect.
    "screenshot_animated_format": frozenset({"avif", "webp"}),
}
_STRING_TUPLE_FIELDS = frozenset({"excluded_decks", "allowed_pos", "excluded_subtypes", "excluded_wordsets"})
_OPTIONAL_PATH_FIELDS = frozenset({"blacklist_path", "whitelist_path"})
_MAPPING_FIELDS = frozenset({"anki_fields", "card_type_marker_fields"})
_CHAIN_FIELDS = frozenset({"dictionary_chain", "frequency_chain", "pitch_chain", "expression_audio_chain"})
# The mining language picks the config the snapshot is overlaid onto (see
# ``languages.base_config``); ``script_variant`` is checked against that
# language's own offer. ``language_stash`` is Kotlin's and never crosses.
_LANGUAGE_FIELD = "language"
_SCRIPT_VARIANT_FIELD = "script_variant"

_EXPOSED_CONFIG_FIELDS = frozenset(
    _STRING_FIELDS
    | _BOOL_FIELDS
    | set(_FLOAT_RANGES)
    | set(_INT_RANGES)
    | set(_LITERAL_FIELDS)
    | _STRING_TUPLE_FIELDS
    | _OPTIONAL_PATH_FIELDS
    | _MAPPING_FIELDS
    | _CHAIN_FIELDS
    | {_LANGUAGE_FIELD, _SCRIPT_VARIANT_FIELD}
)

# Compatibility-only input.  It is captured into AndroidConfigSnapshot and is
# never assigned to AnkiMinerConfig, because that would build the desktop
# Google/Papago sentence-TTS chain.
_LEGACY_ANDROID_TTS_FIELD = "reading_tts_enabled"
_ANDROID_BUNDLED_WORDSETS = frozenset({"surnames", "given-names", "place-names", "org-product"})


@dataclass(frozen=True)
class AndroidPaths:
    """Process paths supplied by Android, never by the settings snapshot."""

    files_dir: Path
    cache_dir: Path
    native_library_dir: Path

    def __post_init__(self) -> None:
        for name in ("files_dir", "cache_dir", "native_library_dir"):
            value = getattr(self, name)
            if isinstance(value, str):
                value = Path(value)
                object.__setattr__(self, name, value)
            if not isinstance(value, Path) or not value.is_absolute():
                raise BridgeProtocolError("invalid_android_path", f"{name} must be an absolute path")

    @classmethod
    def from_strings(cls, files_dir: str, cache_dir: str, native_library_dir: str) -> AndroidPaths:
        return cls(Path(files_dir), Path(cache_dir), Path(native_library_dir))


@dataclass(frozen=True)
class AndroidConfigSnapshot:
    """Engine config plus Android-only, non-engine execution options."""

    engine_config: object
    android_tts_enabled: bool


def exposed_config_fields() -> frozenset[str]:
    """Return the stable set Kotlin may place in ``settings``."""

    return _EXPOSED_CONFIG_FIELDS


def _invalid(field_name: str, detail: str) -> BridgeProtocolError:
    return BridgeProtocolError("invalid_config_field", f"{field_name}: {detail}")


def _string(field_name: str, value: object) -> str:
    if not isinstance(value, str):
        raise _invalid(field_name, "expected a string")
    return value


#: Deck and note-type names may carry ZWNJ and ZWJ, ordinary in Persian words and emoji sequences in
#: names AnkiDroid itself lists. Every other category-C code point stays refused, and field names and
#: marker fields keep the full rule (AU-020). Kotlin mirror: ``AnkiTargetNames``.
_TARGET_NAME_JOINERS = frozenset({0x200C, 0x200D})


def refuses_target_name_code_point(code_point: int) -> bool:
    """Whether a deck or note-type name may not contain ``code_point``."""

    return is_category_c(code_point) and code_point not in _TARGET_NAME_JOINERS


def _canonical_nonempty_string(field_name: str, value: object, *, target_name: bool = False) -> str:
    """Require the exact user-visible name which will cross to AnkiDroid.

    Trimming or Unicode-normalizing here would silently change a persisted
    deck/model/field identity. Reject non-canonical input instead so Kotlin can
    point the user at the setting which needs correction. ``target_name`` is for
    deck and note-type names only (see ``refuses_target_name_code_point``).
    """

    if not isinstance(value, str) or not value:
        raise _invalid(field_name, "expected a non-empty string")
    if has_leading_or_trailing_python_whitespace(value):
        raise _invalid(field_name, "must not have leading or trailing whitespace")
    if not is_nfc(value):
        raise _invalid(field_name, "must use NFC Unicode normalization")
    refuses = refuses_target_name_code_point if target_name else is_category_c
    if any(refuses(ord(character)) for character in value):
        raise _invalid(field_name, "must not contain control or format characters")
    return value


def _boolean(field_name: str, value: object) -> bool:
    if type(value) is not bool:
        raise _invalid(field_name, "expected a boolean")
    return value


def _float(field_name: str, value: object, bounds: tuple[float | None, float | None]) -> float:
    if type(value) not in (int, float):
        raise _invalid(field_name, "expected a number")
    converted = float(cast(int | float, value))
    if not math.isfinite(converted):
        raise _invalid(field_name, "expected a finite number")
    minimum, maximum = bounds
    if minimum is not None and converted < minimum:
        raise _invalid(field_name, f"must be at least {minimum}")
    if maximum is not None and converted > maximum:
        raise _invalid(field_name, f"must be at most {maximum}")
    return converted


def _integer(field_name: str, value: object, bounds: tuple[int | None, int | None]) -> int:
    converted = normalize_integral_json_number(value)
    if converted is None:
        raise _invalid(field_name, "expected an integer")
    minimum, maximum = bounds
    if minimum is not None and converted < minimum:
        raise _invalid(field_name, f"must be at least {minimum}")
    if maximum is not None and converted > maximum:
        raise _invalid(field_name, f"must be at most {maximum}")
    return converted


def _literal(field_name: str, value: object, allowed: frozenset[str]) -> str:
    if not isinstance(value, str) or value not in allowed:
        raise _invalid(field_name, f"expected one of {sorted(allowed)!r}")
    return value


def _string_tuple(field_name: str, value: object) -> tuple[str, ...]:
    if not isinstance(value, Sequence) or isinstance(value, (str, bytes, bytearray)):
        raise _invalid(field_name, "expected an array of strings")
    if any(not isinstance(item, str) for item in value):
        raise _invalid(field_name, "expected an array of strings")
    return tuple(value)


def _script_variant(value: object, language: str) -> str:
    # Desktop shows a variant combo only for a profile with the capability, so
    # nothing else ever writes one; a stale value from another language would
    # otherwise reach a profile that reads it (zh, pt).
    allowed = ("",) if language == JAPANESE else accepted_script_variants(get_profile(language))
    if not isinstance(value, str) or value not in allowed:
        raise _invalid(_SCRIPT_VARIANT_FIELD, f"expected one of {list(allowed)!r}")
    return value


def _excluded_decks(value: object) -> tuple[str, ...]:
    items = _string_tuple("excluded_decks", value)
    canonical = tuple(
        _canonical_nonempty_string(f"excluded_decks[{index}]", item, target_name=True)
        for index, item in enumerate(items)
    )
    if len(set(canonical)) != len(canonical):
        raise _invalid("excluded_decks", "deck names must be unique")
    return canonical


def _excluded_wordsets(value: object) -> tuple[str, ...]:
    items = _string_tuple("excluded_wordsets", value)
    if len(items) > len(_ANDROID_BUNDLED_WORDSETS):
        raise _invalid("excluded_wordsets", "too many wordsets")
    if len(set(items)) != len(items):
        raise _invalid("excluded_wordsets", "wordset IDs must be unique")
    unknown = set(items) - _ANDROID_BUNDLED_WORDSETS
    if unknown:
        raise _invalid("excluded_wordsets", f"unknown Android wordsets: {sorted(unknown)!r}")
    return items


def _optional_path(field_name: str, value: object) -> Path | None:
    if value is None:
        return None
    if not isinstance(value, str):
        raise _invalid(field_name, "expected an absolute path or null")
    path = Path(value)
    if not path.is_absolute():
        raise _invalid(field_name, "expected an absolute path")
    return path


def _mapping_overlay(field_name: str, value: object, defaults: Mapping[str, str]) -> dict[str, str]:
    if not isinstance(value, Mapping):
        raise _invalid(field_name, "expected an object of string values")
    unknown = set(value) - set(defaults)
    if unknown:
        raise _invalid(field_name, f"unknown keys: {sorted(unknown)!r}")
    if any(not isinstance(key, str) or not isinstance(item, str) for key, item in value.items()):
        raise _invalid(field_name, "expected an object of string values")
    return {**dict(defaults), **dict(value)}


def _anki_mapping_overlay(field_name: str, value: object, defaults: Mapping[str, str]) -> dict[str, str]:
    result = _mapping_overlay(field_name, value, defaults)
    for key, mapped_name in result.items():
        if mapped_name:
            _canonical_nonempty_string(f"{field_name}.{key}", mapped_name)
    if field_name == "anki_fields":
        _validate_unique_anki_destinations(result)
    return result


def _validate_unique_anki_destinations(
    fields: Mapping[str, str],
    active_marker: tuple[str, str] | None = None,
) -> None:
    """Mirror Kotlin AnkiFieldMapPolicy at both Python pre-builder entry points."""

    owners: dict[str, list[str]] = {}
    for key, destination in fields.items():
        if destination:
            owners.setdefault(destination, []).append(key)
    if active_marker is not None:
        marker_owner, marker_destination = active_marker
        if marker_destination:
            owners.setdefault(marker_destination, []).append(marker_owner)
    for destination, logical_keys in owners.items():
        if len(logical_keys) > 1:
            raise _invalid(
                "anki_fields",
                f"destination {destination!r} is mapped by multiple logical fields: {logical_keys!r}",
            )


def validate_anki_request_config(
    config: object,
    *,
    verified_field_names: Sequence[str] | None = None,
) -> None:
    """Validate every config value emitted by the Anki callback adapter."""

    _canonical_nonempty_string("anki_deck_name", getattr(config, "anki_deck_name", None), target_name=True)
    _canonical_nonempty_string("anki_note_type", getattr(config, "anki_note_type", None), target_name=True)

    fields = getattr(config, "anki_fields", None)
    if not isinstance(fields, Mapping) or any(
        not isinstance(key, str) or not isinstance(value, str) for key, value in fields.items()
    ):
        raise _invalid("anki_fields", "expected an object of string values")
    missing = _REQUIRED_ANKI_FIELD_KEYS - set(fields)
    if missing:
        raise _invalid("anki_fields", f"missing required keys: {sorted(missing)!r}")
    for key, mapped_name in fields.items():
        if mapped_name:
            _canonical_nonempty_string(f"anki_fields.{key}", mapped_name)
    marker_fields = getattr(config, "card_type_marker_fields", None)
    if not isinstance(marker_fields, Mapping) or any(
        not isinstance(key, str) or not isinstance(value, str) for key, value in marker_fields.items()
    ):
        raise _invalid("card_type_marker_fields", "expected an object of string values")
    for key, mapped_name in marker_fields.items():
        if mapped_name:
            _canonical_nonempty_string(f"card_type_marker_fields.{key}", mapped_name)
    card_type = getattr(config, "card_type", "")
    active_marker = None
    if isinstance(card_type, str) and card_type:
        marker_destination = marker_fields.get(card_type, "")
        active_marker = (f"card_type_marker_fields.{card_type}", marker_destination)
    _validate_unique_anki_destinations(fields, active_marker)

    if verified_field_names is not None:
        if not fields["word"]:
            raise _invalid("anki_fields.word", "must map to a field of the note type")
        # Anki refuses a note whose first field is empty; only the word and the sentence fill it on
        # every card (desktop ``anki_note_builder.always_filled_targets``). The word may sit in any
        # field: card creation then judges duplicates on it (``AnkiAdapter._checks_word_itself``).
        first_field = verified_field_names[0] if verified_field_names else ""
        if not first_field or first_field not in {fields["word"], fields["sentence"]}:
            raise _invalid(
                "anki_fields",
                f"the note type's first field {first_field!r} must hold the word or the sentence",
            )
    excluded = getattr(config, "excluded_decks", None)
    _excluded_decks(excluded)


def _resource_id(field_name: str, value: object) -> str:
    if not isinstance(value, str) or not _RESOURCE_ID_RE.fullmatch(value) or ".." in value:
        raise _invalid(field_name, "contains an unsafe resource ID")
    return value


def _chain_items(field_name: str, value: object) -> Sequence[object]:
    if not isinstance(value, Sequence) or isinstance(value, (str, bytes, bytearray)):
        raise _invalid(field_name, "expected an array")
    return value


def _entry_mapping(field_name: str, item: object, allowed_keys: frozenset[str]) -> Mapping[str, object]:
    if not isinstance(item, Mapping) or any(not isinstance(key, str) for key in item):
        raise _invalid(field_name, "chain entries must be objects")
    unknown = set(item) - allowed_keys
    if unknown:
        raise _invalid(field_name, f"unknown entry keys: {sorted(unknown)!r}")
    return item


def _enabled(field_name: str, item: Mapping[str, object]) -> bool:
    return _boolean(field_name, item.get("enabled", True))


def _dictionary_chain(value: object, constructor: Callable[..., object]) -> tuple[object, ...]:
    result: list[object] = []
    identities: set[str] = set()
    for raw in _chain_items("dictionary_chain", value):
        item = _entry_mapping("dictionary_chain", raw, frozenset({"kind", "dict_id", "enabled"}))
        # Desktop v3.8.0 removed the online Jisho provider; every entry is an indexed dictionary.
        if item.get("kind") != "indexed":
            raise _invalid("dictionary_chain.kind", "expected 'indexed'")
        dict_id = _resource_id("dictionary_chain.dict_id", item.get("dict_id"))
        if dict_id in identities:
            raise _invalid("dictionary_chain", "duplicate provider")
        identities.add(dict_id)
        result.append(
            constructor(
                kind="indexed",
                dict_id=dict_id,
                enabled=_enabled("dictionary_chain.enabled", item),
            )
        )
    return tuple(result)


def _frequency_chain(value: object, constructor: Callable[..., object]) -> tuple[object, ...]:
    result: list[object] = []
    identities: set[str] = set()
    for raw in _chain_items("frequency_chain", value):
        item = _entry_mapping("frequency_chain", raw, frozenset({"source_id", "enabled"}))
        source_id = _resource_id("frequency_chain.source_id", item.get("source_id"))
        if source_id in identities:
            raise _invalid("frequency_chain", "duplicate source")
        identities.add(source_id)
        result.append(constructor(source_id=source_id, enabled=_enabled("frequency_chain.enabled", item)))
    return tuple(result)


def _pitch_chain(value: object, constructor: Callable[..., object]) -> tuple[object, ...]:
    result: list[object] = []
    identities: set[str] = set()
    for raw in _chain_items("pitch_chain", value):
        item = _entry_mapping("pitch_chain", raw, frozenset({"source_id", "enabled"}))
        source_id = _resource_id("pitch_chain.source_id", item.get("source_id"))
        if source_id in identities:
            raise _invalid("pitch_chain", "duplicate source")
        identities.add(source_id)
        result.append(constructor(source_id=source_id, enabled=_enabled("pitch_chain.enabled", item)))
    return tuple(result)


# The bridge-only word-audio source (``android_bridge.word_audio``): the device's
# offline TextToSpeech voice. It rides in the engine chain as a plain
# AudioSourceEntry, which the vendored engine skips like every non-pack kind
# (``AudioPackRegistry`` slots only ``pack``; the audio stage only labels it);
# the bridge's own chain builder is the one place it becomes a fetcher.
_ANDROID_TTS_AUDIO_KIND = "android_tts"
# The profile defaults it stands in for: every non-ja profile's word audio is
# Google or Edge read-aloud, network services Android does not ship. Most
# profiles put Wikimedia Commons recordings first; that leg is not ported.
_SYNTHETIC_PROFILE_AUDIO_KINDS = frozenset({"googletts", "edgetts"})


def _unsupported_audio_source() -> BridgeProtocolError:
    return BridgeProtocolError(
        "unsupported_audio_source",
        "Android expression audio supports local packs and, outside Japanese, the device voice",
    )


def _expression_audio_chain(
    value: object,
    constructor: Callable[..., object],
    language: str = JAPANESE,
) -> tuple[object, ...]:
    result: list[object] = []
    pack_ids: set[str] = set()
    has_device_voice = False
    for raw in _chain_items("expression_audio_chain", value):
        if isinstance(raw, Mapping) and raw.get("kind") == _ANDROID_TTS_AUDIO_KIND and language != JAPANESE:
            item = _entry_mapping("expression_audio_chain", raw, frozenset({"kind", "enabled"}))
            if has_device_voice:
                raise _invalid("expression_audio_chain", "duplicate device voice")
            has_device_voice = True
            result.append(
                constructor(
                    kind=_ANDROID_TTS_AUDIO_KIND,
                    pack_id=None,
                    url=None,
                    enabled=_enabled("expression_audio_chain.enabled", item),
                )
            )
            continue
        item = _entry_mapping("expression_audio_chain", raw, frozenset({"kind", "pack_id", "enabled"}))
        if item.get("kind") != "pack":
            raise _unsupported_audio_source()
        pack_id = _resource_id("expression_audio_chain.pack_id", item.get("pack_id"))
        if pack_id in pack_ids:
            raise _invalid("expression_audio_chain", "duplicate pack")
        pack_ids.add(pack_id)
        result.append(
            constructor(
                kind="pack",
                pack_id=pack_id,
                url=None,
                enabled=_enabled("expression_audio_chain.enabled", item),
            )
        )
    return tuple(result)


def _default_expression_audio_chain(
    base: object,
    language: str,
    constructor: Callable[..., object],
) -> tuple[object, ...]:
    """The chain a snapshot without ``expression_audio_chain`` mines with.

    Japanese keeps nothing (jpod101 and googletts are cut). Any other language
    keeps its profile's synthetic voice as ``android_tts``, enabled as the first
    one it replaces; every other default kind is a cut network source.
    """

    if language == JAPANESE:
        return ()
    synthetic = [
        entry
        for entry in getattr(base, "expression_audio_chain", ())
        if getattr(entry, "kind", None) in _SYNTHETIC_PROFILE_AUDIO_KINDS
    ]
    if not synthetic:
        return ()
    return (
        constructor(
            kind=_ANDROID_TTS_AUDIO_KIND,
            pack_id=None,
            url=None,
            enabled=bool(getattr(synthetic[0], "enabled", True)),
        ),
    )


def _android_path_overrides(paths: AndroidPaths) -> dict[str, Path]:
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


def _verify_ffmpeg_binary(tool: str, path: Path) -> None:
    try:
        resolved = path.resolve(strict=False)
        stat_result = os.stat(resolved)
    except (OSError, RuntimeError):
        logger.error(
            "ffmpeg_binary_verification_failed outcome=fail tool=%s path=%s reason=stat_failed",
            tool,
            path,
            exc_info=True,
        )
        return
    if not os.access(resolved, os.X_OK):
        logger.error(
            "ffmpeg_binary_verification_failed outcome=fail tool=%s path=%s reason=not_executable",
            tool,
            resolved,
            exc_info=PermissionError(f"{tool} binary is not executable"),
        )
        return
    logger.info(
        "ffmpeg_binary_verified outcome=ok tool=%s path=%s size=%d",
        tool,
        resolved,
        stat_result.st_size,
    )


def map_config_settings(
    settings: Mapping[str, object],
    paths: AndroidPaths,
    *,
    android_tts_enabled: bool | None = None,
) -> AndroidConfigSnapshot:
    """Map an allowlisted settings object onto desktop defaults.

    All engine imports are function-local so ``bootstrap.initialize`` remains
    the only legal first engine touch.  Missing fields retain the exact desktop
    default; Android-owned paths and cut network-audio seams are then forced.
    """

    if not isinstance(settings, Mapping) or any(not isinstance(key, str) for key in settings):
        raise BridgeProtocolError("invalid_config_snapshot", "settings must be a JSON object")
    unknown = set(settings) - _EXPOSED_CONFIG_FIELDS - {_LEGACY_ANDROID_TTS_FIELD}
    if unknown:
        raise BridgeProtocolError(
            "unknown_config_field",
            f"Unknown or non-Android fields: {sorted(unknown)!r}",
        )

    legacy_tts: bool | None = None
    if _LEGACY_ANDROID_TTS_FIELD in settings:
        legacy_tts = _boolean(_LEGACY_ANDROID_TTS_FIELD, settings[_LEGACY_ANDROID_TTS_FIELD])
    if android_tts_enabled is not None and type(android_tts_enabled) is not bool:
        raise _invalid("androidTtsEnabled", "expected a boolean")
    if android_tts_enabled is not None and legacy_tts is not None and android_tts_enabled != legacy_tts:
        raise BridgeProtocolError(
            "conflicting_android_tts_flags",
            "androidTtsEnabled conflicts with legacy reading_tts_enabled",
        )
    ephemeral_tts = android_tts_enabled if android_tts_enabled is not None else (legacy_tts or False)

    require_initialized(paths.files_dir)

    from anki_miner.config import (
        AudioSourceEntry,
        ChainEntry,
        FreqEntry,
        PitchSourceEntry,
    )

    language = validated_language(settings.get(_LANGUAGE_FIELD, JAPANESE))
    base = base_config(language)
    updates: dict[str, object] = {}
    for field_name, value in settings.items():
        if field_name in {_LEGACY_ANDROID_TTS_FIELD, _LANGUAGE_FIELD}:
            continue
        if field_name == _SCRIPT_VARIANT_FIELD:
            updates[field_name] = _script_variant(value, language)
            continue
        if field_name in _STRING_FIELDS:
            updates[field_name] = (
                _canonical_nonempty_string(field_name, value, target_name=True)
                if field_name in {"anki_deck_name", "anki_note_type"}
                else _string(field_name, value)
            )
        elif field_name in _BOOL_FIELDS:
            updates[field_name] = _boolean(field_name, value)
        elif field_name in _FLOAT_RANGES:
            updates[field_name] = _float(field_name, value, _FLOAT_RANGES[field_name])
        elif field_name in _INT_RANGES:
            updates[field_name] = _integer(field_name, value, _INT_RANGES[field_name])
        elif field_name in _LITERAL_FIELDS:
            updates[field_name] = _literal(field_name, value, _LITERAL_FIELDS[field_name])
        elif field_name in _STRING_TUPLE_FIELDS:
            if field_name == "excluded_decks":
                updates[field_name] = _excluded_decks(value)
            elif field_name == "excluded_wordsets":
                updates[field_name] = _excluded_wordsets(value)
            else:
                updates[field_name] = _string_tuple(field_name, value)
        elif field_name in _OPTIONAL_PATH_FIELDS:
            updates[field_name] = _optional_path(field_name, value)
        elif field_name in _MAPPING_FIELDS:
            updates[field_name] = _anki_mapping_overlay(field_name, value, getattr(base, field_name))
        elif field_name == "dictionary_chain":
            updates[field_name] = _dictionary_chain(value, ChainEntry)
        elif field_name == "frequency_chain":
            updates[field_name] = _frequency_chain(value, FreqEntry)
        elif field_name == "pitch_chain":
            updates[field_name] = _pitch_chain(value, PitchSourceEntry)
        elif field_name == "expression_audio_chain":
            updates[field_name] = _expression_audio_chain(value, AudioSourceEntry, language)
        else:  # pragma: no cover - guarded by the allowlist union
            raise BridgeProtocolError("unknown_config_field", field_name)

    # These overrides are deliberately applied after user settings.
    updates.update(_android_path_overrides(paths))
    # The desktop default expression_audio_chain is (jpod101, googletts) — both
    # cut network kinds the Android builder rejects at run start. Force the
    # field so the default can never leak through: expression audio on Android
    # is exactly the imported local packs the snapshot names, or nothing.
    # Another language's default is googletts or edgetts, most behind a
    # wikimedia leg; the device voice takes the synthetic voice's place and the
    # wikimedia leg is dropped.
    updates["expression_audio_chain"] = updates.get(
        "expression_audio_chain",
        _default_expression_audio_chain(base, language, AudioSourceEntry),
    )
    # Animated fps/height arrive like any other exposed field, and an absent
    # one keeps the base config's desktop default (20 fps, 720 px), which is
    # what every snapshot carried before the two were settings.  Kotlin still
    # downgrades the format to webp where the device MIME table cannot name a
    # .avif: AnkiDroid stores such a file as .bin and the engine cannot tell.
    #
    # ``screenshot_animated_match_audio`` used to be pinned False on the grounds
    # that it silently overrides the clip duration the user can see.  Desktop
    # answers that by disabling the clip-duration widget while the box is
    # ticked (media_settings_panel.py), so Android exposes the field and does
    # the same rather than withholding a control desktop offers.
    # ``AudioStage.reading_tts_active`` has a settled four-part desktop gate:
    # injected fetcher, master flag, mapped audio field, and a provider bit.
    # Android uses the Google-named bit only as the final compatibility gate;
    # reading_mining composes AndroidSentenceAudioFetcher directly and never
    # imports the desktop Google/Papago/gtts provider factory.  Thus enabling
    # this bit cannot select or construct a network fetcher.
    updates["reading_tts_enabled"] = ephemeral_tts
    updates["reading_tts_google_enabled"] = ephemeral_tts
    updates["reading_tts_papago_enabled"] = False

    engine_config = replace(base, **updates)  # type: ignore[arg-type]
    validate_anki_request_config(engine_config)
    _verify_ffmpeg_binary("ffmpeg", engine_config.ffmpeg_location)
    _verify_ffmpeg_binary("ffprobe", engine_config.ffprobe_location)
    return AndroidConfigSnapshot(
        # ``updates`` is validated field-by-field above; mypy cannot preserve
        # those dependent key/value types through a heterogeneous dict.
        engine_config=engine_config,
        android_tts_enabled=ephemeral_tts,
    )


def map_config_json(
    raw_snapshot: str,
    files_dir: str,
    cache_dir: str,
    native_library_dir: str,
) -> AndroidConfigSnapshot:
    """Decode a public ``config.snapshot`` message and map it."""

    payload = decode_message(raw_snapshot, expected_type="config.snapshot")
    if not set(payload).issubset({"settings", "androidTtsEnabled"}):
        raise BridgeProtocolError("invalid_config_snapshot", "Config snapshot fields are invalid")
    settings = payload.get("settings", {})
    if not isinstance(settings, dict):
        raise BridgeProtocolError("invalid_config_snapshot", "settings must be a JSON object")
    tts = payload.get("androidTtsEnabled")
    if "androidTtsEnabled" in payload and type(tts) is not bool:
        raise _invalid("androidTtsEnabled", "expected a boolean")
    return map_config_settings(
        settings,
        AndroidPaths.from_strings(files_dir, cache_dir, native_library_dir),
        android_tts_enabled=tts,
    )


def engine_config_from_json(
    raw_snapshot: str,
    files_dir: str,
    cache_dir: str,
    native_library_dir: str,
) -> object:
    """Convenience entry point for callers which do not need Android options."""

    return map_config_json(raw_snapshot, files_dir, cache_dir, native_library_dir).engine_config
