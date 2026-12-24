"""Android-owned composition and execution of one local video mining run.

Optional data sources warn and disable themselves when they cannot load, so a
missing dictionary or word list degrades the run instead of failing it. That
rule stops at ``MemoryError``, and a phone reaches it far sooner than a desktop:
the wordset union alone is roughly 45 MiB across 480K entries. Swallowing an
allocation failure would silently drop the proper-noun filter the user
configured and keep writing cards from a memory-starved interpreter. Mirrors
``service_factory`` upstream, which re-raises at the same six catches.
"""

from __future__ import annotations

import functools
import logging
from collections.abc import Callable, Mapping, Sequence
from contextlib import ExitStack
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .audio_cache import _RunAudioCache
from .callbacks import CallbackAdapters
from .config_map import (
    AndroidPaths,
    map_config_settings,
)
from .faults import record_fault
from .jobs import JobRegistry, KnownWordsTarget, SentencePreview, registry
from .languages import (
    JAPANESE,
    config_language,
    get_profile,
    known_words_db_path,
    language_kwarg,
    release_other_taggers,
    requires_unidic,
    speech_language_for,
    unavailable_reason_code,
    validated_language,
)
from .protocol import (
    BridgeProtocolError,
    decode_message,
    encode_message,
    normalize_integral_json_number,
    processing_result_to_json,
)
from .unicode_contract import (
    has_leading_or_trailing_python_whitespace,
    is_category_c,
    is_nfc,
)
from .word_audio import ANDROID_TTS_KIND, AndroidWordAudioFetcher

logger = logging.getLogger(__name__)

_VIDEO_REQUEST_FIELDS = frozenset(
    {
        "videoPath",
        "subtitlePath",
        "episodeName",
        "seriesName",
        "sourceLabel",
        "audioTrackOverride",
        "audioOnly",
        "secondarySubtitlePath",
        "secondarySubtitleOffsetMs",
        "cacheDir",
        "nativeLibraryDir",
        "configSnapshot",
    }
)
_CONFIG_SNAPSHOT_FIELDS = frozenset({"settings", "androidTtsEnabled"})
_SUBTITLE_SUFFIXES = frozenset({".ass", ".lrc", ".srt", ".ssa", ".vtt"})
# Desktop's spin box range for the translation track's offset
# (gui/constants.py SUBTITLE_OFFSET_MIN/MAX, +-300 s).
_MAX_SECONDARY_OFFSET_MS = 300_000
# Imported local packs and the bridge-only device voice (``android_tts``,
# android_bridge.word_audio) are the only expression-audio sources the Android
# builder can construct. The cut network kinds (jpod101/googletts/edgetts) and
# the removed URL-template kinds are rejected before any allocation.
_SUPPORTED_EXPRESSION_AUDIO_KINDS = frozenset({"pack", ANDROID_TTS_KIND})


@dataclass(frozen=True, slots=True)
class _VideoRequest:
    video_path: Path
    subtitle_path: Path
    episode_name: str
    series_name: str
    source_label: str | None
    audio_track_override: int | None
    audio_only: bool
    secondary_subtitle_path: Path | None
    secondary_subtitle_offset: float
    cache_dir: Path
    native_library_dir: Path
    settings: Mapping[str, object]
    android_tts_enabled: bool | None


class _DiagnosedPackFetcher:
    """Counts outcomes for one wrapped ``LocalAudioPackFetcher``, privacy-safe.

    The vendored pack fetcher swallows sqlite open/lookup failures to a debug
    log and returns None, so a corrupt installed index is indistinguishable
    from an ordinary miss. This wrapper probes the index once after the first
    miss (via the same public storage API the fetcher uses) and exposes
    ``pack_stats()`` — deliberately NOT named ``stats()`` so the vendored
    ``audio_stage._diagnose`` never picks it up. Only the pack id ever
    appears in diagnostics (no terms, no paths).
    """

    def __init__(self, fetcher: object, db_path: Path | None) -> None:
        self._fetcher = fetcher
        self._db_path = Path(db_path) if db_path is not None else None
        self._attempts = 0
        self._hits = 0
        self._index_unreadable: bool | None = None  # memoized probe result

    @property
    def pack_id(self) -> str:
        return self._fetcher.pack_id

    def fetch(
        self,
        mined_form: str,
        reading: str,
        cancelled_check: Callable[[], bool] | None = None,
    ) -> Path | None:
        return self._delegate(lambda: self._fetcher.fetch(mined_form, reading, cancelled_check))

    def fetch_candidates(
        self,
        candidates: list[tuple[str, str]],
        cancelled_check: Callable[[], bool] | None = None,
    ) -> Path | None:
        return self._delegate(lambda: self._fetcher.fetch_candidates(candidates, cancelled_check))

    def _delegate(self, call: Callable[[], Path | None]) -> Path | None:
        self._attempts += 1
        path = call()
        if path is not None:
            self._hits += 1
        elif self._index_unreadable is None:
            self._index_unreadable = self._probe_once()
        return path

    # storage._LOOKUP_SQL, replicated: importing anki_miner.services here would
    # pull requests via the package __init__, breaking the requests-free lane.
    _PROBE_SQL = (
        "SELECT file, source, speaker, reading FROM entries "
        "WHERE expression = ? AND (? = '' OR reading IS NULL OR reading = ?) "
        "ORDER BY id"
    )

    def _probe_once(self) -> bool:
        """Return True when the pack's sqlite index cannot be opened/queried.

        Same read-only URI open and lookup shape as
        ``anki_miner.services.audio_packs.storage`` (open_readonly + lookup),
        stdlib-only.
        """
        import sqlite3

        if self._db_path is None:
            return False
        try:
            uri = self._db_path.resolve().as_uri() + "?mode=ro"
            conn = sqlite3.connect(uri, uri=True)
            try:
                conn.execute("PRAGMA query_only=ON")
                conn.execute(self._PROBE_SQL, ("猫", "ねこ", "ねこ")).fetchone()
            finally:
                conn.close()
        except (sqlite3.Error, OSError):
            return True
        return False

    def close(self) -> None:
        close = getattr(self._fetcher, "close", None)
        if callable(close):
            close()

    def pack_stats(self) -> dict[str, int]:
        return {
            "attempts": self._attempts,
            "hits": self._hits,
            "index_unreadable": 1 if self._index_unreadable else 0,
        }


class _ExpressionAudioSourceChain:
    """Source-priority composite over the ordered expression-audio fetchers.

    Members are the imported local packs and, outside Japanese, the device
    voice (``AndroidWordAudioFetcher``), in config order. Each member is
    tried in turn; the first hit wins. A member raising is logged and skipped
    so one broken pack falls through to the next.

    ``candidates`` is the active profile's ``AudioDefaults.candidates`` ladder
    builder, exactly as desktop's ``ChainedExpressionAudioFetcher`` takes it.
    The engine's audio stage probes ``candidates_for`` on this TYPE and, finding
    none, would feed every language the Japanese kana ladder.
    """

    def __init__(
        self,
        fetchers: Sequence[object],
        *,
        diagnostic_callback: Callable[[str], None] | None = None,
        cache_lifetime: object | None = None,
        unavailable_pack_ids: Sequence[str] = (),
        pack_registry: object | None = None,
        candidates: Callable[[object], list[tuple[str, str]]] | None = None,
    ) -> None:
        self._fetchers = tuple(fetchers)
        self._candidates = candidates
        self._diagnostic_callback = diagnostic_callback
        self._diagnostic_reported = False
        self._cache_lifetime = cache_lifetime
        self._unavailable_pack_ids = tuple(unavailable_pack_ids)
        # The registry this chain was built from, carried so _build_processor can
        # hand the same scanned handle to EpisodeProcessor's staleness gate — the
        # gate reads per-pack schema_ok off the registry, and the chain above has
        # already dropped every stale pack. Exposed here rather than rescanned
        # because the scan must stay behind the kind validation that runs first.
        self.pack_registry = pack_registry

    def _diagnostic_summary(self) -> str | None:
        details: list[str] = []
        for fetcher in self._fetchers:
            pack_stats = getattr(fetcher, "pack_stats", None)
            if not callable(pack_stats):
                continue
            try:
                stats = pack_stats()
            except Exception:
                continue
            if stats.get("index_unreadable") and not stats.get("hits") and stats.get("attempts"):
                details.append(f"pack '{fetcher.pack_id}' index unreadable ({stats['attempts']} lookups failed)")
        if self._unavailable_pack_ids:
            details.append("enabled packs unavailable: " + ", ".join(sorted(self._unavailable_pack_ids)))
        return f"Expression audio: {'; '.join(details)}" if details else None

    def candidates_for(self, word: object) -> list[tuple[str, str]]:
        """The ``(term, reading)`` ladder for :meth:`fetch_candidates` (desktop ``candidates_for``)."""
        if self._candidates is not None:
            return self._candidates(word)
        from anki_miner.services.audio_fetch_common import expression_audio_candidates

        return expression_audio_candidates(word)  # type: ignore[arg-type]

    def fetch(
        self,
        mined_form: str,
        reading: str,
        cancelled_check: Callable[[], bool] | None = None,
    ) -> Path | None:
        for fetcher in self._fetchers:
            if cancelled_check is not None and cancelled_check():
                return None
            try:
                path = fetcher.fetch(mined_form, reading, cancelled_check)
            except MemoryError:
                raise
            except Exception:
                logger.exception("Expression-audio source fetch failed")
                continue
            if path is not None:
                pin = getattr(self._cache_lifetime, "pin", None)
                if callable(pin) and not pin(path):
                    continue
                return path
        return None

    def fetch_candidates(
        self,
        candidates: list[tuple[str, str]],
        cancelled_check: Callable[[], bool] | None = None,
    ) -> Path | None:
        for fetcher in self._fetchers:
            if cancelled_check is not None and cancelled_check():
                return None
            try:
                path = fetcher.fetch_candidates(candidates, cancelled_check)
            except MemoryError:
                raise
            except Exception:
                logger.exception("Expression-audio source fetch failed")
                continue
            if path is not None:
                pin = getattr(self._cache_lifetime, "pin", None)
                if callable(pin) and not pin(path):
                    continue
                return path
        return None

    def close(self) -> None:
        if not self._diagnostic_reported:
            self._diagnostic_reported = True
            summary = self._diagnostic_summary()
            if summary is not None and self._diagnostic_callback is not None:
                try:
                    self._diagnostic_callback(summary)
                except Exception:
                    logger.exception("Failed to report expression-audio diagnostic")
        for fetcher in self._fetchers:
            close = getattr(fetcher, "close", None)
            if callable(close):
                try:
                    close()
                except Exception:
                    logger.debug("Expression-audio source close failed", exc_info=True)
        close_lifetime = getattr(self._cache_lifetime, "close", None)
        if callable(close_lifetime):
            try:
                close_lifetime()
            except Exception:
                logger.debug("Expression-audio cache lifetime close failed", exc_info=True)


class _PostProcessCleanupError(Exception):
    """Cleanup failed after the engine had already produced a terminal result."""

    def __init__(self, result: object) -> None:
        super().__init__("post-process cleanup failed")
        self.result = result


def _invalid_request(detail: str) -> BridgeProtocolError:
    return BridgeProtocolError("invalid_video_mining_request", detail)


def _absolute_path(field_name: str, value: object) -> Path:
    if not isinstance(value, str) or not value or "\x00" in value:
        raise _invalid_request(f"{field_name} must be a non-empty path string")
    path = Path(value)
    if not path.is_absolute():
        raise _invalid_request(f"{field_name} must be an absolute path")
    return path


def _canonical_label(field_name: str, value: object, *, allow_empty: bool = False) -> str:
    if not isinstance(value, str) or (not value and not allow_empty):
        raise _invalid_request(f"{field_name} must be a non-empty string")
    if has_leading_or_trailing_python_whitespace(value):
        raise _invalid_request(f"{field_name} must not have leading or trailing whitespace")
    if not is_nfc(value):
        raise _invalid_request(f"{field_name} must use NFC Unicode normalization")
    if any(is_category_c(ord(character)) for character in value):
        raise _invalid_request(f"{field_name} contains a forbidden character")
    return value


def _optional_source_label(value: object) -> str | None:
    if value is None:
        return None
    return _canonical_label("sourceLabel", value)


def _optional_audio_track(value: object) -> int | None:
    if value is None:
        return None
    converted = normalize_integral_json_number(value)
    if converted is None or converted < 0:
        raise _invalid_request("audioTrackOverride must be a non-negative integer or null")
    return converted


def _subtitle_path(field_name: str, value: object) -> Path:
    path = _absolute_path(field_name, value)
    if path.suffix.lower() not in _SUBTITLE_SUFFIXES:
        raise _invalid_request(f"{field_name} must preserve a supported subtitle filename suffix")
    return path


def _optional_secondary_subtitle(value: object) -> Path | None:
    if value is None:
        return None
    return _subtitle_path("secondarySubtitlePath", value)


def _secondary_offset_seconds(value: object) -> float:
    converted = normalize_integral_json_number(value)
    if converted is None or abs(converted) > _MAX_SECONDARY_OFFSET_MS:
        limit = _MAX_SECONDARY_OFFSET_MS
        raise _invalid_request(f"secondarySubtitleOffsetMs must be an integer from {-limit} to {limit}")
    return converted / 1000.0


def _parse_request(raw_request: str) -> _VideoRequest:
    payload = decode_message(raw_request, expected_type="mining.video.run")
    if set(payload) != _VIDEO_REQUEST_FIELDS:
        raise _invalid_request(f"Expected payload fields: {sorted(_VIDEO_REQUEST_FIELDS)!r}")

    snapshot = payload["configSnapshot"]
    if not isinstance(snapshot, dict) or not set(snapshot).issubset(_CONFIG_SNAPSHOT_FIELDS):
        raise _invalid_request("configSnapshot fields are invalid")
    if "settings" not in snapshot or not isinstance(snapshot["settings"], dict):
        raise _invalid_request("configSnapshot.settings must be an object")

    android_tts_enabled = snapshot.get("androidTtsEnabled")
    if "androidTtsEnabled" in snapshot and type(android_tts_enabled) is not bool:
        raise _invalid_request("configSnapshot.androidTtsEnabled must be a boolean")

    audio_only = payload["audioOnly"]
    if type(audio_only) is not bool:
        raise _invalid_request("audioOnly must be a boolean")

    return _VideoRequest(
        video_path=_absolute_path("videoPath", payload["videoPath"]),
        subtitle_path=_subtitle_path("subtitlePath", payload["subtitlePath"]),
        # Empty is legal here alone: Kotlin sends it when the picked file has no
        # usable name, and _resolve_identity honours "" so the source field ends
        # up bare rather than repeating the synthetic lane label.
        episode_name=_canonical_label("episodeName", payload["episodeName"], allow_empty=True),
        # Validated as before, though the engine is now handed a blank series
        # (_process_episode).
        series_name=_canonical_label("seriesName", payload["seriesName"]),
        source_label=_optional_source_label(payload["sourceLabel"]),
        audio_track_override=_optional_audio_track(payload["audioTrackOverride"]),
        audio_only=audio_only,
        # A translation track Kotlin staged next to the primary. The engine
        # parses it in-process (parse_raw_entries), so it never reaches ffmpeg.
        secondary_subtitle_path=_optional_secondary_subtitle(payload["secondarySubtitlePath"]),
        secondary_subtitle_offset=_secondary_offset_seconds(payload["secondarySubtitleOffsetMs"]),
        cache_dir=_absolute_path("cacheDir", payload["cacheDir"]),
        native_library_dir=_absolute_path("nativeLibraryDir", payload["nativeLibraryDir"]),
        settings=dict(snapshot["settings"]),
        android_tts_enabled=android_tts_enabled,
    )


def _ensure_runtime_ready(settings: Mapping[str, object]) -> Path:
    """Fail before admission unless every prerequisite of the run's language is fixed.

    Only Japanese tokenizes with UniDic through the S1a tagger; every other
    vendored language brings its own tokenizer. A language whose profile says it
    cannot mine here (its data pack is not installed) is refused with its Android
    reason code, instead of failing deep inside parser construction. An admitted
    run releases every other language's cached tagger first (desktop S23).
    """

    from .bootstrap import require_initialized

    home = Path(require_initialized())
    language = validated_language(settings.get("language", JAPANESE))
    if not requires_unidic(language):
        reason = unavailable_reason_code(get_profile(language))
        if reason is not None:
            raise BridgeProtocolError("language_unavailable", reason)
        release_other_taggers(language)
        return home

    from .tokenizer_selection import selected_tokenizer_backend
    from .unidic_resource import require_registered_unidic

    require_registered_unidic()
    if selected_tokenizer_backend() != "s1a":
        raise BridgeProtocolError(
            "tokenizer_configuration_required",
            "The selected Android S1a tokenizer must be configured before mining",
        )
    release_other_taggers(language)
    return home


def _map_config(request: _VideoRequest, files_dir: Path) -> object:
    return map_config_settings(
        request.settings,
        AndroidPaths(
            files_dir=files_dir,
            cache_dir=request.cache_dir,
            native_library_dir=request.native_library_dir,
        ),
        android_tts_enabled=request.android_tts_enabled,
    ).engine_config


def _known_words_target(config: object) -> KnownWordsTarget | None:
    """Where this run's curation "mark known" writes: its language's own file and fold.

    None (the registry's Japanese default, ``filesDir/known_words.db``) only for
    a config double that carries no path; a mapped config always does.
    """

    base = getattr(config, "known_words_db_path", None)
    if base is None:
        return None
    language = config_language(config)
    return KnownWordsTarget(known_words_db_path(Path(base), language), language)


def _show_optional_failure(
    presenter: object,
    message: str,
    error: Exception,
    *,
    service: str,
) -> None:
    logger.warning("optional_service_failed service=%s message=%s", service, message, exc_info=error)
    presenter.show_warning(f"{message}: {error}")


def _close_without_masking(resource: object | None, label: str) -> None:
    if resource is None:
        return
    close = getattr(resource, "close", None)
    if not callable(close):
        return
    try:
        close()
    except BaseException:
        logger.exception("Failed to close %s while preserving the primary failure", label)


def _build_expression_audio_source_chain(
    config: object,
    diagnostic_callback: Callable[[str], None] | None = None,
    *,
    tts_callbacks: object | None = None,
    run_id: str | None = None,
) -> _ExpressionAudioSourceChain | None:
    """Compose the ordered expression-audio source chain for one run.

    Mirrors the desktop ``_build_expression_audio_fetcher`` composition minus
    the cut network kinds. Config order is source priority: the imported local
    packs are tried in the user's chosen order, and an enabled ``android_tts``
    entry speaks the word with the device voice through ``tts_callbacks`` (the
    run's EngineCallbacks). Without them that entry builds nothing.
    """

    entries = tuple(getattr(config, "expression_audio_chain", ()))

    # Reject-before-allocate: any unsupported kind raises, and BEFORE any
    # Session/import/packs-dir scan. Validate every entry first so a bad kind
    # cannot slip through after a valid one has already allocated resources.
    if any(getattr(entry, "kind", None) not in _SUPPORTED_EXPRESSION_AUDIO_KINDS for entry in entries):
        raise BridgeProtocolError(
            "unsupported_android_feature",
            "Android expression audio supports local packs and the device voice only",
        )

    # Two-part fetch-gate mirror (audio_stage.py): the expression_audio Anki
    # field must be mapped and at least one entry enabled, else the fetcher is
    # never consulted and building it would be wasted I/O.
    if not getattr(config, "anki_fields", {}).get("expression_audio") or not any(
        getattr(entry, "enabled", False) for entry in entries
    ):
        return None

    # Function-local imports are load-bearing: bootstrap and tokenizer resource
    # registration must precede every engine service import, and the engine
    # package pulls ``requests`` at import, so the requests-free host test lane
    # must be able to import ``mining`` without reaching these.
    from anki_miner.config.paths import ANKI_MINER_HOME
    from anki_miner.services.audio_packs.registry import AudioPackRegistry

    # The pack copy cache stays UNDER the approved LOCAL_AUDIO_CACHE_ROOT
    # (audio_cache/local_packs), the already-approved media-staging prefix
    # (startsWith approval).
    cache_root = ANKI_MINER_HOME / "audio_cache" / "local_packs"
    cache_lifetime = _RunAudioCache(cache_root)

    # Each resolved fetcher is wrapped so pack lookup failures become visible
    # in the run summary instead of dying in the vendored fetcher's debug log.
    pack_fetchers_by_id: dict[str, object] = {}
    pack_registry = AudioPackRegistry(config.audio_packs_root)
    pack_registry.load()
    metas = getattr(pack_registry, "packs", None)
    if not isinstance(metas, dict):
        metas = {}
    for pack_fetcher in pack_registry.build_fetcher_chain(config, cache_root):
        meta = metas.get(pack_fetcher.pack_id)
        db_path = getattr(meta, "db_path", None) if meta is not None else None
        pack_fetchers_by_id[pack_fetcher.pack_id] = _DiagnosedPackFetcher(pack_fetcher, db_path)

    # Config order = source priority. This loop never raises: an unknown or
    # missing pack is skipped (matching desktop), so combined with the
    # validate-all-first check the reject-before-allocate invariant holds.
    language = config_language(config)
    audio = None if language == JAPANESE else get_profile(language).audio
    fetchers: list[object] = []
    unavailable_pack_ids: list[str] = []
    for entry in entries:
        if not getattr(entry, "enabled", False):
            continue
        if getattr(entry, "kind", None) == ANDROID_TTS_KIND:
            # config_map admits this kind only outside Japanese.
            if tts_callbacks is not None and run_id is not None and audio is not None:
                fetchers.append(
                    AndroidWordAudioFetcher(
                        tts_callbacks,
                        run_id,
                        Path(config.media_temp_folder).parent,
                        cache_root / ANDROID_TTS_KIND,
                        language=speech_language_for(language, getattr(config, "script_variant", "")),
                        speakable=audio.speakable,
                    )
                )
            continue
        pack_id = getattr(entry, "pack_id", None)
        if pack_id is None:
            continue
        resolved = pack_fetchers_by_id.get(pack_id)
        if resolved is None:
            # Enabled in config but not resolvable on disk (corrupt index
            # skipped at scan, stale schema, missing content dir) — report
            # the id in the run summary instead of vanishing silently.
            unavailable_pack_ids.append(pack_id)
            continue
        fetchers.append(resolved)

    return _ExpressionAudioSourceChain(
        fetchers,
        diagnostic_callback=diagnostic_callback,
        cache_lifetime=cache_lifetime,
        unavailable_pack_ids=unavailable_pack_ids,
        pack_registry=pack_registry,
        candidates=None if audio is None else audio.candidates,
    )


def _word_filter_seams(profile: object, config: object) -> dict[str, object]:
    """``service_factory.create_services``' WordFilterService seams for a non-ja profile."""

    from anki_miner.languages.registry import bound_mined_form

    return {
        "mined_form": bound_mined_form(profile, config),
        "script": profile.script,
        "dedup_fold": profile.dedup_fold,
        "expression_tracks_surface": getattr(profile.mined_form, "expression_tracks_surface", None),
        "sentence_annotation": profile.sentence_annotator is not None,
    }


def _word_list_seams(profile: object) -> dict[str, object]:
    """``service_factory.create_services``' WordListService seams, for every language.

    The fold, and the normaliser the parser applies before a card front exists,
    so a ｺｰﾋｰ entry meets the コーヒー front. The ladder is
    ``import_decode_ladder``'s: Japanese keeps the UTF-8 default (``None``),
    since EUC-JP bytes decode as cp932 without raising; gated on the profile
    object, as desktop gates it.
    """

    from anki_miner.utils.subtitle_encoding import script_check_kwarg

    ladder = None if profile is get_profile(JAPANESE) else profile.import_encodings
    return {
        "dedup_fold": profile.dedup_fold,
        "normalize": profile.normalize,
        "encodings": ladder,
        **script_check_kwarg(ladder, profile.script),
    }


def _build_processor(
    config: object,
    adapters: CallbackAdapters,
    anki_adapter: object,
    *,
    sentence_audio_fetcher: object | None = None,
) -> object:
    """Mirror the desktop service factory without importing cut fetchers.

    A Japanese run keeps desktop's Japanese call shapes exactly: desktop omits
    each language seam whose ja value is the engine default (``_lookup_kwarg``,
    ``language_kwarg``), and the word-filter seams' ja values are proven equal to
    its defaults in the A.5 sweep. Every other language gets what
    ``service_factory.create_services`` hands it from the profile.
    """

    # These imports intentionally name only the vendored execution closure.
    # Importing desktop gui.utils.service_factory would eagerly pull YouTube and
    # network TTS implementations which are outside the Android product.
    from anki_miner.orchestration.episode_processor import EpisodeProcessor
    from anki_miner.services.definition_service import DefinitionService
    from anki_miner.services.dictionary.registry import DictionaryRegistry
    from anki_miner.services.frequency.multi_frequency_service import (
        MultiFrequencyService,
    )
    from anki_miner.services.frequency.registry import FrequencySourceRegistry
    from anki_miner.services.known_word_db import KnownWordDB
    from anki_miner.services.media_extractor import MediaExtractorService
    from anki_miner.services.pitch_accent.multi_pitch_service import (
        MultiPitchAccentService,
    )
    from anki_miner.services.pitch_accent.registry import PitchSourceRegistry
    from anki_miner.services.stats_service import StatsService
    from anki_miner.services.subtitle_parser import SubtitleParserService
    from anki_miner.services.word_filter import WordFilterService
    from anki_miner.services.word_list_service import WordListService, active_whitelist
    from anki_miner.services.wordset_service import WordsetService

    definition_service: object | None = None
    frequency_service: object | None = None
    expression_audio_fetcher: _ExpressionAudioSourceChain | None = None
    language = config_language(config)
    profile = None if language == JAPANESE else get_profile(language)
    try:
        dictionary_registry = DictionaryRegistry(config.dicts_root)
        try:
            dictionary_registry.load()
        except OSError as error:
            _show_optional_failure(
                adapters.presenter,
                "Couldn't scan dictionaries folder",
                error,
                service="dictionary_registry",
            )
        providers = dictionary_registry.build_provider_chain(config)
        # registry= is load-bearing, not decoration: the processor's pre-flight
        # check_offline_dictionary asks has_usable_offline_provider, which
        # returns False for a registry-less service and aborts the whole run.
        definition_service = DefinitionService(
            config,
            providers=providers,
            registry=dictionary_registry,
            **({} if profile is None else {"lookup": profile.lookup}),
        )

        has_indexed_dictionary = any(entry.kind == "indexed" and entry.enabled for entry in config.dictionary_chain)
        if has_indexed_dictionary:
            try:
                definition_service.ensure_loaded()
            except MemoryError:
                raise  # never an optional-source miss; see the module note
            except Exception as error:
                _show_optional_failure(
                    adapters.presenter,
                    "Couldn't load dictionary chain",
                    error,
                    service="dictionary_chain",
                )

        # Built before the parser, not with the other optional services at the
        # end: upstream moved it here when the parser gained ``name_lookup``,
        # whose only source is this service's ``excluded_terms`` probe.
        wordset_service = None
        if config.excluded_wordsets:
            try:
                wordset_service = WordsetService(enabled_ids=config.excluded_wordsets)
                wordset_service.load()
                if not wordset_service.is_available():
                    wordset_service = None
            except MemoryError:
                raise  # never an optional-source miss; see the module note
            except Exception as error:
                _show_optional_failure(
                    adapters.presenter,
                    "Couldn't load name wordsets",
                    error,
                    service="name_wordsets",
                )
                wordset_service = None

        # Built before the parser, as upstream does: the whitelist is the
        # parser's rescue probe (R1).
        word_list_service = None
        if config.use_blacklist or config.use_whitelist:
            try:
                word_list_service = WordListService(
                    blacklist_path=(config.blacklist_path if config.use_blacklist else None),
                    whitelist_path=(config.whitelist_path if config.use_whitelist else None),
                    **_word_list_seams(get_profile(language)),
                )
                word_list_service.load()
            except MemoryError:
                raise  # never an optional-source miss; see the module note
            except Exception as error:
                _show_optional_failure(
                    adapters.presenter,
                    "Couldn't load word lists",
                    error,
                    service="word_lists",
                )
                word_list_service = None

        # Desktop's _create_subtitle_parser: the profile factory injects the card
        # front, reading, normaliser and script gate a non-ja language needs; ja
        # keeps the literal class with its factory's seams: the script gate (a
        # two-line cue's romaji line), the Chinese-line and Chinese-style skips,
        # the 〔…〕 sound-label strip and the UniDic name-piece rejects.
        if profile is None:
            from anki_miner.utils.ja_normalize import chinese_style_lines, is_chinese_line, strip_caption_labels

            parser_factory = SubtitleParserService
            parser_seams = {
                "has_target_script": get_profile(JAPANESE).script.contains_target_script,
                "skip_line": is_chinese_line,
                "strip_labels": strip_caption_labels,
                "skip_style_lines": chinese_style_lines,
                "name_piece_rejects": True,
            }
        else:
            parser_factory = profile.create_parser
            parser_seams = {}
        # R1: the run's whitelist rescues tokens the parse gates would drop, under
        # the same gate as the phase-2 partition (off under bypass).
        whitelist = active_whitelist(config, word_list_service)
        subtitle_parser = parser_factory(
            config,
            **parser_seams,
            term_lookup=(definition_service.offline_terms_exist if has_indexed_dictionary else None),
            # Merges multi-token name spans before the proper-noun and name-list
            # filters run; unidic splits 夏油 into single kanji, so without it
            # both filters only ever see fragments.
            name_lookup=(wordset_service.excluded_terms if wordset_service is not None else None),
            reading_lookup=(definition_service.offline_term_readings if has_indexed_dictionary else None),
            kana_attest_lookup=(definition_service.has_offline_definitions if has_indexed_dictionary else None),
            term_common_lookup=(definition_service.offline_term_commonness if has_indexed_dictionary else None),
            # Without this the deinflection resolver fails closed to orth_base
            # and じる/ずる front rewriting silently stops.
            term_rules_lookup=(definition_service.offline_deinflection_terms_exist if has_indexed_dictionary else None),
            # Read only by a profile's token_post_pass, which ja has none of, so a
            # ja run is unchanged; passed as desktop passes it so a language that
            # has one resolves its card fronts.
            form_lookup=(definition_service.offline_term_rows if has_indexed_dictionary else None),
            force_include=whitelist.is_whitelisted if whitelist is not None else None,
        )
        # Through the parser's accessor, never the engine object: a second
        # reference would outlive the parser's release_tagger. A regenerated
        # sentence (line expansion) reads the parser's own display stream.
        word_filter = WordFilterService(
            config,
            tagger_source=subtitle_parser._tagger,
            sentence_tokens=subtitle_parser.sentence_display_tokens,
            **({} if profile is None else _word_filter_seams(profile, config)),
        )
        media_extractor = MediaExtractorService(config)
        expression_audio_fetcher = _build_expression_audio_source_chain(
            config,
            diagnostic_callback=adapters.presenter.show_warning,
            tts_callbacks=getattr(adapters, "callbacks", None),
            run_id=getattr(adapters, "run_id", None),
        )
        # Same staleness-gate reason as pitch_registry below, one step removed:
        # the chain builder owns the scan (it must stay behind the kind
        # validation), so the handle comes back off the chain. None whenever no
        # pack is in play — the chain's own gate and the desktop factory's
        # _load_audio_pack_registry share that predicate — which is exactly when
        # audio packs must not be gated.
        audio_pack_registry = getattr(expression_audio_fetcher, "pack_registry", None)

        pitch_accent_service = None
        # Constructed outside the try and kept past it: the staleness gate reads
        # per-slot schema_ok metas off the registry, and the built chain has
        # already dropped every stale slot, so a chain-only handoff makes the
        # gate never fire.
        pitch_registry = None
        if config.pitch_active:
            try:
                pitch_registry = PitchSourceRegistry(config.pitch_root)
                pitch_registry.load()
                loaded_pitch = [p for p in pitch_registry.build_sources(config) if p.load()]
                # Ordered by the user's chain, not by registry build order:
                # the service is first-hit-wins, so the order decides which
                # source answers a word carried by more than one.
                pitch_by_id: dict[str, list[object]] = {}
                for provider in loaded_pitch:
                    pitch_by_id.setdefault(provider.source_id, []).append(provider)
                pitch_providers = []
                for entry in config.pitch_chain:
                    if not entry.enabled:
                        continue
                    available = pitch_by_id.get(entry.source_id, [])
                    if available:
                        pitch_providers.append(available.pop(0))
                    else:
                        adapters.presenter.show_warning(f"Pitch accent source '{entry.source_id}' unavailable; skipped")
                if pitch_providers:
                    pitch_accent_service = MultiPitchAccentService(pitch_providers)
                else:
                    # An enabled chain entry can still point at a missing or
                    # unreadable on-disk index. Not an error; pitch fields stay
                    # empty for the run.
                    adapters.presenter.show_warning("No pitch accent source could be loaded")
            except MemoryError:
                raise  # never an optional-source miss; see the module note
            except Exception as error:
                _show_optional_failure(
                    adapters.presenter,
                    "Couldn't load pitch accent data",
                    error,
                    service="pitch_accent",
                )
                pitch_accent_service = None
                pitch_registry = None

        # Kept past its try for the same staleness-gate reason as pitch_registry.
        frequency_registry = None
        if config.frequency_active:
            frequency_providers: list[object] = []
            candidates: list[object] = []
            try:
                frequency_registry = FrequencySourceRegistry(config.freqs_root)
                frequency_registry.load()
                candidates = frequency_registry.build_sources(config)
                for provider in candidates:
                    if provider.load():
                        frequency_providers.append(provider)
                if frequency_providers:
                    frequency_service = MultiFrequencyService(frequency_providers)
            except MemoryError:
                raise  # never an optional-source miss; see the module note
            except Exception as error:
                for provider in candidates:
                    _close_without_masking(provider, "frequency provider")
                _show_optional_failure(
                    adapters.presenter,
                    "Couldn't load frequency data",
                    error,
                    service="frequency",
                )
                frequency_service = None
                frequency_registry = None

        try:
            known_word_db = KnownWordDB(
                known_words_db_path(config.known_words_db_path, language),
                **language_kwarg(language),
            )
            if config.use_known_words_db:
                known_word_db.initialize()
        except MemoryError:
            raise  # never an optional-source miss; see the module note
        except Exception as error:
            _show_optional_failure(
                adapters.presenter,
                "Couldn't initialize known word database",
                error,
                service="known_words",
            )
            known_word_db = None

        stats_service = StatsService(config.stats_db_path, **language_kwarg(language))
        if not stats_service.load():
            stats_service = None

        return EpisodeProcessor(
            config=config,
            subtitle_parser=subtitle_parser,
            word_filter=word_filter,
            media_extractor=media_extractor,
            definition_service=definition_service,
            anki_service=anki_adapter,
            presenter=adapters.presenter,
            pitch_accent_service=pitch_accent_service,
            frequency_service=frequency_service,
            known_word_db=known_word_db,
            word_list_service=word_list_service,
            wordset_service=wordset_service,
            stats_service=stats_service,
            youtube_fetcher=None,
            expression_audio_fetcher=expression_audio_fetcher,
            dictionary_registry=dictionary_registry,
            frequency_registry=frequency_registry,
            pitch_registry=pitch_registry,
            audio_pack_registry=audio_pack_registry,
            sentence_audio_fetcher=sentence_audio_fetcher,
            **({} if profile is None else {"profile": profile}),
        )
    except BaseException:
        _close_without_masking(expression_audio_fetcher, "expression-audio chain")
        _close_without_masking(frequency_service, "frequency service")
        _close_without_masking(definition_service, "definition service")
        raise


class _SentencePreview:
    """The curation preview desktop's curator paints from the run's own cues.

    Desktop's curator holds both cue lists and derives two things the card will
    carry: the automatic cue merge (``merge_incomplete_cues``), which it
    re-derives for a picked sentence (``_restamp_auto_expansion``), and the
    secondary track's line over the shown window (``_translation_cell_values``).
    Kotlin holds neither, so each curation sentence carries both, computed with
    the same engine functions over the same ``parse_raw_entries`` calls the
    processor makes (``_auto_stamp_line_expansions`` for the primary track,
    ``_load_secondary_entries`` for the second). Each file is parsed on first
    use, after the processor has already read it; a run with neither feature
    parses nothing and sends nothing new.
    """

    def __init__(self, processor: Any, config: Any, request: _VideoRequest) -> None:
        self._processor = processor
        self._config = config
        self._request = request

    @functools.cached_property
    def _entries(self) -> list[tuple[float, float, str]]:
        return self._processor.subtitle_parser.parse_raw_entries(self._request.subtitle_path)

    @functools.cached_property
    def _secondary_entries(self) -> list[tuple[float, float, str]]:
        parser = self._processor.subtitle_parser
        return parser.parse_raw_entries(self._request.secondary_subtitle_path, 0.0, encodings=(), translation=True)

    def _cue_index(self, word: Any) -> int | None:
        """The processor's own cue match: tight tolerance and the exact cue text."""

        from anki_miner.services.word_filter import find_cue_index

        index = find_cue_index(self._entries, word.start_time, word.sentence, tolerance=1e-3)
        return index if index is not None and self._entries[index][2] == word.sentence else None

    def __call__(self, word: Any, *, default: bool) -> SentencePreview:
        from anki_miner.services.word_filter import merge_cue_window

        expansion: tuple[int, int] = word.line_expansion
        index: int | None = None
        # The default sentence carries the engine's own stamp verbatim, refusals
        # included: under i+1 an unmerged fragment is the engine keeping its i+1
        # sentence, and re-deriving would open the curator on an i+2 one. Only a
        # variant, which the stamp never reached, re-derives the merge.
        if not default and expansion == (0, 0) and self._config.merge_incomplete_cues:
            from anki_miner.languages.registry import config_language, get_profile
            from anki_miner.services.cue_merge import auto_line_expansion, merge_budget_seconds

            index = self._cue_index(word)
            if index is not None:
                expansion = auto_line_expansion(
                    self._entries,
                    index,
                    get_profile(config_language(self._config)).sentence_rules,
                    max_seconds=merge_budget_seconds(self._config.audio_padding),
                )
        translation = ""
        if self._request.secondary_subtitle_path is not None:
            from anki_miner.services.secondary_subtitles import match_secondary_line

            start, end = word.start_time, word.end_time
            if expansion != (0, 0):
                index = self._cue_index(word) if index is None else index
                if index is not None:
                    window = merge_cue_window(self._entries, index, *expansion)
                    start, end = window.start, window.end
            translation = match_secondary_line(
                self._secondary_entries,
                start,
                end,
                offset=self._request.secondary_subtitle_offset,
            )
        return SentencePreview(line_expansion=expansion, translation=translation)


def _run_audio_index(extractor: Any, video_path: Path, override: int | None) -> int | None:
    """The audio track this run extracts from, as an ordinal among the file's audio tracks.

    The user's pick when there is one. Otherwise the extractor's own cached
    probes: its mining-language pick, mapped from ffmpeg's global stream index
    to the track ordinal the preview selects by, or the first audio track,
    which extraction maps (``0:a:0``) when nothing matched. None when the file
    has no audio track (or the probe failed).
    """

    if override is not None:
        return override
    global_index = extractor._get_japanese_audio_stream(video_path)
    streams = extractor._list_audio_streams_cached(video_path)
    if global_index is None:
        return 0 if streams else None
    return next((stream.audio_index for stream in streams if stream.global_index == global_index), None)


def _process_episode(
    request: _VideoRequest,
    config: object,
    adapters: CallbackAdapters,
) -> object:
    """Construct one fresh processor, invoke the desktop entry point, clean up."""

    from .anki_adapter import AndroidAnkiAdapter, AnkiOperationCancelled

    if adapters.cancel_event.is_set():
        raise AnkiOperationCancelled("runVideo", "Mining was cancelled", False)

    stack = ExitStack()
    try:
        anki_adapter = stack.enter_context(
            AndroidAnkiAdapter(
                config,
                adapters.anki,
                cancellation_check=adapters.cancel_event.is_set,
                request_cancellation=adapters.cancel_event.set,
            )
        )
        processor = _build_processor(config, adapters, anki_adapter)
        stack.callback(processor.close)
        adapters.sentence_preview = _SentencePreview(processor, config, request)
        adapters.audio_index = lambda: _run_audio_index(
            processor.media_extractor,
            request.video_path,
            request.audio_track_override,
        )
        from .definitions import clear_run_dictionaries, register_run_dictionaries

        register_run_dictionaries(adapters.run_id, config, video_path=request.video_path)
        try:
            result = processor.process_episode(
                request.video_path,
                request.subtitle_path,
                progress_callback=adapters.progress,
                curation_callback=adapters.curate,
                episode_name_override=request.episode_name,
                # Kotlin's series is a synthetic lane label ("Local video"): SAF
                # hands over a display name, never a parent folder. A blank
                # series keeps it out of the card's Source field, which the
                # engine composes from the parts that are not blank, and out of
                # the {series} tag; _resolve_identity honours "". The run's
                # stats rows record no series (Android never reads them); its
                # receipt and Undo record are Kotlin's and keep the label.
                series_name_override="",
                audio_track_override=request.audio_track_override,
                source_label_override=request.source_label,
                audio_only=request.audio_only,
                secondary_subtitle_file=request.secondary_subtitle_path,
                secondary_subtitle_offset=request.secondary_subtitle_offset,
                cancel_event=adapters.cancel_event,
            )
        finally:
            clear_run_dictionaries(adapters.run_id)
    except BaseException:
        try:
            stack.close()
        except BaseException:
            logger.exception("Mining cleanup failed while preserving the primary failure")
        raise
    try:
        stack.close()
    except Exception as error:
        logger.exception("Mining produced a result but resource cleanup failed")
        raise _PostProcessCleanupError(result) from error
    return result


def _result_terminal(run_id: str, result: object) -> tuple[str, str]:
    # This must remain the desktop classifier, not an Android reimplementation.
    from anki_miner.models.processing import classify_result, result_error_text

    outcome = classify_result(result).value
    terminal_error = (
        {
            "code": "processing_failed",
            "message": result_error_text(result),
        }
        if outcome == "failed"
        else None
    )
    return outcome, encode_message(
        "mining.terminal",
        {
            "runId": run_id,
            "outcome": outcome,
            "result": processing_result_to_json(result),
            "error": terminal_error,
        },
    )


def _android_engine_message(message: str) -> str:
    """Re-word the one engine message that names desktop-only menus.

    Engine exception text crosses the bridge verbatim, and the offline-dictionary
    pre-flight tells the user to "Use Tools → Download Recommended Resources or
    Settings → Dictionaries" — two surfaces Android does not have. Matched against
    the engine's own constant rather than a substring, so an upstream re-wording
    surfaces the desktop text again (visible, and caught by the bridge test) rather
    than silently mapping the wrong message.
    """

    from anki_miner.orchestration.episode_processor import (
        _OFFLINE_DICTIONARY_REQUIRED_MESSAGE,
    )

    if message == _OFFLINE_DICTIONARY_REQUIRED_MESSAGE:
        return "No usable offline dictionary is installed. Import one in Settings, under Dictionaries."
    return message


def _stale_resource_names(message: str) -> str | None:
    """The quoted names a resource-staleness ``SetupError`` lists, or None for any other message.

    The staleness gate writes one line per stale family and ends each with a
    desktop Settings path ("… — Settings → Word Audio → More → Reimport All").
    Kotlin renders its own localized sentence for the ``resources_stale`` code, so
    only the names cross, as the engine quoted them. The fixed text around the
    names comes from re-running the engine's own formatter with sentinel names,
    so an upstream re-wording stops matching and the message falls back to
    ``setup_incomplete`` verbatim (visible, and caught by the bridge test).
    """

    from anki_miner.services.resource_staleness import (
        _FAMILY_LABELS,
        format_stale_family_message,
    )

    sentinel = "'\x00'"
    shapes: list[tuple[str, str]] = []
    for family in _FAMILY_LABELS:
        for count in (1, 2):
            probe = format_stale_family_message(family, ["\x00"] * count)
            shapes.append((probe[: probe.index(sentinel)], probe[probe.rindex(sentinel) + len(sentinel) :]))
    names: list[str] = []
    for line in message.split("\n"):
        shape = next(
            (
                (head, tail)
                for head, tail in shapes
                if len(line) > len(head) + len(tail) and line.startswith(head) and line.endswith(tail)
            ),
            None,
        )
        if shape is None:
            return None
        head, tail = shape
        names.append(line[len(head) : len(line) - len(tail)])
    return ", ".join(names)


def _exception_terminal(
    run_id: str,
    error: BaseException,
    *,
    cancelled: bool,
    log: logging.Logger,
) -> tuple[str, str]:
    """Classify a raised failure into a terminal, logging it under a fault id.

    ``log`` is the calling lane's logger, required rather than defaulted so the
    record's logger name always names the lane that failed. The caller must not
    log the same exception again, or the fault id and the traceback land in
    different records.
    """

    outcome = "cancelled" if cancelled else "failed"
    fault_id: str | None = None
    if cancelled:
        code = "cancelled"
        message = str(error) or "Mining was cancelled"
    elif isinstance(error, BridgeProtocolError):
        code = error.code
        message = str(error)
        # A stable machine code and a deliberate message already identify this
        # failure, so it needs a traceback but not a correlation key.
        log.error("Mining failed with protocol error code=%s outcome=fail", code, exc_info=error)
    else:
        # Record before importing the engine: this import is itself a known
        # failure mode (ANKI_MINER_HOME ordering, the PyQt6 shim), and if it
        # raises, the exception being classified must still have left a record.
        fault_id = record_fault(log, "Mining failed", error)
        # Only deliberate engine-domain messages cross the public boundary.
        # Raw RuntimeError/OSError text can contain filesystem/provider detail.
        from anki_miner.exceptions import SetupError
        from anki_miner.exceptions.base import AnkiMinerException

        # A missing prerequisite is not a transient fault: the identical run will fail
        # the same way until setup changes, so it gets its own code and is deliberately
        # absent from the repositories' retryable set. Checked before the general
        # AnkiMinerException branch, which would otherwise swallow it into engine_error
        # and offer the user a Retry that can never succeed.
        if isinstance(error, SetupError):
            stale_names = _stale_resource_names(str(error))
            if stale_names is not None:
                # Its own code so Kotlin can say it from the catalogs: the
                # engine's sentence points at desktop Settings paths.
                code = "resources_stale"
                message = stale_names
            else:
                code = "setup_incomplete"
                message = _android_engine_message(str(error)) or "Setup is incomplete"
        elif isinstance(error, AnkiMinerException):
            code = "engine_error"
            message = _android_engine_message(str(error)) or "Mining failed"
        else:
            code = "internal_error"
            message = "Internal mining failure"
    terminal_error: dict[str, object] = {"code": code, "message": message}
    if fault_id is not None:
        terminal_error["faultId"] = fault_id
    return outcome, encode_message(
        "mining.terminal",
        {
            "runId": run_id,
            "outcome": outcome,
            "result": None,
            "error": terminal_error,
        },
    )


def _cleanup_failure_terminal(run_id: str, result: object) -> tuple[str, str]:
    return "failed", encode_message(
        "mining.terminal",
        {
            "runId": run_id,
            "outcome": "failed",
            "result": processing_result_to_json(result),
            "error": {
                "code": "cleanup_failed",
                "message": "Mining finished but resource cleanup failed",
            },
        },
    )


def _emit_terminal(adapters: CallbackAdapters, outcome: str, terminal_message: str) -> None:
    try:
        adapters.notify_terminal(terminal_message, failed=outcome == "failed")
    except Exception:
        # The identical terminal envelope is also the synchronous dispatch
        # result. A UI callback failure must not replace it with bridge.error.
        logger.exception("Failed to deliver mining terminal callback")


def run_video(
    raw_request: str,
    callbacks: object,
    *,
    job_registry: JobRegistry | None = None,
) -> str:
    """Run one local video through the unchanged desktop ``process_episode``."""

    request = _parse_request(raw_request)
    files_dir = _ensure_runtime_ready(request.settings)
    from .anki_adapter import AnkiOperationCancelled

    owner = job_registry or registry()
    handle = owner.begin()
    # Only process_episode materializes line expansions and clip overrides;
    # the reading lane keeps both defaults off and rejects those selections
    # at the gate.
    adapters = CallbackAdapters(callbacks, owner, handle, supports_line_expansion=True, supports_clip_override=True)
    try:
        adapters.register_job()
        try:
            # Registration makes the run ID visible to the control dispatcher.
            # Honor a cancellation raced through that handoff before config
            # mapping scans disk or processor composition opens resources.
            if adapters.cancel_event.is_set():
                raise AnkiOperationCancelled("runVideo", "Mining was cancelled", False)
            config = _map_config(request, files_dir)
            adapters.known_words_target = _known_words_target(config)
            from anki_miner.utils.ffmpeg_resolver import resolve_ffmpeg

            if resolve_ffmpeg(config) == "ffmpeg":
                logger.error(
                    "ffmpeg_fallback_to_path outcome=fail",
                    exc_info=RuntimeError("Bundled ffmpeg resolved to the PATH fallback"),
                )
            if adapters.cancel_event.is_set():
                raise AnkiOperationCancelled("runVideo", "Mining was cancelled", False)
            result = _process_episode(request, config, adapters)
            outcome, terminal = _result_terminal(handle.run_id, result)
        except _PostProcessCleanupError as error:
            outcome, terminal = _cleanup_failure_terminal(handle.run_id, error.result)
        except AnkiOperationCancelled as error:
            outcome, terminal = _exception_terminal(handle.run_id, error, cancelled=True, log=logger)
        except Exception as error:
            outcome, terminal = _exception_terminal(handle.run_id, error, cancelled=False, log=logger)
    finally:
        owner.finish(handle.run_id)

    _emit_terminal(adapters, outcome, terminal)
    return terminal
