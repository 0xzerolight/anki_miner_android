"""On-demand offline dictionary lookup for the curation screen.

The mining run owns a ``DefinitionService`` inside its ``EpisodeProcessor``,
but it belongs to the parked run thread and its lifecycle is not concurrent-
safe: nothing locks ``ensure_loaded``/``close``.  A preview therefore builds
its OWN short-lived chain, uses it, and closes it — the same shape
``resources.lookup_dictionary`` already uses for the Settings lookup.

Only the run's own enabled chain is used, so the preview shows the
dictionaries that will actually build the card.  The snapshot is registered by
the run and dropped when the run ends; a request naming an unknown run is
rejected rather than silently falling back to on-disk order.

Every provider reads a local index, so a preview never performs network I/O.
"""

from __future__ import annotations

import logging
import re
import threading
from collections.abc import Mapping
from pathlib import Path

from .languages import JAPANESE, config_language, get_profile
from .protocol import BridgeProtocolError, encode_message

logger = logging.getLogger(__name__)

#: Matches the opaque run IDs ``jobs.py`` mints.
_RUN_ID_RE = re.compile(r"^run_[0-9a-f]{32}$")

#: Longest term the UI may ask about. A mined form is a few characters.
MAX_TERM_BYTES = 256

#: Longest part-of-speech tag the UI may send: a UniDic POS1 or a UD tag.
MAX_POS_BYTES = 64

#: Total rendered HTML one preview may return across all providers. The
#: WebView is the display bound; this is the transport bound.
MAX_DEFINITION_HTML_BYTES = 512 * 1024

#: Same probe card_style_block uses: without both tokens the card writer attaches no block either.
_MINER_MARKUP_TOKENS = ("yomitan-glossary", "data-count")

_lock = threading.Lock()
_run_configs: dict[str, object] = {}
_run_video_paths: dict[str, Path] = {}
_run_css_entries: dict[str, list[tuple[str, str, str]]] = {}


def register_run_dictionaries(run_id: str, config: object, *, video_path: Path | None = None) -> None:
    """Publish a run's config so its curation can look words up.

    ``video_path`` is a video or audio run's media file, whose opening/ending
    chapters ``subtitle.cues`` leaves out as the run does. A reading run has none.
    """
    with _lock:
        _run_configs[run_id] = config
        if video_path is not None:
            _run_video_paths[run_id] = video_path


def clear_run_dictionaries(run_id: str) -> None:
    """Drop a run's snapshot. Safe for a run that never registered."""
    with _lock:
        _run_configs.pop(run_id, None)
        _run_video_paths.pop(run_id, None)
        _run_css_entries.pop(run_id, None)


def get_run_config(run_id: str) -> object | None:
    """Return a live run's registered config, or None. Shared with subtitle.cues."""
    with _lock:
        return _run_configs.get(run_id)


def get_run_video_path(run_id: str) -> Path | None:
    """Return a live run's registered media file, or None. Read by subtitle.cues."""
    with _lock:
        return _run_video_paths.get(run_id)


def _fail(code: str, message: str) -> BridgeProtocolError:
    return BridgeProtocolError(code, message)


def _text(value: object, *, name: str, max_bytes: int) -> str:
    if not isinstance(value, str):
        raise _fail("invalid_definition_request", f"{name} must be a string")
    if len(value.encode("utf-8")) > max_bytes:
        raise _fail("invalid_definition_request", f"{name} exceeds {max_bytes} bytes")
    return value


def _build_service(config: object) -> object:
    """Build a fresh provider chain for one request.

    Function-local imports preserve the ANKI_MINER_HOME bootstrap ordering.
    """
    from anki_miner.services.definition_service import DefinitionService
    from anki_miner.services.dictionary.registry import DictionaryRegistry

    registry = DictionaryRegistry(config.dicts_root)
    registry.load()
    providers = registry.build_provider_chain(config)
    # Desktop's _lookup_kwarg: the run language's miss ladder; ja's is the default.
    language = config_language(config)
    lookup = {} if language == JAPANESE else {"lookup": get_profile(language).lookup}
    service = DefinitionService(config, providers=providers, registry=registry, **lookup)
    service.ensure_loaded()
    return service


def _css_entries(run_id: str, config: object) -> list[tuple[str, str, str]]:
    """The run's scoped dictionary CSS, collected as the card writer collects it, once per run."""
    with _lock:
        cached = _run_css_entries.get(run_id)
    if cached is not None:
        return cached
    from anki_miner.services.definition_service import collect_dictionary_css_entries

    entries = collect_dictionary_css_entries(config)
    with _lock:
        _run_css_entries[run_id] = entries
    return entries


def _style_direction(config: object) -> str:
    return get_profile(config_language(config)).content_style.direction


def _with_card_style(html: str, run_id: str, config: object) -> str:
    """The entry with the trailing <style> block its card field carries; the WebView is a browser."""
    if any(token not in html for token in _MINER_MARKUP_TOKENS):
        return html
    from anki_miner.services.dictionary.card_style_block import attach_card_style_block

    return attach_card_style_block(
        html, dict_css_entries=_css_entries(run_id, config), direction=_style_direction(config)
    )


def _close(service: object) -> None:
    closer = getattr(service, "close", None)
    if not callable(closer):
        return
    try:
        closer()
    except Exception as error:  # pragma: no cover - defensive
        logger.warning("Definition provider close failed: %s", error, exc_info=error)


def define_word(payload: Mapping[str, object]) -> str:
    if set(payload) - {"partOfSpeech"} != {"runId", "term", "fallbackTerm"}:
        raise _fail(
            "invalid_definition_request",
            "Expected payload fields: ['fallbackTerm', 'runId', 'term'] and an optional 'partOfSpeech'",
        )
    run_id = payload["runId"]
    if not isinstance(run_id, str) or not _RUN_ID_RE.fullmatch(run_id):
        raise _fail("invalid_definition_request", "runId is not a valid opaque run ID")
    term = _text(payload["term"], name="term", max_bytes=MAX_TERM_BYTES)
    if not term.strip():
        raise _fail("invalid_definition_request", "term must not be blank")
    raw_fallback = payload["fallbackTerm"]
    fallback = None if raw_fallback is None else _text(raw_fallback, name="fallbackTerm", max_bytes=MAX_TERM_BYTES)
    # The focused token's part of speech, as the card path hands get_definitions_batch
    # its pos_context: a profile's sense_rank (he, id) orders a word's senses by it,
    # so without it the pane and the card beside it can lead with different senses.
    raw_pos = payload.get("partOfSpeech")
    pos_kwarg = {} if raw_pos is None else {"pos": _text(raw_pos, name="partOfSpeech", max_bytes=MAX_POS_BYTES)}

    with _lock:
        config = _run_configs.get(run_id)
    if config is None:
        raise _fail("definition_run_unknown", "No active run owns this lookup")

    service = _build_service(config)
    try:
        matched = term
        # ``fallback`` is passed twice over, in two distinct roles. Here it is the
        # Rule A' homograph scope: the card path builds the same lemma context
        # inside the processor, so without it the pane and the card beside it can
        # name different lexemes for a kana front (ゆう, lemma 言う). The caller
        # already sends None when the lemma is blank or equals the mined form,
        # which is exactly when the engine skips the probe and stays pre-A'.
        hits = service.lookup_all_offline(term, fallback, **pos_kwarg)
        # Miss-only. A hit on the mined form always wins: unidic's canonical
        # lemma collapses kanji variants (殺る → 遣る), so a lemma entry painted
        # over a word that has its own would be the wrong homograph.
        if not hits and fallback and fallback != term:
            fallback_hits = service.lookup_all_offline(fallback, **pos_kwarg)
            if fallback_hits:
                matched = fallback
                hits = fallback_hits
    finally:
        _close(service)

    entries: list[dict[str, str]] = []
    total = 0
    for source, html in hits:
        if not isinstance(source, str) or not isinstance(html, str):
            continue
        html = _with_card_style(html, run_id, config)
        total += len(html.encode("utf-8"))
        if total > MAX_DEFINITION_HTML_BYTES:
            raise _fail(
                "definition_result_too_large",
                "The definition preview exceeds the Android display limit",
            )
        entries.append({"source": source, "html": html})

    return encode_message(
        "dictionary.define.result",
        {"runId": run_id, "term": term, "matchedTerm": matched, "entries": entries},
    )
