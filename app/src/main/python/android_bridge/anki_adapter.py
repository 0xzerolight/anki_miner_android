"""AnkiService-shaped adapter backed by synchronous Kotlin callbacks.

The Android side owns ContentProvider access.  Parity-sensitive behavior stays
in Python: desktop note construction, first-field normalization, duplicate
partitioning, content-addressed media names, batching, counters, and cache
updates.  Engine imports are deliberately function-local because bootstrap must
set ``ANKI_MINER_HOME`` before any ``anki_miner`` module is imported.
"""

from __future__ import annotations

import hashlib
import logging
import os
import re
import stat
from collections.abc import Callable, Iterable, Iterator, Mapping, Sequence, Set
from dataclasses import dataclass
from html import escape as html_escape
from html import unescape as html_unescape
from pathlib import Path
from typing import Any, NoReturn
from uuid import uuid4

from .anki_limits import ANKI_LIMITS_V1
from .callbacks import AndroidAnkiCallbacks, AnkiCallbackError
from .config_map import _REQUIRED_ANKI_FIELD_KEYS, refuses_target_name_code_point, validate_anki_request_config
from .protocol import (
    BridgeProtocolError,
    encode_message,
    normalize_integral_json_number,
)
from .unicode_contract import (
    has_leading_or_trailing_python_whitespace,
    is_category_c,
    is_category_cf,
    is_nfc,
)

logger = logging.getLogger(__name__)

_JAPANESE_RE = re.compile(r"[\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF\u3400-\u4DBF]")
_TRAILING_COLONS_RE = re.compile(r":+\Z")
# What desktop's ``AnkiService._build_note`` hands ``build_note`` for a ja profile.
# AnkiService derives the five from the profile; ja declares no extra card field,
# is left-to-right and tags no card language, so they behave like the builder's
# defaults except content_lang, which since desktop v3.8.0 also fills a mapped
# Language field ("ja"), not only the rtl wrapper's lang. Spelled out
# rather than derived because resolving a profile imports the parser, which the
# host lane cannot, and because a re-pin that changes ja's derivation must fail
# the parity test instead of writing different notes. A non-ja profile needs its
# own derivation before it can reach this adapter.
_JA_NOTE_BUILDER_KWARGS: Mapping[str, Any] = {
    "extra_optional_keys": frozenset(),
    "extra_raw_html_keys": frozenset(),
    "content_direction": "ltr",
    "content_lang": "ja",
    "card_lang": None,
}


def _note_builder_kwargs(config: Any) -> Mapping[str, Any]:
    """``build_note``'s language kwargs for *config*'s mining language.

    Japanese keeps the spelled-out ``_JA_NOTE_BUILDER_KWARGS`` (no profile
    import, so the host lane can build ja notes). Any other language derives
    them exactly as desktop's ``AnkiService.__init__`` does from its profile.
    """

    from .languages import JAPANESE, config_language, get_profile

    language = config_language(config)
    if language == JAPANESE:
        return _JA_NOTE_BUILDER_KWARGS
    from anki_miner.services.anki_note_builder import _RAW_HTML_FIELD_KEYS, OPTIONAL_FIELD_KEYS

    profile = get_profile(language)
    declared = frozenset(spec.key for spec in profile.extra_card_fields)
    return {
        "extra_optional_keys": declared - OPTIONAL_FIELD_KEYS,
        "extra_raw_html_keys": frozenset(spec.key for spec in profile.extra_card_fields if spec.raw_html)
        - frozenset(_RAW_HTML_FIELD_KEYS),
        "content_direction": profile.content_style.direction,
        "content_lang": profile.code,
        "card_lang": profile.content_style.card_lang,
    }


_NAME_LIMITS = ANKI_LIMITS_V1["names"]
_SCAN_LIMITS = ANKI_LIMITS_V1["scanFirstFields"]
_MEDIA_LIMITS = ANKI_LIMITS_V1["storeMedia"]
_NOTE_LIMITS = ANKI_LIMITS_V1["createNotes"]
_CREATE_CALL_LIMITS = ANKI_LIMITS_V1["createCall"]

_MAX_DECK_NAME_UTF8_BYTES = _NAME_LIMITS["deck"]["maxUtf8Bytes"]
_MAX_MODEL_NAME_UTF8_BYTES = _NAME_LIMITS["model"]["maxUtf8Bytes"]
_MAX_FIELD_NAME_UTF8_BYTES = _NAME_LIMITS["field"]["maxUtf8Bytes"]
_MAX_TARGET_FIELDS = _NAME_LIMITS["targetFields"]["maxItems"]
_MAX_TARGET_FIELDS_UTF8_BYTES = _NAME_LIMITS["targetFields"]["maxTotalUtf8Bytes"]
_MAX_EXCLUDED_DECKS = _NAME_LIMITS["excludedDecks"]["maxItems"]
_MAX_EXCLUDED_DECKS_UTF8_BYTES = _NAME_LIMITS["excludedDecks"]["maxTotalUtf8Bytes"]

_BATCH_SIZE = _NOTE_LIMITS["maxNotes"]
_MEDIA_BATCH_SIZE = _MEDIA_LIMITS["maxAssets"]
_MAX_DUPLICATE_KEY_CHARS = _SCAN_LIMITS["duplicateKeyMaxCodePoints"]
_MAX_DUPLICATE_FIRST_FIELD_CHARS = _SCAN_LIMITS["duplicateFirstFieldMaxCodePoints"]
_MAX_DUPLICATE_HITS_PER_CANDIDATE = _SCAN_LIMITS["duplicateHitsPerCandidateMaxItems"]
_MAX_DUPLICATE_TOTAL_HITS = _SCAN_LIMITS["duplicateHitsTotalMaxItems"]
_MAX_RAW_FIRST_FIELD_UTF8_BYTES = _SCAN_LIMITS["firstFieldMaxUtf8Bytes"]
_MAX_DUPLICATE_HITS_UTF8_BYTES = _SCAN_LIMITS["duplicateHitsTotalMaxUtf8Bytes"]
_KNOWN_VOCABULARY_PAGE_ITEMS = _SCAN_LIMITS["knownPageMaxItems"]
_KNOWN_VOCABULARY_PAGE_UTF8_BYTES = _SCAN_LIMITS["knownPageMaxUtf8Bytes"]
_MAX_KNOWN_CURSOR_UTF8_BYTES = _SCAN_LIMITS["knownCursorMaxUtf8Bytes"]
_MAX_NOTE_TYPES = _SCAN_LIMITS["noteTypesMaxItems"]
_MAX_NOTE_TYPES_UTF8_BYTES = _SCAN_LIMITS["noteTypesMaxUtf8Bytes"]
_MAX_NOTE_FIELDS = _NOTE_LIMITS["maxFieldsPerNote"]
_MAX_CARDS_PER_NOTE = _NOTE_LIMITS["maxCardsPerNote"]
_MAX_FIELD_VALUE_UTF8_BYTES = _NOTE_LIMITS["fieldValueMaxUtf8Bytes"]
_MAX_NOTE_TAGS = _NOTE_LIMITS["maxTagsPerNote"]
_MAX_TAG_UTF8_BYTES = _NOTE_LIMITS["tagMaxUtf8Bytes"]
_MAX_NOTE_TAGS_UTF8_BYTES = _NOTE_LIMITS["tagsPerNoteMaxUtf8Bytes"]
_MAX_NOTE_CONTENT_UTF8_BYTES = _NOTE_LIMITS["noteContentMaxUtf8Bytes"]
_MAX_CREATE_CONTENT_UTF8_BYTES = _NOTE_LIMITS["callbackContentMaxUtf8Bytes"]
_MAX_MEDIA_BINDINGS_PER_NOTE = _NOTE_LIMITS["maxMediaBindingsPerNote"]
_MAX_MEDIA_BINDINGS_TOTAL = _NOTE_LIMITS["maxMediaBindingsTotal"]
_MAX_CREATE_ENVELOPE_UTF8_BYTES = _NOTE_LIMITS["requestEnvelopeMaxUtf8Bytes"]
# One engine create call is preflighted after the pipeline's cached target
# verification and before progress, hashing, or a create-phase provider
# callback. These ceilings keep the retained Python
# note graph in the low tens of MiB on a phone while still allowing twenty
# maximum-size provider note batches. Media is streamed, but bounding its
# complete workload prevents a single curation confirmation from scheduling
# unbounded file I/O and private-snapshot storage. These constants are the
# source for the planned generated cross-language limits manifest.
_MAX_CREATE_CALL_SOURCE_ITEMS = _CREATE_CALL_LIMITS["maxSourceItems"]
_MAX_CREATE_CALL_SOURCE_UTF8_BYTES = _CREATE_CALL_LIMITS["sourceMaxUtf8Bytes"]
_MAX_CREATE_CALL_NOTE_UTF8_BYTES = _CREATE_CALL_LIMITS["builtNotesMaxUtf8Bytes"]
_MAX_CREATE_CALL_MEDIA_REFS = _CREATE_CALL_LIMITS["maxMediaReferences"]
_MAX_CREATE_CALL_MEDIA_BYTES = _CREATE_CALL_LIMITS["mediaWorkMaxBytes"]
_MAX_MEDIA_ASSET_BYTES = _MEDIA_LIMITS["maxAssetBytes"]
_MAX_MEDIA_CALLBACK_BYTES = _MEDIA_LIMITS["maxTotalBytes"]
_MAX_MEDIA_FILENAME_UTF8_BYTES = _MEDIA_LIMITS["filenameMaxUtf8Bytes"]
_MAX_MEDIA_SOURCE_PATH_UTF8_BYTES = _MEDIA_LIMITS["sourcePathMaxUtf8Bytes"]
# Compatibility alias for callers/tests which imported the original card-only
# constant. The limit now applies identically to card and dictionary assets.
_MAX_CARD_MEDIA_BYTES = _MAX_MEDIA_ASSET_BYTES
_MEDIA_HASH_CHUNK_BYTES = 128 * 1024


@dataclass(frozen=True)
class _NoteType:
    """One note type of the collection, as the known-vocabulary scan names it."""

    name: str
    field_names: tuple[str, ...]


class _JaScriptGate:
    """ja's ``ScriptSupport.contains_target_script``, the one script method the resolver calls.

    Desktop's AnkiService hands ``ExpressionFieldResolver`` the profile's script
    and sentence rules. Spelled out for ja for the reason ``_JA_NOTE_BUILDER_KWARGS``
    is: resolving a profile imports the parser, which the host lane cannot. A
    runtime-lane test pins both against a real AnkiService.
    """

    @staticmethod
    def contains_target_script(text: str) -> bool:
        return _JAPANESE_RE.search(text) is not None


def _ja_expression_field_resolver(mapped: Mapping[str, str] | None = None) -> Any:
    """A fresh vendored ``ExpressionFieldResolver`` with ja's script and sentence rules."""

    from anki_miner.languages.profile import SentenceRules
    from anki_miner.services.expression_field import ExpressionFieldResolver
    from anki_miner.services.reading import sentence_splitter

    return ExpressionFieldResolver(
        script=_JaScriptGate(),
        sentence_rules=SentenceRules(
            terminators=sentence_splitter._HARD_TERMINATORS,
            ellipses=sentence_splitter._ELLIPSIS,
            openers=sentence_splitter._OPENERS,
            closers=sentence_splitter._CLOSERS,
        ),
        mapped=mapped,
    )


def _expression_field_resolver(config: Any) -> Any:
    """A fresh vendored ``ExpressionFieldResolver`` for *config*'s mining language.

    Desktop's AnkiService builds it from the profile's script and sentence rules,
    and maps the note type cards go into to its word field: a word mapped to a
    later field is read there, unsampled. Japanese keeps the spelled-out
    ``_ja_expression_field_resolver`` (no profile import, so the host lane can
    scan); any other language takes its profile's.
    """

    from .languages import JAPANESE, config_language, get_profile

    mapped = {config.anki_note_type: config.anki_fields["word"]}
    language = config_language(config)
    if language == JAPANESE:
        return _ja_expression_field_resolver(mapped)
    from anki_miner.services.expression_field import ExpressionFieldResolver

    profile = get_profile(language)
    return ExpressionFieldResolver(script=profile.script, sentence_rules=profile.sentence_rules, mapped=mapped)


def _expression_field_ordinals(note_types: Mapping[int, _NoteType], config: Any) -> dict[int, tuple[int, ...]]:
    """Per note type, the fields the resolver can read (desktop ``expression_field.scan_field_names``).

    The first field, the word's mapped field on the note type cards go into, and
    each later word-named field: ``choose_expression_field`` reads only those, so
    asking Kotlin for exactly those reaches the decision desktop takes from whole
    notesInfo rows while the scan stays close to its first-field size. A note
    type with no such later field is left out: Kotlin returns its first field
    alone, which is all the resolver reads.
    """

    from anki_miner.services.expression_field import scan_field_names

    ordinals: dict[int, tuple[int, ...]] = {}
    for model_id, note_type in sorted(note_types.items()):
        mapped = config.anki_fields["word"] if note_type.name == config.anki_note_type else ""
        names = set(scan_field_names(note_type.field_names, mapped)[1:])
        later = tuple(index for index, name in enumerate(note_type.field_names) if index and name in names)
        if later:
            ordinals[model_id] = (0, *later)
    return ordinals


class _ScannedFields(dict[str, dict[str, object]]):
    """One note's fields as the resolver takes them, carrying the note's reviewed mark.

    ``ExpressionFieldResolver`` buffers a note type's rows until it has chosen a field and hands
    back the same mapping objects, so the mark travels with the row through ``feed``/``flush``.
    """

    __slots__ = ("reviewed",)

    def __init__(self, fields: dict[str, dict[str, object]], *, reviewed: bool) -> None:
        super().__init__(fields)
        self.reviewed = reviewed


def _resolver_row(
    note_type: _NoteType | None,
    ordinals: Sequence[int],
    values: Sequence[str],
    *,
    reviewed: bool = False,
) -> tuple[str | None, _ScannedFields]:
    """One note as the resolver's ``feed`` takes a notesInfo row: note type name, then fields.

    A note type missing from the table (created after it was read, or outside its
    budgets) has no name and resolves to its first field, Anki's convention.
    """

    if note_type is None:
        return None, _ScannedFields({"": {"value": values[0]}}, reviewed=reviewed)
    return note_type.name, _ScannedFields(
        {
            note_type.field_names[ordinal]: {"value": value, "order": ordinal}
            for ordinal, value in zip(ordinals, values, strict=True)
        },
        reviewed=reviewed,
    )


_SETUP_ERROR_CODES = {
    "api_disabled",
    "permission_required",
    "note_type_not_found",
    "field_missing",
    "field_mapping_invalid",
    "target_invalid",
}
_PROTOCOL_ERROR_CODES = {"invalid_request", "unsupported_operation"}
_CONNECTION_ERROR_CODES = {
    "provider_unavailable",
    "query_failed",
    "write_failed",
    "timeout",
    "cancelled",
    "media_store_failed",
    "post_commit_uncertain",
    "internal_error",
}
_ALL_ERROR_CODES = _SETUP_ERROR_CODES | _PROTOCOL_ERROR_CODES | _CONNECTION_ERROR_CODES
_RECOVERABLE_MEDIA_ERROR_CODES = frozenset({"media_store_failed"})
# A note whose own preflight raises one of these breaks a v1 size ceiling and
# is skipped (AU-028); every other create error still fails the whole call.
_SIZE_LIMIT_ERROR_CODES = frozenset({"note_too_large", "note_batch_too_large", "create_call_too_large"})
_FORBIDDEN_FILENAME_CHARACTERS = frozenset('/\\<>[]:"')
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_ASSET_ID_RE = re.compile(r"^asset_[0-9a-f]{32}$")
_BASELINE_TOKEN_RE = re.compile(r"^baseline_[0-9a-f]{32}$")
_PLACEHOLDER_REQUEST_ID = "anki_" + "0" * 32
_PLACEHOLDER_BASELINE_TOKEN = "baseline_" + "0" * 32


class AnkiOperationCancelled(BaseException):
    """A provider cancellation which must escape ``process_episode`` intact.

    The desktop engine represents user cancellation as a result rather than an
    exception and therefore has no reusable cancellation exception. This
    bridge-only ``BaseException`` deliberately bypasses the engine's broad
    ``except Exception`` failure conversion. The mining entrypoint translates
    it to the job-cancelled terminal state.
    """

    code = "cancelled"

    def __init__(self, operation: str, message: str, retryable: bool) -> None:
        super().__init__(message)
        self.operation = operation
        self.message = message
        self.retryable = retryable

    def __str__(self) -> str:
        return self.message


@dataclass(frozen=True)
class _MediaAsset:
    asset_id: str
    source_path: str
    # AnkiDroid's addMediaFromUri contract explicitly requires this prefix to
    # omit the file extension. The provider appends a random suffix and the
    # MIME-derived extension.
    preferred_name: str
    # Full filename we would use with a direct-name media API. Kept internal so
    # response validation can support both the ContentProvider and a fallback.
    requested_name: str
    # Filename currently referenced by CardPayload/marked dictionary HTML.
    original_name: str
    purpose: str
    media_kind: str
    expected_size_bytes: int
    expected_sha256: str

    def to_wire(self) -> dict[str, str]:
        return {
            "assetId": self.asset_id,
            "sourcePath": self.source_path,
            "preferredName": self.preferred_name,
            "requestedFilename": self.requested_name,
            "purpose": self.purpose,
            "mediaKind": self.media_kind,
            "expectedSizeBytes": self.expected_size_bytes,
            "expectedSha256": self.expected_sha256,
        }


@dataclass(frozen=True)
class _CardMediaRef:
    media: Any
    filename_attr: str
    source_path: Path


@dataclass(frozen=True)
class _DuplicateProbeResult:
    is_duplicate: bool
    occurrence: int


def _payload_mined_form(payload: Any) -> str:
    """The card payload's ``mined_form``: the engine keys known words and its not-mined report on it."""

    return getattr(getattr(payload, "word", None), "mined_form", "") or ""


@dataclass(frozen=True)
class _PendingNote:
    payload: Any
    note: dict[str, Any]
    key: str
    first_field: str
    content_utf8_bytes: int
    source_index: int
    # The word field, stripped like ``key``; ``key`` itself when the word is the first field. The
    # word's duplicate identity: ``key`` and ``first_field`` stay the wire's, which Kotlin keys on.
    word_key: str = ""
    media_bindings: tuple[tuple[str, str], ...] = ()
    # Preflight can carry an exact worst-case wire representation while the
    # logical identity above remains the one produced by the unmutated card.
    # Provider filename rewrites need their longest valid representation for
    # envelope sizing. Their equality relation is modeled independently below.
    wire_key: str | None = None
    wire_first_field: str | None = None
    # Preflight may need to model equality after a successful dictionary-media
    # rewrite. This is deliberately separate from the runtime candidate above:
    # provider duplicate semantics remain (normalized key, exact first field).
    preflight_block_identity: tuple[str, tuple[tuple[str, str], ...]] | None = None


@dataclass(frozen=True)
class _CreatePreflightPlan:
    """Filesystem snapshot needed to preserve preflight rewrite assumptions."""

    dictionary_media_paths: dict[str, Path]
    dictionary_media_sources: tuple[str, ...]
    pending_media_name_reservations: dict[str, tuple[str, str]]
    pending_notes: tuple[_PendingNote, ...]
    # Notes whose front an earlier note of this call already carries.
    skipped_outgoing_notes: tuple[_PendingNote, ...]
    # The call budgets this plan used, read when a call is split. Built-note
    # bytes are the larger of the as-built and the worst-case-after-storage
    # totals.
    source_utf8_bytes: int
    note_utf8_bytes: int
    media_bytes: int
    media_refs: int


@dataclass(frozen=True)
class _CreateSubCall:
    """One sequential slice of a create call, preflighted before its own writes."""

    payloads: tuple[Any, ...]
    # Each payload's position in the whole call, for progress.
    source_indices: tuple[int, ...]
    # The unsplit call's preflight, already computed while deciding not to split.
    plan: _CreatePreflightPlan | None = None


@dataclass
class _MediaWorkBudget:
    """Actual bytes read while preparing all media for one create call."""

    consumed_bytes: int = 0

    def consume(self, byte_count: int) -> None:
        self.consumed_bytes += byte_count
        if self.consumed_bytes > _MAX_CREATE_CALL_MEDIA_BYTES:
            _protocol_error(
                "create_call_too_large",
                "The create call exceeds its runtime media-work limit",
            )


@dataclass(frozen=True)
class _PreparedCardMedia:
    assets: tuple[_MediaAsset, ...]
    originals_by_id: dict[str, str]
    refs: dict[str, list[_CardMediaRef]]


@dataclass(frozen=True)
class _PreparedDictionaryMedia:
    assets: tuple[_MediaAsset, ...]
    sources_by_id: dict[str, str]
    confirmed_missing_sources: frozenset[str]
    unavailable_sources: frozenset[str]


@dataclass(frozen=True)
class _MediaDigest:
    size: int
    sha1_prefix: str
    sha256: str


@dataclass(frozen=True)
class _StoreAssetsOutcome:
    stored: dict[str, str]
    error: AnkiCallbackError | None = None


@dataclass(frozen=True)
class _MediaAcknowledgement:
    asset_id: str
    actual_filename: str
    purpose: str
    media_kind: str


@dataclass(frozen=True)
class _StoredCardMedia:
    filenames: frozenset[str]
    bindings_by_media_identity: dict[int, tuple[_MediaAcknowledgement, ...]]


@dataclass(frozen=True)
class _StoredDictionaryMedia:
    payloads: tuple[Any, ...]
    failed_sources: frozenset[str]


def _protocol_error(code: str, message: str) -> NoReturn:
    raise BridgeProtocolError(code, message)


def _strict_utf8_bytes(value: str, *, context: str, code: str) -> bytes:
    """Encode one caller-owned string without leaking Python codec failures."""

    try:
        return value.encode("utf-8")
    except UnicodeEncodeError as exc:
        raise BridgeProtocolError(code, f"{context} contains an invalid Unicode scalar") from exc


def _fit_tag(tag: str) -> str:
    """*tag* cut at a character boundary to the tag byte limit, without a dangling ``:``.

    A cut on the ``::`` separator would leave an empty hierarchy component,
    which ``render_card_tags`` never emits either. A regex rather than
    ``str.rstrip``: this module calls no strip method (test_config_map).
    """

    encoded = _strict_utf8_bytes(tag, context="Anki tag", code="invalid_note")
    if len(encoded) <= _MAX_TAG_UTF8_BYTES:
        return tag
    return _TRAILING_COLONS_RE.sub("", encoded[:_MAX_TAG_UTF8_BYTES].decode("utf-8", "ignore"))


def _expect_exact_keys(value: object, required: set[str], *, context: str) -> dict[str, Any]:
    if not isinstance(value, dict) or set(value) != required:
        _protocol_error("invalid_anki_response", f"{context} has missing or unknown fields")
    return value


def _expect_string(value: object, *, context: str, nonempty: bool = False) -> str:
    if not isinstance(value, str) or (nonempty and not value):
        _protocol_error("invalid_anki_response", f"{context} must be a string")
    return value


def _expect_string_list(value: object, *, context: str, unique: bool = False, nonempty: bool = False) -> list[str]:
    if not isinstance(value, list):
        _protocol_error("invalid_anki_response", f"{context} must be an array")
    result = [
        _expect_string(item, context=f"{context}[{index}]", nonempty=nonempty) for index, item in enumerate(value)
    ]
    if unique and len(set(result)) != len(result):
        _protocol_error("invalid_anki_response", f"{context} must be unique")
    return result


def _expect_bounded_utf8(
    value: object,
    *,
    context: str,
    max_bytes: int,
    code: str,
    nonempty: bool = True,
) -> str:
    if not isinstance(value, str) or (nonempty and not value):
        _protocol_error(code, f"{context} must be a string")
    encoded = _strict_utf8_bytes(value, context=context, code=code)
    if len(encoded) > max_bytes:
        _protocol_error(code, f"{context} exceeds its UTF-8 byte limit")
    return value


def _expect_media_source_path(
    value: object,
    *,
    context: str,
    code: str,
) -> str:
    """Validate the POSIX path contract before any ``Path`` operation."""

    source_path = _expect_bounded_utf8(
        value,
        context=context,
        max_bytes=_MAX_MEDIA_SOURCE_PATH_UTF8_BYTES,
        code=code,
    )
    if "\0" in source_path or not Path(source_path).is_absolute():
        _protocol_error(code, f"{context} must be an absolute NUL-free path")
    return source_path


def _expect_bounded_canonical_name(
    value: object,
    *,
    context: str,
    max_bytes: int,
    code: str,
    target_name: bool = False,
) -> str:
    """``target_name``: a deck or note-type name, which may carry ZWNJ and ZWJ (AU-020)."""

    name = _expect_bounded_utf8(
        value,
        context=context,
        max_bytes=max_bytes,
        code=code,
    )
    refuses = refuses_target_name_code_point if target_name else is_category_c
    if (
        has_leading_or_trailing_python_whitespace(name)
        or not is_nfc(name)
        or any(refuses(ord(character)) for character in name)
    ):
        _protocol_error(code, f"{context} is not canonical")
    return name


def _expect_bounded_string_list(
    value: object,
    *,
    context: str,
    max_items: int,
    max_item_bytes: int,
    max_total_bytes: int,
    code: str,
    unique: bool = True,
    target_names: bool = False,
) -> list[str]:
    if not isinstance(value, list) or len(value) > max_items:
        _protocol_error(code, f"{context} exceeds its item limit")
    result: list[str] = []
    total_bytes = 0
    for index, item in enumerate(value):
        bounded = _expect_bounded_canonical_name(
            item,
            context=f"{context}[{index}]",
            max_bytes=max_item_bytes,
            code=code,
            target_name=target_names,
        )
        total_bytes += len(
            _strict_utf8_bytes(
                bounded,
                context=f"{context}[{index}]",
                code=code,
            )
        )
        if total_bytes > max_total_bytes:
            _protocol_error(code, f"{context} exceeds its total UTF-8 byte limit")
        result.append(bounded)
    if unique and len(set(result)) != len(result):
        _protocol_error(code, f"{context} must be unique")
    return result


def _expect_positive_int(value: object, *, context: str) -> int:
    converted = normalize_integral_json_number(value)
    if converted is None or converted <= 0:
        _protocol_error("invalid_anki_response", f"{context} must be a positive integer")
    return converted


def _expect_media_basename(value: object, *, context: str, code: str = "invalid_anki_response") -> str:
    if not isinstance(value, str) or not value:
        _protocol_error(code, f"{context} must be a non-empty string")
    filename = value
    if (
        len(_strict_utf8_bytes(filename, context=context, code=code)) > _MAX_MEDIA_FILENAME_UTF8_BYTES
        or filename in {".", ".."}
        or "/" in filename
        or "\\" in filename
        or any(is_category_c(ord(character)) for character in filename)
        or Path(filename).name != filename
    ):
        _protocol_error(code, f"{context} is not a media basename")
    return filename


def _expect_filename(value: object, *, context: str, code: str = "invalid_anki_response") -> str:
    filename = _expect_media_basename(value, context=context, code=code)
    if (
        has_leading_or_trailing_python_whitespace(filename)
        or not is_nfc(filename)
        or any(character in _FORBIDDEN_FILENAME_CHARACTERS for character in filename)
    ):
        _protocol_error(code, f"{context} is not a safe provider filename")
    return filename


def _without_format_characters(value: str) -> str:
    """Drop Unicode format characters (Cf) by the pinned table, as the engine's strip_format_chars does."""

    return "".join(character for character in value if not is_category_cf(ord(character)))


def _expect_card_media_filename(value: object, *, context: str, code: str) -> str:
    """Accept the engine's own card-media name, which may carry Unicode format characters.

    The engine names clips after the mined form (``{mined_form}_{ms}_{seq}.mp3``) and a Persian
    form keeps its ZWNJ. That logical name never crosses to Kotlin: the stored name drops the
    format characters (``_content_addressed_name_from_digest``) and the note references the name
    AnkiDroid returns. Without its format characters the name must still be a safe provider
    filename, so controls, surrogates, private use and unassigned code points stay refused.
    """

    if not isinstance(value, str) or not value:
        _protocol_error(code, f"{context} must be a non-empty string")
    _expect_filename(_without_format_characters(value), context=context, code=code)
    return value


def _starts_with_ascii_case_insensitive(value: str, prefix: str) -> bool:
    """Compare an ASCII protocol prefix without host Unicode case tables."""

    if len(value) < len(prefix):
        return False
    for character, expected in zip(value[: len(prefix)], prefix, strict=True):
        code_point = ord(character)
        if ord("A") <= code_point <= ord("Z"):
            code_point += ord("a") - ord("A")
        if code_point != ord(expected):
            return False
    return True


def _expect_actual_media_basename(value: object, *, context: str) -> str:
    filename = _expect_media_basename(value, context=context)
    if _starts_with_ascii_case_insensitive(filename, "[sound:") or _starts_with_ascii_case_insensitive(
        filename, "<img"
    ):
        _protocol_error("invalid_anki_response", f"{context} must be a raw media basename")
    return filename


def _validate_provider_filename(
    actual: str,
    preferred: str,
    *,
    requested: str,
    purpose: str,
    context: str,
) -> None:
    """Constrain AnkiDroid's returned name to its documented insertion shape.

    The v2.24 API requires an extensionless ``preferredName``. Its provider
    creates ``preferredName + '_' + random + MIME-extension`` before calling
    ``media.addFile``. A direct-name fallback may instead return the full
    requested filename unchanged. Kotlin must unwrap the provider URI/
    ``[sound:]``/``<img>`` response before returning this raw basename.
    """

    if actual == requested:
        if purpose == "dictionary":
            _expect_media_basename(actual, context=context)
        else:
            _expect_filename(actual, context=context)
        return
    _expect_filename(actual, context=context)
    actual_path = Path(actual)
    if not actual_path.suffix:
        _protocol_error("unexpected_media_name", f"{context} must include a provider extension")
    if not actual_path.stem.startswith(f"{preferred}_"):
        _protocol_error(
            "unexpected_media_name",
            f"{context} is unrelated to the requested media name",
        )


def _provider_preferred_name(filename: str) -> str:
    """Return the extensionless prefix required by ``addMediaFromUri``."""

    path = Path(filename)
    preferred = (path.stem if path.suffix else filename).replace(" ", "_")
    # CardContentProvider appends ``_`` and passes the result to Java's
    # createTempFile, whose prefix must be at least three characters.
    return preferred if len(preferred) >= 2 else f"{preferred}_"


def _dictionary_provider_preferred_name(
    logical_filename: str,
    *,
    context: str = "dictionary media filename",
    code: str = "invalid_note",
) -> str:
    """Return a safe deterministic prefix for an arbitrary Yomitan basename."""

    digest = hashlib.sha256(_strict_utf8_bytes(logical_filename, context=context, code=code)).hexdigest()
    return f"anki_miner_dict_{digest}"


def _provider_rename_candidate_stem(filename: str) -> str | None:
    try:
        _expect_filename(
            filename,
            context="reserved dictionary media filename",
            code="invalid_note",
        )
    except BridgeProtocolError:
        return None
    path = Path(filename)
    return path.stem if path.suffix else None


def _is_possible_provider_rename(filename: str, preferred: str) -> bool:
    """Whether ``filename`` is inside one provider prefix's accepted namespace."""

    stem = _provider_rename_candidate_stem(filename)
    return stem is not None and stem.startswith(f"{preferred}_")


def _content_addressed_name_from_digest(filename: str, sha1_prefix: str) -> str:
    """Match the desktop ``{stem}_{sha1[:12]}{suffix}`` media name, minus format characters.

    Desktop keeps a Persian ZWNJ in the stored name. The provider contract on both sides of the
    bridge refuses every category-C code point in a stored name, so Android stores it without
    the format characters; only the name differs, the content address does not.
    """

    path = Path(_without_format_characters(filename))
    return f"{path.stem}_{sha1_prefix}{path.suffix}"


def _chunk_media_assets(assets: Sequence[_MediaAsset]) -> list[list[_MediaAsset]]:
    """Split assets by the exact provider callback count and byte ceilings."""

    chunks: list[list[_MediaAsset]] = []
    chunk: list[_MediaAsset] = []
    chunk_bytes = 0
    for asset in assets:
        if not 0 <= asset.expected_size_bytes <= _MAX_MEDIA_ASSET_BYTES:
            _protocol_error(
                "media_too_large",
                f"Media exceeds the {_MAX_MEDIA_ASSET_BYTES}-byte limit",
            )
        if chunk and (
            len(chunk) >= _MEDIA_BATCH_SIZE or chunk_bytes + asset.expected_size_bytes > _MAX_MEDIA_CALLBACK_BYTES
        ):
            chunks.append(chunk)
            chunk = []
            chunk_bytes = 0
        chunk.append(asset)
        chunk_bytes += asset.expected_size_bytes
    if chunk:
        chunks.append(chunk)
    return chunks


def _expect_error_detail(value: object, *, operation: str) -> AnkiCallbackError:
    detail = _expect_exact_keys(value, {"code", "message", "retryable"}, context=f"{operation} error")
    code = _expect_string(detail["code"], context=f"{operation} error code")
    if code not in _ALL_ERROR_CODES:
        _protocol_error("invalid_anki_response", f"Unknown Anki error code: {code}")
    message = _expect_string(detail["message"], context=f"{operation} error message", nonempty=True)
    retryable = detail["retryable"]
    if not isinstance(retryable, bool):
        _protocol_error("invalid_anki_response", f"{operation} retryable must be boolean")
    if code == "cancelled" and retryable:
        _protocol_error("invalid_anki_response", f"{operation} cancellation cannot be retryable")
    return AnkiCallbackError(operation, code, message, retryable)


def _raise_callback_error(error: AnkiCallbackError) -> NoReturn:
    if error.code not in _ALL_ERROR_CODES:
        raise BridgeProtocolError("invalid_anki_response", f"Unknown Anki error code: {error.code}") from error
    if error.code in _PROTOCOL_ERROR_CODES:
        raise BridgeProtocolError(error.code, error.message) from error
    if error.code == "cancelled":
        raise AnkiOperationCancelled(error.operation, error.message, error.retryable) from error

    # Function-local by design: bootstrap.py must set ANKI_MINER_HOME first.
    from anki_miner.exceptions import AnkiConnectionError, SetupError

    if error.code in _SETUP_ERROR_CODES:
        raise SetupError(error.message) from error
    raise AnkiConnectionError(error.message) from error


def _vocabulary_seams(config: Any) -> tuple[Callable[[str], str] | None, Callable[[str], bool]]:
    """The known-vocabulary scan's ``(dedup_fold, is_target_script)`` for *config*'s language.

    Japanese: no fold and ``_JAPANESE_RE``, the codepoint test desktop's
    ``JaScriptSupport.contains_target_script`` is (A.5). Any other language: its
    profile's ``dedup_fold`` and ``script.contains_target_script``, so a Hebrew
    run knows its vocalised Anki fronts and never counts a Japanese note.
    """

    from .languages import JAPANESE, config_language, get_profile

    language = config_language(config)
    if language == JAPANESE:
        return None, lambda text: _JAPANESE_RE.search(text) is not None
    profile = get_profile(language)
    return profile.dedup_fold, profile.script.contains_target_script


class AndroidAnkiAdapter:
    """Duck-typed replacement for the desktop ``AnkiService`` on Android."""

    def __init__(
        self,
        config: Any,
        callbacks: AndroidAnkiCallbacks,
        cancellation_check: Callable[[], bool] | None = None,
        source_prefix: str | None = None,
        request_cancellation: Callable[[], None] | None = None,
    ) -> None:
        # Function-local by design: importing the builder freezes config paths.
        from anki_miner.services.anki_note_builder import REQUIRED_FIELD_KEYS

        if frozenset(REQUIRED_FIELD_KEYS) != _REQUIRED_ANKI_FIELD_KEYS:
            raise BridgeProtocolError(
                "engine_contract_drift",
                "Desktop required Anki field keys changed; update the bridge contract",
            )
        validate_anki_request_config(config)
        self.config = config
        self._callbacks = callbacks
        # Desktop AnkiService's language seams: the note builder's card-field,
        # direction and language kwargs, and the vocabulary scan's comparison
        # key (Anki's strip, then the profile's fold) and script gate.
        self._note_builder_kwargs = _note_builder_kwargs(config)
        self._dedup_fold, self._is_target_script = _vocabulary_seams(config)
        # The M0 seam can run standalone; the mining composition layer supplies
        # JobHandle.cancel_event.is_set once it owns adapter construction.
        self._cancellation_check = cancellation_check or (lambda: False)
        # Sets the job's cancel event. Kotlin cancels its run token before its
        # control dispatch reaches that event, so a callback can answer
        # "cancelled" first, and the engine reads only the event when it
        # classifies the run.
        self._request_cancellation = request_cancellation or (lambda: None)
        # Engine-composed ``"<series> — "`` prefix on the card source field,
        # which a reading run's composition layer hands down: process_reading
        # takes no series override, and the deck already names the series.
        self._source_prefix = source_prefix or None
        self.last_created_note_ids: list[int] = []
        # Read back by ``_phase5`` to decide what to record as known. The engine
        # stopped deriving this from the submitted payloads, so an adapter that
        # leaves it empty silently stops the known-word database recording.
        self.last_created_mined_forms: list[str] = []
        # Positionally aligned lemmas for the same confirmed notes. The engine
        # zips the two to count whitelist entries this run mined; a list that is
        # missing or misaligned counts none.
        self.last_created_lemmas: list[str] = []
        self.last_skipped_duplicates = 0
        self.last_media_store_failures = 0
        # Desktop AnkiService.last_not_created: why each payload of the last
        # create_cards_batch call made no note, by mined_form. "duplicate" (the
        # collection or this call already holds its front), "refused" (Anki or a
        # size limit turned it down) or "uncertain" (its createNotes request
        # escaped unanswered, so Anki may hold it). The engine's not-mined report
        # reads it; a payload in neither it nor last_created_mined_forms was
        # never reached.
        self.last_not_created: dict[str, str] = {}
        # Installed and cleared by the engine around create_cards_batch. Kept
        # separate from the constructor's cancellation check: conflating them
        # would leave the engine's check installed after its finally clears it.
        self._engine_cancelled_check: Callable[[], bool] | None = None
        # Note-write provenance (engine D30). EpisodeProcessor reads this off
        # the service after every run and fails closed to UNCERTAIN when it is
        # not a real AnkiWriteState, so an adapter that never set it would
        # report every clean run as unretryable. Function-local import: the
        # bridge must not touch anki_miner at module import time.
        from anki_miner.models import AnkiWriteState

        self.anki_write_state: Any = AnkiWriteState.NO_NOTE_WRITE
        self._verified_field_names: tuple[str, ...] | None = None
        # The verified target's model ID: the word-field walk reads that note type's rows alone.
        self._verified_model_id: int | None = None
        self._outstanding_baseline_token: str | None = None
        self._existing_vocab_cache: set[str] | None = None
        # Desktop F-01: the same scan narrowed to notes with a reviewed card. It only scores
        # text (i+1, the curator's unknowns); the set above stays the mining exclusion.
        self._reviewed_vocab_cache: set[str] | None = None
        # Set when the marked walk failed: get_reviewed_vocabulary raises it until invalidation.
        self._reviewed_vocab_error: Exception | None = None
        self._dict_media_uploaded: set[str] = set()
        self._dict_media_missing_sources: set[str] = set()
        self._dict_media_actual_names: dict[str, str] = {}
        self._dict_media_bindings: dict[str, _MediaAcknowledgement] = {}
        self._stored_media_name_owners: dict[str, tuple[str, str]] = {}
        self._reserved_media_name_owners: dict[str, tuple[str, str]] = {}
        self._closed = False

    def __enter__(self) -> AndroidAnkiAdapter:
        return self

    def _dedup_key(self, stripped: str) -> str:
        """Desktop ``AnkiService._dedup_key`` after its strip: the language fold, when it has one."""
        return self._dedup_fold(stripped) if stripped and self._dedup_fold is not None else stripped

    def __exit__(self, *_: object) -> None:
        self.close()

    def close(self) -> None:
        """Best-effort, idempotent release of all state scoped to this run.

        The composition layer registers the adapter with its ``ExitStack``.
        Cleanup deliberately cannot replace a successful mining result or the
        primary mining exception. Kotlin's coordinator also releases its run
        registry directly in ``finally`` in case this callback cannot arrive.
        """

        if self._closed:
            return
        self._closed = True
        try:
            payload = self._callbacks.release_run_state()
            result = _expect_exact_keys(
                payload,
                {"runId", "requestId", "state"},
                context="releaseRunState result",
            )
            if not isinstance(result["state"], str) or result["state"] not in {
                "released",
                "deferred",
                "absent",
            }:
                _protocol_error(
                    "invalid_anki_response",
                    "releaseRunState state is invalid",
                )
        except BaseException:
            # This is an unusually intentional BaseException boundary: even a
            # malformed cancellation response during teardown must not mask
            # the already-determined mining result. The coordinator's direct
            # registry release is the authoritative fallback.
            logger.exception("Failed to release Kotlin Anki run state")
        finally:
            self._verified_field_names = None
            self._verified_model_id = None
            self._outstanding_baseline_token = None
            self._existing_vocab_cache = None
            self._reviewed_vocab_cache = None
            self._reviewed_vocab_error = None
            self._dict_media_uploaded.clear()
            self._dict_media_missing_sources.clear()
            self._dict_media_actual_names.clear()
            self._dict_media_bindings.clear()
            self._stored_media_name_owners.clear()
            self._reserved_media_name_owners.clear()

    def _raise_if_cancelled(self, operation: str) -> None:
        engine_cancelled = self._engine_cancelled_check
        if self._cancellation_check() or (engine_cancelled is not None and engine_cancelled()):
            raise AnkiOperationCancelled(
                operation,
                f"Anki {operation} preparation was cancelled",
                False,
            )

    def _accept_terminal_payload(self, payload: Mapping[str, Any]) -> None:
        request_id = _expect_string(
            payload.get("requestId"),
            context="Anki terminal response requestId",
            nonempty=True,
        )
        self._callbacks.accept_terminal_response(request_id)

    def _accept_callback_error(self, error: AnkiCallbackError) -> None:
        if error.code not in _ALL_ERROR_CODES:
            if error.request_id is not None:
                self._callbacks.reject_terminal_response(error.request_id)
            _raise_callback_error(error)
        if error.request_id is not None:
            self._callbacks.accept_terminal_response(error.request_id)

    def _reject_terminal_payload(self, payload: Mapping[str, Any]) -> None:
        request_id = payload.get("requestId")
        if isinstance(request_id, str):
            self._callbacks.reject_terminal_response(request_id)

    def _reject_callback_error(self, error: AnkiCallbackError) -> None:
        if error.request_id is not None:
            self._callbacks.reject_terminal_response(error.request_id)

    def _stream_media_digest(self, source_path: Path, work_budget: _MediaWorkBudget) -> _MediaDigest:
        """Hash one bounded regular media file without retaining its contents."""

        self._raise_if_cancelled("storeMedia")
        _expect_media_source_path(
            str(source_path),
            context="storeMedia sourcePath",
            code="invalid_anki_request",
        )
        path_stat = source_path.stat()
        if not stat.S_ISREG(path_stat.st_mode):
            raise FileNotFoundError(source_path)
        if path_stat.st_size > _MAX_MEDIA_ASSET_BYTES:
            _protocol_error(
                "media_too_large",
                f"Media exceeds the {_MAX_MEDIA_ASSET_BYTES}-byte limit",
            )

        # SHA-1 is the existing desktop filename contract, not a security
        # decision. SHA-256 independently guards same-name collision checks.
        sha1 = hashlib.sha1()  # noqa: S324
        sha256 = hashlib.sha256()
        bytes_read = 0
        self._raise_if_cancelled("storeMedia")
        with source_path.open("rb") as source:
            opened_stat = os.fstat(source.fileno())
            if not stat.S_ISREG(opened_stat.st_mode):
                raise FileNotFoundError(source_path)
            if (
                opened_stat.st_dev,
                opened_stat.st_ino,
                opened_stat.st_size,
                opened_stat.st_mtime_ns,
            ) != (
                path_stat.st_dev,
                path_stat.st_ino,
                path_stat.st_size,
                path_stat.st_mtime_ns,
            ):
                _protocol_error(
                    "media_changed",
                    "Card media changed before it could be hashed",
                )
            if opened_stat.st_size > _MAX_MEDIA_ASSET_BYTES:
                _protocol_error(
                    "media_too_large",
                    f"Media exceeds the {_MAX_MEDIA_ASSET_BYTES}-byte limit",
                )
            while True:
                self._raise_if_cancelled("storeMedia")
                chunk = source.read(_MEDIA_HASH_CHUNK_BYTES)
                if not chunk:
                    break
                bytes_read += len(chunk)
                if bytes_read > _MAX_MEDIA_ASSET_BYTES:
                    _protocol_error(
                        "media_too_large",
                        f"Media exceeds the {_MAX_MEDIA_ASSET_BYTES}-byte limit",
                    )
                work_budget.consume(len(chunk))
                sha1.update(chunk)
                sha256.update(chunk)
            final_stat = os.fstat(source.fileno())
        self._raise_if_cancelled("storeMedia")
        current_path_stat = source_path.stat()
        if (
            bytes_read != opened_stat.st_size
            or final_stat.st_size != opened_stat.st_size
            or final_stat.st_mtime_ns != opened_stat.st_mtime_ns
            or (
                current_path_stat.st_dev,
                current_path_stat.st_ino,
                current_path_stat.st_size,
                current_path_stat.st_mtime_ns,
            )
            != (
                opened_stat.st_dev,
                opened_stat.st_ino,
                opened_stat.st_size,
                opened_stat.st_mtime_ns,
            )
        ):
            _protocol_error(
                "media_changed",
                "Card media changed while it was being hashed",
            )
        return _MediaDigest(
            size=bytes_read,
            sha1_prefix=sha1.hexdigest()[:12],
            sha256=sha256.hexdigest(),
        )

    def verify_card_target(self) -> None:
        """Validate model/fields and create the target deck only after checks."""

        self._raise_if_cancelled("verifyTarget")
        if self._verified_field_names is not None:
            return

        required = {value for value in self.config.anki_fields.values() if value}
        if self.config.card_type:
            marker = self.config.card_type_marker_fields.get(self.config.card_type, "")
            if marker:
                required.add(marker)
        deck_name = _expect_bounded_canonical_name(
            self.config.anki_deck_name,
            context="verifyTarget deckName",
            max_bytes=_MAX_DECK_NAME_UTF8_BYTES,
            code="invalid_anki_request",
            target_name=True,
        )
        model_name = _expect_bounded_canonical_name(
            self.config.anki_note_type,
            context="verifyTarget modelName",
            max_bytes=_MAX_MODEL_NAME_UTF8_BYTES,
            code="invalid_anki_request",
            target_name=True,
        )
        required_fields = _expect_bounded_string_list(
            sorted(required),
            context="verifyTarget requiredFields",
            max_items=_MAX_TARGET_FIELDS,
            max_item_bytes=_MAX_FIELD_NAME_UTF8_BYTES,
            max_total_bytes=_MAX_TARGET_FIELDS_UTF8_BYTES,
            code="invalid_anki_request",
        )
        try:
            payload = self._callbacks.verify_target(
                {
                    "deckName": deck_name,
                    "modelName": model_name,
                    "requiredFields": required_fields,
                }
            )
        except AnkiCallbackError as error:
            self._accept_callback_error(error)
            _raise_callback_error(error)

        try:
            result = _expect_exact_keys(
                payload,
                {
                    "runId",
                    "requestId",
                    "deckId",
                    "modelId",
                    "fieldNames",
                    "deckCreated",
                },
                context="verifyTarget result",
            )
            _expect_positive_int(result["deckId"], context="deckId")
            model_id = _expect_positive_int(result["modelId"], context="modelId")
            fields = _expect_bounded_string_list(
                result["fieldNames"],
                context="fieldNames",
                max_items=_MAX_TARGET_FIELDS,
                max_item_bytes=_MAX_FIELD_NAME_UTF8_BYTES,
                max_total_bytes=_MAX_TARGET_FIELDS_UTF8_BYTES,
                code="invalid_anki_response",
                unique=True,
            )
            if not fields:
                _protocol_error("invalid_anki_response", "fieldNames must not be empty")
            if not isinstance(result["deckCreated"], bool):
                _protocol_error("invalid_anki_response", "deckCreated must be boolean")
            if result["deckCreated"]:
                _protocol_error(
                    "invalid_anki_response",
                    "ContentProvider verifyTarget must report deckCreated=false",
                )

            validate_anki_request_config(
                self.config,
                verified_field_names=fields,
            )
            missing = required - set(fields)
            if missing:
                from anki_miner.exceptions import SetupError

                available = ", ".join(sorted(fields)[:5])
                more = "..." if len(fields) > 5 else ""
                raise SetupError(
                    f"Field(s) {', '.join(sorted(missing))} not found on note type "
                    f"'{self.config.anki_note_type}'. Available: {available}{more}. "
                    "Check Settings → Anki field mapping."
                )
        except Exception:
            self._reject_terminal_payload(payload)
            raise
        self._accept_terminal_payload(payload)
        self._verified_field_names = tuple(fields)
        self._verified_model_id = model_id

    def _known_vocabulary_excluded_decks(self) -> list[str]:
        return _expect_bounded_string_list(
            list(self.config.excluded_decks),
            context="scanFirstFields excludedDecks",
            max_items=_MAX_EXCLUDED_DECKS,
            max_item_bytes=_MAX_DECK_NAME_UTF8_BYTES,
            max_total_bytes=_MAX_EXCLUDED_DECKS_UTF8_BYTES,
            code="invalid_anki_request",
            target_names=True,
        )

    def _scan_note_types(self) -> dict[int, _NoteType]:
        """Every note type's name and ordered field names, keyed by model ID."""

        self._raise_if_cancelled("scanFirstFields")
        payload = self._callbacks.scan_first_fields(
            {
                "scope": {
                    "kind": "noteTypes",
                    "limits": {
                        "maxItems": _MAX_NOTE_TYPES,
                        "maxTotalUtf8Bytes": _MAX_NOTE_TYPES_UTF8_BYTES,
                    },
                }
            }
        )
        result = _expect_exact_keys(payload, {"runId", "requestId", "noteTypes"}, context="note-type result")
        rows = result["noteTypes"]
        if not isinstance(rows, list) or len(rows) > _MAX_NOTE_TYPES:
            _protocol_error("invalid_anki_response", "Note-type result contains too many note types")
        note_types: dict[int, _NoteType] = {}
        total_utf8_bytes = 0
        for index, row in enumerate(rows):
            entry = _expect_exact_keys(row, {"modelId", "name", "fieldNames"}, context=f"note type {index}")
            model_id = _expect_positive_int(entry["modelId"], context=f"note type {index} modelId")
            name = _expect_bounded_canonical_name(
                entry["name"],
                context=f"note type {index} name",
                max_bytes=_MAX_MODEL_NAME_UTF8_BYTES,
                code="invalid_anki_response",
                target_name=True,
            )
            field_names = _expect_bounded_string_list(
                entry["fieldNames"],
                context=f"note type {index} fieldNames",
                max_items=_MAX_TARGET_FIELDS,
                max_item_bytes=_MAX_FIELD_NAME_UTF8_BYTES,
                max_total_bytes=_MAX_TARGET_FIELDS_UTF8_BYTES,
                code="invalid_anki_response",
            )
            if not field_names:
                _protocol_error("invalid_anki_response", f"note type {index} has no fields")
            if model_id in note_types:
                _protocol_error("invalid_anki_response", "Note-type result repeats a modelId")
            total_utf8_bytes += sum(len(text.encode("utf-8")) for text in (name, *field_names))
            if total_utf8_bytes > _MAX_NOTE_TYPES_UTF8_BYTES:
                _protocol_error("invalid_anki_response", "Note-type result exceeds the UTF-8 budget")
            note_types[model_id] = _NoteType(name, tuple(field_names))
        return note_types

    def _scan_known_vocabulary_page(
        self,
        cursor: dict[str, Any] | None,
        excluded_decks: list[str],
        field_ordinals: Mapping[int, tuple[int, ...]],
        mark_reviewed: bool,
        ignore_suspended: bool,
    ) -> tuple[list[tuple[int, list[str], bool]], int, dict[str, Any] | None]:
        self._raise_if_cancelled("scanFirstFields")
        limits = {
            "maxScannedNotes": _KNOWN_VOCABULARY_PAGE_ITEMS,
            "maxItems": _KNOWN_VOCABULARY_PAGE_ITEMS,
            "maxItemUtf8Bytes": _MAX_RAW_FIRST_FIELD_UTF8_BYTES,
            "maxTotalUtf8Bytes": _KNOWN_VOCABULARY_PAGE_UTF8_BYTES,
        }
        scope: dict[str, Any] = {
            "kind": "knownVocabulary",
            "excludedDecks": excluded_decks,
            "fieldOrdinals": [
                {"modelId": model_id, "ordinals": list(ordinals)} for model_id, ordinals in field_ordinals.items()
            ],
            "cursor": cursor,
            "limits": limits,
        }
        if mark_reviewed:
            # Absent when off, so a scan without marks keeps its bytes and request digest.
            scope["markReviewed"] = True
        if ignore_suspended:
            # Desktop's -is:suspended on the vocab query, and so on the reviewed one. Absent when
            # off, like markReviewed.
            scope["ignoreSuspended"] = True
        payload = self._callbacks.scan_first_fields({"scope": scope})
        result = _expect_exact_keys(
            payload,
            {"runId", "requestId", "notes", "scannedNotes", "nextCursor"},
            context="known-vocabulary page result",
        )
        raw_notes = result["notes"]
        if not isinstance(raw_notes, list) or len(raw_notes) > _KNOWN_VOCABULARY_PAGE_ITEMS:
            _protocol_error(
                "invalid_anki_response",
                "Known-vocabulary page contains too many notes",
            )
        notes: list[tuple[int, list[str], bool]] = []
        total_utf8_bytes = 0
        note_keys = {"modelId", "fields", "reviewed"} if mark_reviewed else {"modelId", "fields"}
        for index, raw_note in enumerate(raw_notes):
            note = _expect_exact_keys(raw_note, note_keys, context=f"known-vocabulary note {index}")
            model_id = _expect_positive_int(note["modelId"], context=f"known-vocabulary note {index} modelId")
            values = _expect_string_list(note["fields"], context=f"known-vocabulary note {index} fields")
            reviewed = note.get("reviewed", False)
            if not isinstance(reviewed, bool):
                _protocol_error("invalid_anki_response", f"Known-vocabulary note {index} reviewed must be boolean")
            if len(values) != len(field_ordinals.get(model_id, (0,))):
                _protocol_error(
                    "invalid_anki_response",
                    f"Known-vocabulary note {index} does not match its field projection",
                )
            for value in values:
                raw_bytes = len(
                    _strict_utf8_bytes(
                        value,
                        context=f"Known-vocabulary note {index} field",
                        code="invalid_anki_response",
                    )
                )
                if raw_bytes > _MAX_RAW_FIRST_FIELD_UTF8_BYTES:
                    _protocol_error(
                        "invalid_anki_response",
                        f"Known-vocabulary note {index} field is too large",
                    )
                total_utf8_bytes += raw_bytes
                if total_utf8_bytes > _KNOWN_VOCABULARY_PAGE_UTF8_BYTES:
                    _protocol_error(
                        "invalid_anki_response",
                        "Known-vocabulary page exceeds the UTF-8 budget",
                    )
            notes.append((model_id, values, reviewed))

        scanned_notes = normalize_integral_json_number(result["scannedNotes"])
        if scanned_notes is None or scanned_notes < len(notes) or scanned_notes > _KNOWN_VOCABULARY_PAGE_ITEMS:
            _protocol_error(
                "invalid_anki_response",
                "Known-vocabulary scanned-note count is invalid",
            )

        raw_next_cursor = result["nextCursor"]
        if raw_next_cursor is None:
            next_cursor = None
        else:
            next_cursor = _expect_exact_keys(
                raw_next_cursor,
                {"ordinal", "token"},
                context="known-vocabulary nextCursor",
            )
            token = _expect_string(
                next_cursor["token"],
                context="known-vocabulary cursor token",
                nonempty=True,
            )
            if (
                len(
                    _strict_utf8_bytes(
                        token,
                        context="Known-vocabulary cursor token",
                        code="invalid_anki_response",
                    )
                )
                > _MAX_KNOWN_CURSOR_UTF8_BYTES
            ):
                _protocol_error(
                    "invalid_anki_response",
                    "Known-vocabulary cursor token is too large",
                )
            ordinal = normalize_integral_json_number(next_cursor["ordinal"])
            expected_ordinal = 1 if cursor is None else cursor["ordinal"] + 1
            if ordinal != expected_ordinal or scanned_notes == 0:
                _protocol_error(
                    "invalid_anki_response",
                    "Known-vocabulary cursor did not advance monotonically",
                )
            next_cursor = {"ordinal": ordinal, "token": token}
        return notes, scanned_notes, next_cursor

    def _known_vocabulary_notes(
        self,
        excluded_decks: list[str],
        field_ordinals: Mapping[int, tuple[int, ...]],
        *,
        mark_reviewed: bool,
        ignore_suspended: bool,
    ) -> Iterator[tuple[int, list[str], bool]]:
        """Every ``(modelId, projected values, reviewed)`` row of one known-vocabulary walk, page by page."""

        cursor: dict[str, Any] | None = None
        seen_cursor_tokens: set[str] = set()
        while True:
            notes, _scanned_notes, next_cursor = self._scan_known_vocabulary_page(
                cursor, excluded_decks, field_ordinals, mark_reviewed, ignore_suspended
            )
            yield from notes
            if next_cursor is None:
                return
            token = next_cursor["token"]
            if token in seen_cursor_tokens:
                _protocol_error(
                    "invalid_anki_response",
                    "Known-vocabulary cursor token was reused",
                )
            seen_cursor_tokens.add(token)
            cursor = next_cursor

    def _word_field_forms(self) -> set[str]:
        """Desktop ``AnkiService._word_field_forms``: the word field of every note of the target type.

        Anki's duplicate rule, moved off the first field: the note type cards go
        into, in every deck, suspended or not. Unlike the known-words scan every
        value counts, in the mining script or not. A walk of its own, since the
        known words leave out excluded decks and may leave out suspended notes.
        Raises, never degrades: a duplicate check that cannot read the collection
        must not pass every word.
        """

        from anki_miner.services.anki_note_builder import _strip_for_dedup
        from anki_miner.utils.logging_ext import log_summary

        if self._verified_field_names is None or self._verified_model_id is None:
            _protocol_error("invalid_note", "The Anki target must be verified first")
        model_id = self._verified_model_id
        projection = {model_id: (0, self._verified_field_names.index(self.config.anki_fields["word"]))}
        forms: set[str] = set()
        notes_read = 0
        try:
            for note_model_id, values, _reviewed in self._known_vocabulary_notes(
                [], projection, mark_reviewed=False, ignore_suspended=False
            ):
                if note_model_id != model_id:
                    continue
                notes_read += 1
                if key := self._dedup_key(_strip_for_dedup(values[1])):
                    forms.add(key)
        except AnkiCallbackError as error:
            _raise_callback_error(error)
        except Exception:
            self._callbacks.mark_response_failure()
            raise
        log_summary(logger, "Anki word field scan", outcome="ok", notes=notes_read, forms=len(forms))
        return forms

    def set_cancelled_check(self, cancelled: Callable[[], bool] | None) -> None:
        """Install or clear the engine's own cancellation probe.

        ``_phase5`` sets this before ``create_cards_batch`` and clears it in a
        ``finally``, so Stop lands during a card write instead of waiting out
        the whole batch.
        """
        self._engine_cancelled_check = cancelled

    def get_existing_vocabulary(self, *, allow_degraded: bool = True) -> set[str]:
        """Return cached, desktop-normalized Japanese expressions already in Anki.

        Desktop's ``AnkiService._collect_first_field_forms``: which field of a
        note type is the expression is decided from its own notes by the vendored
        ``ExpressionFieldResolver`` (the first field unless it does not hold
        words), so a sentence-first or index-first shared deck contributes its
        word field. Kotlin returns the first field plus the later word-named
        fields the resolver can choose; see ``_expression_field_ordinals``.

        ``allow_degraded`` exists because ``create_cards_batch`` passes
        ``False``; it changes nothing here. Desktop degrades a timeout to an
        empty set, which on Android would mean "nothing is known" and re-mine
        the user's whole collection, so this read already raises either way —
        see the ``AnkiCallbackError`` arm in ``_scan_known_vocabulary``.

        With ``known_from_reviewed_cards`` on, the same walk marks each note
        reviewed or not, so the ``get_reviewed_vocabulary`` call phase 2 makes
        next is answered from it. If that marked walk fails with
        ``AnkiConnectionError``, this walks again unmarked and
        ``get_reviewed_vocabulary`` raises the failure, which the engine scores
        past with every card, as desktop does when its reviewed query fails.
        """

        self._raise_if_cancelled("scanFirstFields")
        if self._existing_vocab_cache is not None:
            return self._existing_vocab_cache
        if not self.config.known_from_reviewed_cards:
            existing, _reviewed = self._scan_known_vocabulary(mark_reviewed=False)
            self._existing_vocab_cache = existing
            return existing

        # Function-local by design: bootstrap.py must set ANKI_MINER_HOME first.
        from anki_miner.exceptions import AnkiConnectionError
        from anki_miner.utils.logging_ext import log_summary

        try:
            existing, reviewed = self._scan_known_vocabulary(mark_reviewed=True)
        except AnkiConnectionError as error:
            # The -is:new search is a provider query of its own: it can fail, or outrun the bulk
            # deadline, where the page reads would not. Only the marks are lost.
            log_summary(
                logger,
                "Anki reviewed marks unavailable",
                level=logging.WARNING,
                outcome="fail",
                fallback="unmarked_walk",
                exc_type=type(error).__name__,
                error=str(error),
            )
            self._reviewed_vocab_error = error
            existing, _reviewed = self._scan_known_vocabulary(mark_reviewed=False)
        else:
            self._reviewed_vocab_cache = reviewed
        self._existing_vocab_cache = existing
        return existing

    def get_reviewed_vocabulary(self) -> set[str]:
        """Card fronts whose note has a card reviewed at least once (desktop F-01).

        The knowledge set for scoring text (i+1, the curator's unknowns column)
        when "count a word as known only after its card has been reviewed" is
        on. Never the mining exclusion: ``get_existing_vocabulary`` keeps every
        card, so an unreviewed word is still never mined twice. Desktop's
        ``deck:* -deck:"X" -is:new``: a note counts when one of its cards outside
        the excluded decks is not new, so a card reviewed and later suspended
        still counts unless ``ignore_suspended_cards`` is on. Cached for the run
        like that set and cleared with it.

        Raises:
            AnkiConnectionError: on a provider failure. The engine's
                ``collect_knowledge_forms`` then falls back to every card.
        """

        self._raise_if_cancelled("scanFirstFields")
        if self._reviewed_vocab_error is not None:
            # This run's marked walk already failed; walking again would repeat the failing search.
            from anki_miner.exceptions import AnkiConnectionError

            raise AnkiConnectionError(str(self._reviewed_vocab_error)) from self._reviewed_vocab_error
        if self._reviewed_vocab_cache is None:
            existing, reviewed = self._scan_known_vocabulary(mark_reviewed=True)
            if self._existing_vocab_cache is None:
                self._existing_vocab_cache = existing
            self._reviewed_vocab_cache = reviewed
        return self._reviewed_vocab_cache

    def _scan_known_vocabulary(self, *, mark_reviewed: bool) -> tuple[set[str], set[str]]:
        """Walk the collection once: every in-script card front, and those of reviewed notes.

        The reviewed set is empty unless ``mark_reviewed``. Which field is a note
        type's expression is decided over all of its notes, reviewed or not.
        """

        from anki_miner.services.anki_note_builder import _strip_for_dedup
        from anki_miner.utils.logging_ext import capped, log_summary

        excluded_decks = self._known_vocabulary_excluded_decks()
        existing: set[str] = set()
        reviewed: set[str] = set()
        resolver = _expression_field_resolver(self.config)

        def collect(ready: list[tuple[Mapping[str, Any], str]]) -> None:
            for fields, field_name in ready:
                normalized = self._dedup_key(_strip_for_dedup(fields[field_name]["value"]))
                if normalized and self._is_target_script(normalized):
                    existing.add(normalized)
                    if isinstance(fields, _ScannedFields) and fields.reviewed:
                        reviewed.add(normalized)

        notes_read = 0
        try:
            note_types = self._scan_note_types()
            field_ordinals = _expression_field_ordinals(note_types, self.config)
            for model_id, values, note_reviewed in self._known_vocabulary_notes(
                excluded_decks,
                field_ordinals,
                mark_reviewed=mark_reviewed,
                ignore_suspended=self._ignore_suspended_cards(),
            ):
                model, fields = _resolver_row(
                    note_types.get(model_id),
                    field_ordinals.get(model_id, (0,)),
                    values,
                    reviewed=note_reviewed,
                )
                collect(resolver.feed(model, fields))
                notes_read += 1
            collect(resolver.flush())
        except AnkiCallbackError as error:
            # Desktop degrades this read to an empty set on a timeout, where a timeout means one
            # 30s HTTP batch of 1000 notes was slow. The provider scan is not that shape: it is a
            # single ceiling-bounded walk on a bulk deadline, so a timeout here means the walk did
            # not finish at all. Degrading silently then re-mines the user's whole existing deck --
            # every word fetched, synthesized and cut again -- only to have the pre-insert
            # duplicate check reject it. The condition is the user's to act on, so it is raised.
            _raise_callback_error(error)
        except Exception:
            self._callbacks.mark_response_failure()
            raise

        # The bundle redacts only the target note type's names, so this receipt carries none:
        # model_id:field_ordinal for each note type read from a field other than its first.
        overrides = resolver.overrides()
        log_summary(
            logger,
            "Anki known words scan",
            outcome="ok",
            notes=notes_read,
            forms=len(existing),
            reviewed_forms=len(reviewed) if mark_reviewed else None,
            note_types=len(resolver.chosen),
            expression_fields=capped(
                f"{model_id}:{note_type.field_names.index(overrides[note_type.name])}"
                for model_id, note_type in sorted(note_types.items())
                if overrides.get(note_type.name) in note_type.field_names
            ),
        )
        return existing, reviewed

    def invalidate_existing_vocabulary_cache(self) -> None:
        """Forget both vocabulary sets; the next read walks the collection again (desktop parity)."""
        self._existing_vocab_cache = None
        self._reviewed_vocab_cache = None
        self._reviewed_vocab_error = None

    def _parse_store_media_result(self, payload: dict[str, Any], assets: Sequence[_MediaAsset]) -> _StoreAssetsOutcome:
        result = _expect_exact_keys(
            payload,
            {"runId", "requestId", "results", "error"},
            context="storeMedia result",
        )
        rows = result["results"]
        if not isinstance(rows, list) or len(rows) != len(assets):
            _protocol_error(
                "invalid_anki_response",
                "storeMedia results must align with requested assets",
            )

        claims: dict[str, set[str]] = {}
        for asset in assets:
            for claimed_name in (asset.requested_name, asset.original_name):
                claims.setdefault(claimed_name, set()).add(asset.asset_id)

        stored: dict[str, str] = {}
        actual_names: set[str] = set()
        pending_name_owners: dict[str, tuple[str, str]] = {}
        saw_not_attempted = False
        saw_uncertain = False
        for index, (row_value, asset) in enumerate(zip(rows, assets, strict=True)):
            if not isinstance(row_value, dict):
                _protocol_error("invalid_anki_response", f"storeMedia result {index} is invalid")
            status = row_value.get("status")
            if saw_not_attempted and status != "notAttempted":
                _protocol_error(
                    "invalid_anki_response",
                    "notAttempted storeMedia rows must form a strict suffix",
                )
            if saw_uncertain and status != "notAttempted":
                _protocol_error(
                    "invalid_anki_response",
                    "An uncertain storeMedia row must end provider attempts",
                )
            if status == "stored":
                row = _expect_exact_keys(
                    row_value,
                    {"assetId", "status", "actualFilename"},
                    context=f"storeMedia result {index}",
                )
                actual = _expect_actual_media_basename(
                    row["actualFilename"], context=f"storeMedia result {index} filename"
                )
                _validate_provider_filename(
                    actual,
                    asset.preferred_name,
                    requested=asset.requested_name,
                    purpose=asset.purpose,
                    context=f"storeMedia result {index} filename",
                )
                if actual in actual_names:
                    _protocol_error(
                        "media_name_collision",
                        "storeMedia returned the same filename for multiple assets",
                    )
                other_claimants = claims.get(actual, set()) - {asset.asset_id}
                if other_claimants:
                    _protocol_error(
                        "media_name_collision",
                        "storeMedia filename collides with another requested media name",
                    )
                owner = (asset.purpose, asset.original_name)
                reserved_owner = self._reserved_media_name_owners.get(actual)
                if reserved_owner is not None and reserved_owner != owner:
                    _protocol_error(
                        "media_name_collision",
                        "storeMedia filename collides with reserved dictionary media",
                    )
                prior_owner = self._stored_media_name_owners.get(actual)
                if prior_owner is not None and prior_owner != owner:
                    _protocol_error(
                        "media_name_collision",
                        "storeMedia filename was already assigned to different media",
                    )
                actual_names.add(actual)
                pending_name_owners[actual] = owner
                stored[asset.asset_id] = actual
            elif status == "failed":
                row = _expect_exact_keys(
                    row_value,
                    {"assetId", "status", "error"},
                    context=f"storeMedia result {index}",
                )
                row_error = _expect_error_detail(row["error"], operation="storeMedia")
                if row_error.code not in _RECOVERABLE_MEDIA_ERROR_CODES:
                    _raise_callback_error(row_error)
                # A prior successful mapping line lets a later run resolve the refusal's opaque
                # held asset id after the adapter that created that claim has closed. Never the
                # name: a card media name starts with the mined form.
                logger.warning(
                    "Failed to store media asset [%s] purpose=%s kind=%s: %s",
                    asset.asset_id,
                    asset.purpose,
                    asset.media_kind,
                    row_error,
                )
            elif status == "uncertain":
                row = _expect_exact_keys(
                    row_value,
                    {"assetId", "status"},
                    context=f"storeMedia result {index}",
                )
                saw_uncertain = True
            elif status == "notAttempted":
                row = _expect_exact_keys(
                    row_value,
                    {"assetId", "status"},
                    context=f"storeMedia result {index}",
                )
                saw_not_attempted = True
            else:
                _protocol_error(
                    "invalid_anki_response",
                    f"storeMedia result {index} status is invalid",
                )
            if row.get("assetId") != asset.asset_id:
                _protocol_error(
                    "mismatched_callback_response",
                    "storeMedia results are not request-aligned",
                )

        raw_error = result["error"]
        error = None if raw_error is None else _expect_error_detail(raw_error, operation="storeMedia")
        if (saw_uncertain or saw_not_attempted) and error is None:
            _protocol_error(
                "invalid_anki_response",
                "uncertain/notAttempted storeMedia rows require a top-level error",
            )
        if error is not None and not (saw_uncertain or saw_not_attempted):
            _protocol_error(
                "invalid_anki_response",
                "storeMedia top-level errors require an uncertain row or notAttempted suffix",
            )
        if error is not None:
            if saw_uncertain and (error.code != "post_commit_uncertain" or error.retryable):
                _protocol_error(
                    "invalid_anki_response",
                    "Uncertain media requires a non-retryable post-commit error",
                )
            if error.code == "post_commit_uncertain" and not saw_uncertain:
                _protocol_error(
                    "invalid_anki_response",
                    "A post-commit media error requires an uncertain row",
                )
            if stored and error.retryable:
                _protocol_error(
                    "invalid_anki_response",
                    "A partial media write cannot be declared safely retryable",
                )
        self._stored_media_name_owners.update(pending_name_owners)
        for asset in assets:
            actual = stored.get(asset.asset_id)
            if actual is not None:
                # The id-to-asset mapping a later run's namespace refusal needs, without a name:
                # a card media name starts with the mined form, and a dictionary provider name
                # is an unsalted hash of a public dictionary basename.
                logger.info(
                    "Stored media asset [%s] purpose=%s kind=%s",
                    asset.asset_id,
                    asset.purpose,
                    asset.media_kind,
                )
        return _StoreAssetsOutcome(stored, error)

    def _validate_asset_provider_namespaces(
        self,
        assets: Sequence[_MediaAsset],
        *,
        additional_reservations: Mapping[str, tuple[str, str]] | None = None,
    ) -> None:
        """Prove all accepted provider results are owner-disjoint pre-callback."""

        claim_owners: dict[str, set[tuple[str, str]]] = {}

        def add_claim(name: str, owner: tuple[str, str]) -> None:
            claim_owners.setdefault(name, set()).add(owner)

        for name, owner in self._reserved_media_name_owners.items():
            add_claim(name, owner)
        for name, owner in (additional_reservations or {}).items():
            add_claim(name, owner)
        for name, owner in self._stored_media_name_owners.items():
            add_claim(name, owner)
        asset_owners: list[tuple[str, str]] = []
        for asset in assets:
            owner = (asset.purpose, asset.original_name)
            asset_owners.append(owner)
            add_claim(asset.requested_name, owner)
            add_claim(asset.original_name, owner)

        namespace_events: list[
            tuple[
                str,
                int,
                tuple[str, str] | set[tuple[str, str]],
            ]
        ] = [(f"{asset.preferred_name}_", 0, owner) for asset, owner in zip(assets, asset_owners, strict=True)]
        for claimed_name, owners in claim_owners.items():
            stem = _provider_rename_candidate_stem(claimed_name)
            if stem is not None:
                namespace_events.append((stem, 1, owners))

        # A lexical sweep models a compact prefix trie without allocating one
        # dictionary node per filename character. Namespace events sort before
        # equal concrete claims and remain on the stack for every descendant.
        active_prefixes: list[tuple[str, tuple[str, str]]] = []
        for value, kind, event_owners in sorted(
            namespace_events,
            key=lambda event: (event[0], event[1]),
        ):
            while active_prefixes and not value.startswith(active_prefixes[-1][0]):
                active_prefixes.pop()
            if kind == 0:
                owner = event_owners
                if not isinstance(owner, tuple):
                    _protocol_error(
                        "invalid_anki_request",
                        "Media provider namespace owner is invalid",
                    )
                if any(active_owner != owner for _, active_owner in active_prefixes):
                    _protocol_error(
                        "media_name_collision",
                        "Media provider rename namespaces overlap",
                    )
                active_prefixes.append((value, owner))
            else:
                owners = event_owners
                if not isinstance(owners, set):
                    _protocol_error(
                        "invalid_anki_request",
                        "Media provider claim owners are invalid",
                    )
                if any(
                    claimed_owner != active_owner for _, active_owner in active_prefixes for claimed_owner in owners
                ):
                    _protocol_error(
                        "media_name_collision",
                        "Media provider namespace contains differently-owned media",
                    )

        for asset, owner in zip(assets, asset_owners, strict=True):
            if any(claimed_owner != owner for claimed_owner in claim_owners.get(asset.requested_name, ())):
                _protocol_error(
                    "media_name_collision",
                    "Media direct-name fallback collides with differently-owned media",
                )

    def _store_assets(self, assets: list[_MediaAsset]) -> _StoreAssetsOutcome:
        if not assets:
            return _StoreAssetsOutcome({})
        asset_ids: set[str] = set()
        requested_name_owners: dict[str, str] = {}
        for index, asset in enumerate(assets):
            if asset.asset_id in asset_ids:
                _protocol_error("invalid_anki_request", "Media asset IDs must be unique")
            asset_ids.add(asset.asset_id)
            if asset.purpose not in {"card", "dictionary"} or asset.media_kind not in {
                "audio",
                "image",
            }:
                _protocol_error("invalid_anki_request", "Media asset metadata is invalid")
            _expect_filename(
                asset.preferred_name,
                context=f"storeMedia asset {index} preferredName",
                code="invalid_anki_request",
            )
            name_validator = _expect_media_basename if asset.purpose == "dictionary" else _expect_filename
            name_validator(
                asset.requested_name,
                context=f"storeMedia asset {index} requestedFilename",
                code="invalid_anki_request",
            )
            # A card's original name is the engine's own and never crosses to Kotlin. It may carry
            # format characters, which its requested name has already dropped.
            original_validator = (
                _expect_media_basename if asset.purpose == "dictionary" else _expect_card_media_filename
            )
            original_validator(
                asset.original_name,
                context=f"storeMedia asset {index} originalName",
                code="invalid_anki_request",
            )
            expected_preferred = (
                _dictionary_provider_preferred_name(
                    asset.original_name,
                    context=f"storeMedia asset {index} originalName",
                    code="invalid_anki_request",
                )
                if asset.purpose == "dictionary"
                else _provider_preferred_name(asset.requested_name)
            )
            if asset.preferred_name != expected_preferred:
                _protocol_error(
                    "invalid_anki_request",
                    "Media preferredName is inconsistent with the requested media",
                )
            for claimed_name in {asset.requested_name, asset.original_name}:
                prior_owner = requested_name_owners.setdefault(claimed_name, asset.asset_id)
                if prior_owner != asset.asset_id:
                    _protocol_error(
                        "media_name_collision",
                        "Requested media names collide before provider insertion",
                    )
            _expect_media_source_path(
                asset.source_path,
                context=f"storeMedia asset {index} sourcePath",
                code="invalid_anki_request",
            )
            if (
                type(asset.expected_size_bytes) is not int
                or not 0 <= asset.expected_size_bytes <= _MAX_MEDIA_ASSET_BYTES
                or not _SHA256_RE.fullmatch(asset.expected_sha256)
            ):
                _protocol_error("invalid_anki_request", "Media integrity metadata is invalid")

        self._validate_asset_provider_namespaces(assets)

        stored: dict[str, str] = {}
        limits = {
            "maxAssets": _MEDIA_BATCH_SIZE,
            "maxAssetBytes": _MAX_MEDIA_ASSET_BYTES,
            "maxTotalBytes": _MAX_MEDIA_CALLBACK_BYTES,
        }
        for chunk in _chunk_media_assets(assets):
            try:
                self._raise_if_cancelled("storeMedia")
                payload = self._callbacks.store_media(
                    {
                        "assets": [asset.to_wire() for asset in chunk],
                        "limits": limits,
                    }
                )
            except AnkiOperationCancelled as error:
                return _StoreAssetsOutcome(
                    stored,
                    AnkiCallbackError("storeMedia", "cancelled", str(error), error.retryable),
                )
            except AnkiCallbackError as error:
                if error.code == "post_commit_uncertain":
                    self._reject_callback_error(error)
                    _protocol_error(
                        "invalid_anki_response",
                        "Post-commit uncertainty requires an aligned storeMedia result",
                    )
                self._accept_callback_error(error)
                return _StoreAssetsOutcome(stored, error)
            try:
                chunk_outcome = self._parse_store_media_result(payload, chunk)
            except Exception:
                self._reject_terminal_payload(payload)
                raise
            self._accept_terminal_payload(payload)
            if stored.keys() & chunk_outcome.stored.keys():
                _protocol_error(
                    "mismatched_callback_response",
                    "storeMedia returned an asset more than once",
                )
            stored.update(chunk_outcome.stored)
            if chunk_outcome.error is not None:
                return _StoreAssetsOutcome(stored, chunk_outcome.error)
        return _StoreAssetsOutcome(stored)

    def _prepare_card_media(
        self,
        word_data_list: Sequence[Any],
        work_budget: _MediaWorkBudget,
    ) -> _PreparedCardMedia:
        """Hash and validate every card asset without provider side effects."""

        from anki_miner.services.anki_media_store import (
            _MEDIA_FIELD_ATTRS,
        )

        paths_by_filename: dict[str, list[Path]] = {}
        refs: dict[str, list[_CardMediaRef]] = {}
        kinds: dict[str, set[str]] = {}

        for item in word_data_list:
            media = item.media
            # The engine's tuple gained a leading Anki field key and it now
            # skips media whose field is unmapped. Both sites here mirror that
            # gate, or Android would upload assets desktop never stores.
            for field_key, filename_attr, path_attr in _MEDIA_FIELD_ATTRS:
                if not self.config.anki_fields.get(field_key):
                    continue
                filename = getattr(media, filename_attr)
                source_path = getattr(media, path_attr)
                if not filename or not source_path:
                    continue
                _expect_media_source_path(
                    str(source_path),
                    context="create-call card media source path",
                    code="invalid_note",
                )
                path = Path(source_path)
                try:
                    resolved_path = path.resolve()
                except OSError:
                    resolved_path = path.absolute()
                refs.setdefault(filename, []).append(_CardMediaRef(media, filename_attr, resolved_path))
                kinds.setdefault(filename, set()).add("image" if filename_attr == "screenshot_filename" else "audio")
                paths = paths_by_filename.setdefault(filename, [])
                if resolved_path not in paths:
                    paths.append(resolved_path)

        assets: list[_MediaAsset] = []
        originals_by_id: dict[str, str] = {}
        for filename, referenced_paths in paths_by_filename.items():
            if len(kinds[filename]) != 1:
                _protocol_error(
                    "media_content_collision",
                    "A card media filename is used as both audio and image",
                )

            readable: list[tuple[Path, _MediaDigest]] = []
            unreadable: list[tuple[Path, OSError]] = []
            for source_path in referenced_paths:
                try:
                    digest = self._stream_media_digest(source_path, work_budget)
                    readable.append((source_path, digest))
                except OSError as error:
                    unreadable.append((source_path, error))
            if len(referenced_paths) > 1 and unreadable:
                _protocol_error(
                    "media_content_collision",
                    "Cannot verify a colliding card media filename across all paths",
                )
            if not readable:
                if unreadable:
                    error = unreadable[0][1]
                    # The OSError's text holds the path, whose leaf is the media name and starts
                    # with the mined form, so only its class and errno are written.
                    logger.warning(
                        "Failed to read media file kind=%s error=%s errno=%s",
                        next(iter(kinds[filename])),
                        type(error).__name__,
                        error.errno,
                        exc_info=(OSError, OSError("Card media read failed"), error.__traceback__),
                    )
                continue
            source_path, digest = readable[0]
            if any((candidate.size, candidate.sha256) != (digest.size, digest.sha256) for _, candidate in readable[1:]):
                _protocol_error(
                    "media_content_collision",
                    "A card media filename refers to different file contents",
                )

            requested_name = _content_addressed_name_from_digest(filename, digest.sha1_prefix)
            asset_id = f"asset_{uuid4().hex}"
            originals_by_id[asset_id] = filename
            assets.append(
                _MediaAsset(
                    asset_id=asset_id,
                    source_path=str(source_path),
                    preferred_name=_provider_preferred_name(requested_name),
                    requested_name=requested_name,
                    original_name=filename,
                    purpose="card",
                    media_kind=next(iter(kinds[filename])),
                    expected_size_bytes=digest.size,
                    expected_sha256=digest.sha256,
                )
            )

        return _PreparedCardMedia(tuple(assets), originals_by_id, refs)

    def _store_prepared_card_media(self, prepared: _PreparedCardMedia) -> _StoredCardMedia:
        """Store a fully prepared card-media plan and apply acknowledgements."""

        outcome = self._store_assets(list(prepared.assets))
        stored_names: set[str] = set()
        renamed_originals: set[str] = set()
        bindings_by_media_identity: dict[int, list[_MediaAcknowledgement]] = {}
        assets_by_id = {asset.asset_id: asset for asset in prepared.assets}
        for asset_id, actual in outcome.stored.items():
            original = prepared.originals_by_id[asset_id]
            asset = assets_by_id[asset_id]
            acknowledgement = _MediaAcknowledgement(
                asset_id=asset_id,
                actual_filename=actual,
                purpose="card",
                media_kind=asset.media_kind,
            )
            renamed_originals.add(original)
            stored_names.add(actual)
            for ref in prepared.refs.get(original, []):
                setattr(ref.media, ref.filename_attr, actual)
                bindings = bindings_by_media_identity.setdefault(id(ref.media), [])
                if all(binding.asset_id != asset_id for binding in bindings):
                    bindings.append(acknowledgement)

        if outcome.error is not None and outcome.error.code == "cancelled":
            # The stop lands before this batch's notes go out, so no created
            # card is missing the assets it left unstored.
            _raise_callback_error(outcome.error)
        self.last_media_store_failures += len(prepared.refs) - len(renamed_originals)
        if outcome.error is not None:
            _raise_callback_error(outcome.error)
        return _StoredCardMedia(
            filenames=frozenset(stored_names),
            bindings_by_media_identity={
                identity: tuple(bindings) for identity, bindings in bindings_by_media_identity.items()
            },
        )

    def _is_allowed_dictionary_image_source(self, source: str) -> bool:
        """Admit only private dictionary media or acknowledged Anki names."""

        try:
            _expect_media_basename(
                source,
                context="dictionary HTML image source",
                code="invalid_note",
            )
        except BridgeProtocolError:
            return False

        # A renderer marker is provenance for an imported dictionary basename.
        # Keep missing basenames in the existing reservation/collision proof:
        # the file may legitimately disappear or appear between preflight and
        # hashing, and those transitions are already fail-closed. A basename
        # cannot trigger network I/O, but reject scheme-like spellings anyway.
        colon = source.find(":")
        slash_positions = [position for position in (source.find("/"), source.find("\\")) if position >= 0]
        first_slash = min(slash_positions, default=-1)
        if source.startswith("//") or (colon >= 0 and (first_slash < 0 or colon < first_slash)):
            return False

        if source in self._dict_media_actual_names.values():
            return True
        if source in self._dict_media_bindings:
            return True

        # Preserve unresolved renderer basenames for the media preflight and
        # collision proof. Once absence is confirmed, later cards omit the
        # source instead of materializing another broken reference.
        return source not in self._dict_media_missing_sources

    def _sanitize_dictionary_payloads(
        self,
        word_data_list: Sequence[Any],
        rejected_sources: Set[str] = frozenset(),
    ) -> list[Any]:
        """Remove remotely loading glossary media before note preflight."""

        from dataclasses import replace

        from .dictionary_html import sanitize_dictionary_html

        def source_allowed(source: str) -> bool:
            return source not in rejected_sources and self._is_allowed_dictionary_image_source(source)

        sanitized_payloads: list[Any] = []
        for item in word_data_list:
            definition = item.definition
            sanitized_definition = (
                sanitize_dictionary_html(
                    definition,
                    local_source_allowed=source_allowed,
                )
                if self.config.anki_fields.get("definition") and isinstance(definition, str)
                else definition
            )

            extra_fields = item.extra_fields
            sanitized_extra = extra_fields
            if (
                self.config.anki_fields.get("glossary")
                and extra_fields
                and isinstance(extra_fields.get("glossary"), str)
            ):
                glossary = extra_fields["glossary"]
                sanitized_glossary = sanitize_dictionary_html(
                    glossary,
                    local_source_allowed=source_allowed,
                )
                if sanitized_glossary != glossary:
                    sanitized_extra = {
                        **extra_fields,
                        "glossary": sanitized_glossary,
                    }

            if sanitized_definition != definition or sanitized_extra is not extra_fields:
                item = replace(
                    item,
                    definition=sanitized_definition,
                    extra_fields=sanitized_extra,
                )
            sanitized_payloads.append(item)
        return sanitized_payloads

    def _strip_source_prefix(self, word_data_list: list[Any]) -> list[Any]:
        """Drop the engine's ``"<series> — "`` prefix from the card source field.

        ``process_reading`` composes a manga or subtitle source label as
        ``"<series> — <episode>"`` and exposes no override, so the reading
        lane's prefix is removed here instead. The field is ``"<label> @
        <position>"``, so an empty label (a video with no usable name, whose
        series the bridge blanks) leaves a leading space, trimmed here too.
        Both run before preflight, so note identity and the create-call size
        budget see the value that is actually written.
        """

        from dataclasses import replace

        prefix = self._source_prefix
        stripped: list[Any] = []
        for item in word_data_list:
            extra_fields = item.extra_fields
            source = extra_fields.get("source") if extra_fields else None
            if isinstance(source, str):
                written = source[len(prefix) :] if prefix and source.startswith(prefix) else source
                written = written.removeprefix(" ") if written.startswith(" @ ") else written
                if written != source:
                    item = replace(item, extra_fields={**extra_fields, "source": written})
            stripped.append(item)
        return stripped

    @staticmethod
    def _rewrite_dictionary_html(value: str, actual_names: Mapping[str, str]) -> str:
        """Rewrite only renderer-marked dictionary image ``src`` attributes."""

        from anki_miner.services.anki_media_store import (
            _DICT_MEDIA_IMG_RE,
            _IMG_SRC_RE,
        )

        def rewrite_tag(match: re.Match[str]) -> str:
            tag = match.group(0)
            src_match = _IMG_SRC_RE.search(tag)
            if src_match is None:
                return tag
            original = html_unescape(src_match.group(1))
            actual = actual_names.get(original)
            if actual is None or actual == original:
                return tag
            escaped_actual = html_escape(actual, quote=True)
            return tag[: src_match.start(1)] + escaped_actual + tag[src_match.end(1) :]

        return _DICT_MEDIA_IMG_RE.sub(rewrite_tag, value)

    @staticmethod
    def _canonical_dictionary_first_field_identity(
        value: str, canonical_sources: set[str]
    ) -> tuple[tuple[str, str], ...] | None:
        """Model exact first-field equality after source-specific rewrites.

        Literal HTML remains byte-exact. Only the encoded contents of a marked
        ``src`` which can be rewritten become a structural source token. Thus
        ``dict__a.png`` and ``dict__&#97;.png`` group together for the same
        upload, while distinct logical sources remain distinct regardless of
        the synthetic longest filename used for callback byte sizing.
        """

        if not canonical_sources:
            return None
        from anki_miner.services.anki_media_store import (
            _DICT_MEDIA_IMG_RE,
            _IMG_SRC_RE,
        )

        pieces: list[tuple[str, str]] = []
        cursor = 0
        replaced = False
        for tag_match in _DICT_MEDIA_IMG_RE.finditer(value):
            tag = tag_match.group(0)
            src_match = _IMG_SRC_RE.search(tag)
            if src_match is None:
                continue
            source = html_unescape(src_match.group(1))
            if source not in canonical_sources:
                continue
            source_start = tag_match.start() + src_match.start(1)
            source_end = tag_match.start() + src_match.end(1)
            pieces.append(("literal", value[cursor:source_start]))
            pieces.append(("dictionarySource", source))
            cursor = source_end
            replaced = True
        if not replaced:
            return None
        pieces.append(("literal", value[cursor:]))
        return tuple(pieces)

    def _pending_dictionary_media_reservations(
        self,
        sources: Sequence[str],
        upload_sources: set[str],
    ) -> dict[str, tuple[str, str]]:
        """Validate and stage dictionary basenames without mutating run state."""

        pending: dict[str, tuple[str, str]] = {}
        for source in sources:
            owner = ("dictionary", source)
            reserved_owner = self._reserved_media_name_owners.get(source)
            if reserved_owner is not None and reserved_owner != owner:
                _protocol_error(
                    "media_name_collision",
                    "Dictionary media filename is reserved by different media",
                )
            stored_owner = self._stored_media_name_owners.get(source)
            if stored_owner is not None and stored_owner != owner:
                _protocol_error(
                    "media_name_collision",
                    "Dictionary media filename aliases provider-stored media",
                )
            pending[source] = owner

        reservations = {**self._reserved_media_name_owners, **pending}
        preferred_owners: dict[str, tuple[str, str]] = {}
        for source in upload_sources:
            preferred = _dictionary_provider_preferred_name(source)
            owner = ("dictionary", source)
            prior_owner = preferred_owners.setdefault(preferred, owner)
            if prior_owner != owner:
                _protocol_error(
                    "media_name_collision",
                    "Dictionary media provider prefixes collide",
                )

        # Every dictionary provider prefix has the same fixed length. Indexing
        # by that prefix avoids an O(sources^2) scan at the 8,000-reference cap.
        preferred_length = len(_dictionary_provider_preferred_name(""))
        for reserved_name, reserved_owner in reservations.items():
            stem = Path(reserved_name).stem
            preferred = stem[:preferred_length]
            upload_owner = preferred_owners.get(preferred)
            if (
                upload_owner is not None
                and upload_owner != reserved_owner
                and _is_possible_provider_rename(reserved_name, preferred)
            ):
                _protocol_error(
                    "media_name_collision",
                    "Dictionary media filename overlaps a provider rename namespace",
                )
        return pending

    def _rewrite_dictionary_payloads(self, word_data_list: Sequence[Any]) -> list[Any]:
        from dataclasses import replace

        rewrite_names = {
            **self._dict_media_actual_names,
            **{actual: actual for actual in self._dict_media_actual_names.values()},
        }
        if not rewrite_names:
            return list(word_data_list)

        rewritten_payloads: list[Any] = []
        for item in word_data_list:
            definition = item.definition
            rewritten_definition = (
                self._rewrite_dictionary_html(definition, rewrite_names) if isinstance(definition, str) else definition
            )
            extra_fields = item.extra_fields
            rewritten_extra = extra_fields
            if extra_fields and isinstance(extra_fields.get("glossary"), str):
                glossary = extra_fields["glossary"]
                rewritten_glossary = self._rewrite_dictionary_html(glossary, rewrite_names)
                if rewritten_glossary != glossary:
                    rewritten_extra = {**extra_fields, "glossary": rewritten_glossary}
            if rewritten_definition != definition or rewritten_extra is not extra_fields:
                item = replace(
                    item,
                    definition=rewritten_definition,
                    extra_fields=rewritten_extra,
                )
            rewritten_payloads.append(item)
        return rewritten_payloads

    def _prepare_dictionary_media(
        self,
        preflight_plan: _CreatePreflightPlan,
        work_budget: _MediaWorkBudget,
    ) -> _PreparedDictionaryMedia:
        """Hash the complete dictionary-media plan before provider mutation."""

        from anki_miner.services.anki_media_store import (
            _resolve_dict_media_path,
        )

        assets: list[_MediaAsset] = []
        sources_by_id: dict[str, str] = {}
        confirmed_missing_sources: set[str] = set()
        unavailable_sources: set[str] = set()
        for source in preflight_plan.dictionary_media_sources:
            if source in self._dict_media_uploaded:
                continue
            planned_path = preflight_plan.dictionary_media_paths.get(source)
            runtime_path = _resolve_dict_media_path(source, self.config.dicts_root)
            if runtime_path is None:
                if planned_path is None:
                    confirmed_missing_sources.add(source)
                else:
                    logger.warning("Dict media file disappeared from disk")
                unavailable_sources.add(source)
                continue
            try:
                resolved_path = runtime_path.resolve()
                digest = self._stream_media_digest(resolved_path, work_budget)
            except OSError as error:
                # Source, path and the OSError text all carry the dictionary's own basename.
                logger.debug(
                    "Dictionary media read failed outcome=ignored error=%s errno=%s",
                    type(error).__name__,
                    error.errno,
                )
                logger.warning(
                    "Dictionary media read failed; skipping asset outcome=skip",
                    exc_info=(
                        OSError,
                        OSError("Dictionary media read failed"),
                        error.__traceback__,
                    ),
                )
                unavailable_sources.add(source)
                continue
            if planned_path is None or resolved_path != planned_path:
                # The bytes were deliberately charged to the runtime work
                # budget first. Rewriting a source which was absent (or pointed
                # elsewhere) during structural preflight would invalidate the
                # proven first-field grouping, so fail the whole call instead.
                _protocol_error(
                    "media_changed",
                    "Dictionary media changed after create preflight",
                )
            asset_id = f"asset_{uuid4().hex}"
            sources_by_id[asset_id] = source
            assets.append(
                _MediaAsset(
                    asset_id=asset_id,
                    source_path=str(resolved_path),
                    preferred_name=_dictionary_provider_preferred_name(source),
                    requested_name=source,
                    original_name=source,
                    purpose="dictionary",
                    media_kind="image",
                    expected_size_bytes=digest.size,
                    expected_sha256=digest.sha256,
                )
            )

        return _PreparedDictionaryMedia(
            tuple(assets),
            sources_by_id,
            frozenset(confirmed_missing_sources),
            frozenset(unavailable_sources),
        )

    def _store_prepared_dictionary_media(
        self,
        word_data_list: Sequence[Any],
        prepared: _PreparedDictionaryMedia,
    ) -> _StoredDictionaryMedia:
        """Store prepared dictionary assets and rewrite acknowledged HTML."""

        for source in prepared.confirmed_missing_sources:
            if source not in self._dict_media_uploaded:
                logger.warning("Dict media file missing on disk")
                self._dict_media_uploaded.add(source)
                self._dict_media_missing_sources.add(source)

        outcome = self._store_assets(list(prepared.assets))
        assets_by_id = {asset.asset_id: asset for asset in prepared.assets}
        for asset_id, actual in outcome.stored.items():
            source = prepared.sources_by_id[asset_id]
            asset = assets_by_id[asset_id]
            self._dict_media_uploaded.add(source)
            self._dict_media_uploaded.add(actual)
            self._dict_media_actual_names[source] = actual
            self._dict_media_bindings[source] = _MediaAcknowledgement(
                asset_id=asset_id,
                actual_filename=actual,
                purpose="dictionary",
                media_kind=asset.media_kind,
            )
        if outcome.error is not None and outcome.error.code == "cancelled":
            # As for card media: the interrupted batch is never submitted.
            _raise_callback_error(outcome.error)
        failed_sources = set(prepared.unavailable_sources)
        failed_sources.update(
            source for asset_id, source in prepared.sources_by_id.items() if asset_id not in outcome.stored
        )
        if failed_sources:
            self.last_media_store_failures += len(failed_sources)
            word_data_list = self._sanitize_dictionary_payloads(
                word_data_list,
                failed_sources,
            )
        rewritten = self._rewrite_dictionary_payloads(word_data_list)
        if outcome.error is not None:
            _raise_callback_error(outcome.error)
        return _StoredDictionaryMedia(
            tuple(rewritten),
            frozenset(failed_sources),
        )

    def _relevant_source_utf8_bytes(self, payload: Any) -> int:
        """Count strings retained or rendered by one card payload.

        Sentence-candidate alternatives are deliberately excluded: phase 5 has
        already selected one sentence, and the note builder never traverses the
        alternatives. Materialized definition/glossary HTML, every direct word
        string, media names, source paths, and mapped optional fields are
        included.
        """

        values: list[object] = []
        if self.config.anki_fields.get("definition"):
            values.append(payload.definition)
        values.extend(vars(payload.word).values())
        values.extend(vars(payload.media).values())
        if payload.extra_fields:
            for key, value in payload.extra_fields.items():
                if key == "glossary" and not self.config.anki_fields.get("glossary"):
                    continue
                values.extend((key, value))
        total = 0
        for value in values:
            if isinstance(value, str):
                total += len(
                    _strict_utf8_bytes(
                        value,
                        context="create-call source value",
                        code="invalid_note",
                    )
                )
            elif isinstance(value, Path):
                total += len(
                    _strict_utf8_bytes(
                        str(value),
                        context="create-call source path",
                        code="invalid_note",
                    )
                )
        return total

    def _build_note(self, payload: Any, stored_files: set[str]) -> Any:
        """Desktop's ``build_note``, with each rendered source tag cut to the tag byte limit.

        A ``{series}``, ``{episode}`` or ``{volume}`` value is a file or book
        title, which can run past AnkiDroid's 256-byte tag limit where a typed
        tag cannot (Settings refuses a longer one). Such a tag is cut to fit
        rather than failing the run; a tag the user typed without a token keeps
        the ``note_too_large`` check in ``_validated_note_content``.

        Tags that differ only by an empty token (``anime anime::{series}``) or
        past the cut render to the same text, and the Kotlin side rejects a
        repeated tag, so each is sent once.
        """

        from anki_miner.services.anki_note_builder import build_note, has_tag_tokens

        built = build_note(payload, self.config, stored_files, **self._note_builder_kwargs)
        typed = {tag for tag in self.config.anki_tags.split() if not has_tag_tokens(tag)}
        fitted = (tag if tag in typed else _fit_tag(tag) for tag in built.note["tags"])
        built.note["tags"] = list(dict.fromkeys(tag for tag in fitted if tag))
        return built

    @staticmethod
    def _validated_note_content(
        note: Mapping[str, Any],
        media_bindings: Sequence[tuple[str, str]] = (),
    ) -> tuple[dict[str, str], list[str], int]:
        """Validate per-note wire limits without requiring target field order."""

        fields = note.get("fields")
        tags = note.get("tags")
        if not isinstance(fields, dict) or not fields:
            _protocol_error("invalid_note", "A note must contain at least one field")
        if len(fields) > _MAX_NOTE_FIELDS:
            _protocol_error("note_too_large", "A note contains too many fields")

        content_utf8_bytes = 0
        for field_name, value in fields.items():
            if not isinstance(field_name, str) or not field_name:
                _protocol_error("invalid_note", "Anki field names must be non-empty strings")
            if not isinstance(value, str):
                _protocol_error("invalid_note", "Anki field values must be strings")
            name_bytes = len(
                _strict_utf8_bytes(
                    field_name,
                    context="Anki field name",
                    code="invalid_note",
                )
            )
            value_bytes = len(
                _strict_utf8_bytes(
                    value,
                    context=f"Anki field {field_name!r} value",
                    code="invalid_note",
                )
            )
            if name_bytes > _MAX_FIELD_NAME_UTF8_BYTES:
                _protocol_error("note_too_large", "An Anki field name is too large")
            if value_bytes > _MAX_FIELD_VALUE_UTF8_BYTES:
                _protocol_error("note_too_large", "An Anki field value is too large")
            content_utf8_bytes += name_bytes + value_bytes

        if not isinstance(tags, list) or not all(isinstance(tag, str) and tag for tag in tags):
            _protocol_error("invalid_note", "Anki tags must be non-empty strings")
        if len(tags) > _MAX_NOTE_TAGS:
            _protocol_error("note_too_large", "A note contains too many Anki tags")
        tags_utf8_bytes = 0
        for tag in tags:
            tag_bytes = len(
                _strict_utf8_bytes(
                    tag,
                    context="Anki tag",
                    code="invalid_note",
                )
            )
            if tag_bytes > _MAX_TAG_UTF8_BYTES:
                _protocol_error("note_too_large", "An Anki tag is too large")
            tags_utf8_bytes += tag_bytes
        if tags_utf8_bytes > _MAX_NOTE_TAGS_UTF8_BYTES:
            _protocol_error("note_too_large", "Anki tags exceed the note byte limit")
        content_utf8_bytes += tags_utf8_bytes
        if len(media_bindings) > _MAX_MEDIA_BINDINGS_PER_NOTE:
            _protocol_error("note_too_large", "A note contains too many media bindings")
        seen_asset_ids: set[str] = set()
        for asset_id, actual_filename in media_bindings:
            if _ASSET_ID_RE.fullmatch(asset_id) is None or asset_id in seen_asset_ids:
                _protocol_error("invalid_note", "Anki media binding asset IDs must be unique")
            seen_asset_ids.add(asset_id)
            filename = _expect_media_basename(
                actual_filename,
                context="Anki media binding actualFilename",
                code="invalid_note",
            )
            if _starts_with_ascii_case_insensitive(filename, "[sound:") or _starts_with_ascii_case_insensitive(
                filename, "<img"
            ):
                _protocol_error(
                    "invalid_note",
                    "Anki media bindings require raw provider filenames",
                )
            content_utf8_bytes += len(asset_id.encode("ascii")) + len(
                _strict_utf8_bytes(
                    filename,
                    context="Anki media binding actualFilename",
                    code="invalid_note",
                )
            )
        if content_utf8_bytes > _MAX_NOTE_CONTENT_UTF8_BYTES:
            _protocol_error("note_too_large", "An Anki note exceeds the byte limit")
        return dict(fields), list(tags), content_utf8_bytes

    def _materialized_media_bindings(
        self,
        fields: Mapping[str, str],
        card_media_bindings: Sequence[_MediaAcknowledgement],
    ) -> tuple[tuple[str, str], ...]:
        """Derive explicit bindings only from acknowledged materialized media."""

        from anki_miner.services.anki_media_store import _extract_dict_media_srcs

        field_values = tuple(fields.values())
        bindings: list[tuple[str, str]] = []
        seen_asset_ids: set[str] = set()

        def append_if_new(acknowledgement: _MediaAcknowledgement) -> None:
            if acknowledgement.asset_id in seen_asset_ids:
                return
            seen_asset_ids.add(acknowledgement.asset_id)
            bindings.append(
                (
                    acknowledgement.asset_id,
                    acknowledgement.actual_filename,
                )
            )

        for acknowledgement in card_media_bindings:
            filename = acknowledgement.actual_filename
            if acknowledgement.media_kind == "image":
                rendered = f'<img src="{html_escape(filename)}">'
            else:
                rendered = f"[sound:{filename}]"
            if rendered in field_values:
                append_if_new(acknowledgement)

        dictionary_by_actual = {
            acknowledgement.actual_filename: acknowledgement for acknowledgement in self._dict_media_bindings.values()
        }
        for field_value in field_values:
            for actual_filename in _extract_dict_media_srcs(field_value):
                acknowledgement = dictionary_by_actual.get(actual_filename)
                if acknowledgement is not None:
                    append_if_new(acknowledgement)

        if len(bindings) > _MAX_MEDIA_BINDINGS_PER_NOTE:
            _protocol_error("note_too_large", "A note contains too many media bindings")
        return tuple(bindings)

    def _preflight_create_call(self, word_data_list: Sequence[Any]) -> _CreatePreflightPlan:
        """Prove the complete create plan before progress, hashing, or callbacks.

        ``EpisodeProcessor._run_pipeline`` verifies the target before any
        mining phase.  That ordering is an adapter invariant: the provider's
        ordered first field is needed to prove duplicate identities and
        inseparable callback blocks without making a speculative provider
        call here.
        """

        if self._verified_field_names is None:
            _protocol_error(
                "invalid_note",
                "The Anki target must be verified before create preflight",
            )

        if len(word_data_list) > _MAX_CREATE_CALL_SOURCE_ITEMS:
            _protocol_error(
                "create_call_too_large",
                "The create call contains too many source cards",
            )

        source_utf8_bytes = 0
        for payload in word_data_list:
            source_utf8_bytes += self._relevant_source_utf8_bytes(payload)
            if source_utf8_bytes > _MAX_CREATE_CALL_SOURCE_UTF8_BYTES:
                _protocol_error(
                    "create_call_too_large",
                    "The create call exceeds its source UTF-8 limit",
                )

        from anki_miner.services.anki_media_store import (
            _MEDIA_FIELD_ATTRS,
            _extract_dict_media_srcs,
            _resolve_dict_media_path,
        )

        intended_stored_files: set[str] = set()
        card_media_paths: list[tuple[str, Path]] = []
        card_note_refs: list[list[tuple[str, str]]] = [[] for _ in word_data_list]
        note_binding_sources: list[set[tuple[str, str]]] = [set() for _ in word_data_list]
        dictionary_sources: list[str] = []
        dictionary_source_paths: dict[str, Path | None] = {}
        media_refs = 0
        media_bytes = 0
        counted_files: set[tuple[str, str, str]] = set()

        def account_path(path: Path, *, purpose: str, logical_name: str) -> None:
            nonlocal media_bytes
            _expect_media_source_path(
                str(path),
                context="create-call media source path",
                code="invalid_note",
            )
            try:
                metadata = path.stat()
            except OSError:
                return
            if not stat.S_ISREG(metadata.st_mode):
                return
            if metadata.st_size > _MAX_MEDIA_ASSET_BYTES:
                _protocol_error(
                    "media_too_large",
                    f"Media exceeds the {_MAX_MEDIA_ASSET_BYTES}-byte limit",
                )
            try:
                resolved_path = path.resolve()
            except OSError:
                resolved_path = path.absolute()
            # Match the real read/upload work: card media is deduplicated by
            # logical filename plus resolved path, while dictionary media is
            # deduplicated by its marked source name. Aliases under different
            # logical names are separate hashes and provider snapshots.
            identity = (purpose, logical_name, str(resolved_path))
            if identity in counted_files:
                return
            counted_files.add(identity)
            media_bytes += metadata.st_size
            if media_bytes > _MAX_CREATE_CALL_MEDIA_BYTES:
                _protocol_error(
                    "create_call_too_large",
                    "The create call exceeds its total media-byte limit",
                )

        for payload_index, payload in enumerate(word_data_list):
            for field_key, filename_attr, path_attr in _MEDIA_FIELD_ATTRS:
                if not self.config.anki_fields.get(field_key):
                    continue
                filename = getattr(payload.media, filename_attr)
                source_path = getattr(payload.media, path_attr)
                if not filename or not source_path:
                    continue
                _expect_card_media_filename(
                    filename,
                    context="create-call card media filename",
                    code="invalid_note",
                )
                _expect_filename(
                    _content_addressed_name_from_digest(filename, "0" * 12),
                    context="create-call content-addressed media filename",
                    code="invalid_note",
                )
                _expect_media_source_path(
                    str(source_path),
                    context="create-call card media source path",
                    code="invalid_note",
                )
                media_refs += 1
                if media_refs > _MAX_CREATE_CALL_MEDIA_REFS:
                    _protocol_error(
                        "create_call_too_large",
                        "The create call contains too many media references",
                    )
                intended_stored_files.add(filename)
                card_media_paths.append((filename, Path(source_path)))
                card_note_refs[payload_index].append((field_key, filename))

        # Validate the exact current note graph before running a regex over
        # marked dictionary HTML or touching media on disk. This makes a
        # single oversized definition/glossary fail without a scan or upload.
        built_notes: list[dict[str, Any]] = []
        built_fields: list[dict[str, str]] = []
        note_utf8_bytes = 0
        for payload in word_data_list:
            built = self._build_note(payload, intended_stored_files)
            fields, tags, content_bytes = self._validated_note_content(built.note)
            built_notes.append({"fields": fields, "tags": tags})
            built_fields.append(fields)
            note_utf8_bytes += content_bytes
            if note_utf8_bytes > _MAX_CREATE_CALL_NOTE_UTF8_BYTES:
                _protocol_error(
                    "create_call_too_large",
                    "The create call exceeds its built-note UTF-8 limit",
                )

        # Materialize the exact longest valid field representation, rather
        # than estimating from content bytes. This preserves JSON escaping in
        # the original content (notably NUL, quote, and backslash) and lets the
        # canonical envelope encoder prove the real callback ceiling. A valid
        # 1024-byte filename can consist entirely of apostrophes; html.escape
        # expands each to the six-byte ``&#x27;`` entity, which is the maximum
        # permitted expansion under the filename validator.
        longest_provider_filename = "'" * _MAX_MEDIA_FILENAME_UTF8_BYTES
        longest_escaped_filename = html_escape(longest_provider_filename, quote=True)
        longest_picture_field = f'<img src="{longest_escaped_filename}">'
        longest_sound_field = f"[sound:{'x' * _MAX_MEDIA_FILENAME_UTF8_BYTES}]"
        worst_fields = [dict(fields) for fields in built_fields]
        for payload_index, refs in enumerate(card_note_refs):
            fields = built_fields[payload_index]
            worst = worst_fields[payload_index]
            for note_key, filename in refs:
                field_name = self.config.anki_fields.get(note_key, "")
                if not field_name:
                    continue
                if note_key == "picture":
                    current_value = f'<img src="{html_escape(filename)}">'
                    worst_value = longest_picture_field
                else:
                    current_value = f"[sound:{filename}]"
                    worst_value = longest_sound_field
                if fields.get(field_name) == current_value:
                    worst[field_name] = worst_value
                    note_binding_sources[payload_index].add(("card", filename))

        for payload_index, payload in enumerate(word_data_list):
            html_fields = (
                ("definition", payload.definition),
                (
                    "glossary",
                    payload.extra_fields.get("glossary") if payload.extra_fields else None,
                ),
            )
            for note_key, html_field in html_fields:
                field_name = self.config.anki_fields.get(note_key, "")
                if (
                    not isinstance(html_field, str)
                    or not field_name
                    or built_fields[payload_index].get(field_name) != html_field
                ):
                    continue
                sources = _extract_dict_media_srcs(html_field)
                for source in sources:
                    _expect_media_basename(
                        source,
                        context="create-call dictionary media filename",
                        code="invalid_note",
                    )
                    media_refs += 1
                    if media_refs > _MAX_CREATE_CALL_MEDIA_REFS:
                        _protocol_error(
                            "create_call_too_large",
                            "The create call contains too many media references",
                        )
                    if source not in dictionary_source_paths:
                        dictionary_sources.append(source)
                        dictionary_source_paths[source] = (
                            None
                            if source in self._dict_media_uploaded
                            else _resolve_dict_media_path(source, self.config.dicts_root)
                        )

                rewritable_sources = {
                    source
                    for source in sources
                    if dictionary_source_paths[source] is not None or source in self._dict_media_actual_names
                }
                if rewritable_sources:
                    worst_fields[payload_index][field_name] = self._rewrite_dictionary_html(
                        html_field,
                        dict.fromkeys(rewritable_sources, longest_provider_filename),
                    )
                    note_binding_sources[payload_index].update(("dictionary", source) for source in rewritable_sources)

        planned_dictionary_paths = {
            source: path
            for source, path in dictionary_source_paths.items()
            if path is not None and source not in self._dict_media_uploaded
        }
        canonical_dictionary_sources = set(planned_dictionary_paths) | (
            set(dictionary_sources) & self._dict_media_actual_names.keys()
        )
        pending_reservations = self._pending_dictionary_media_reservations(
            dictionary_sources,
            set(planned_dictionary_paths),
        )

        worst_note_utf8_bytes = 0
        pending_notes: list[_PendingNote] = []
        seen_outgoing: set[str] = set()
        skipped_outgoing_notes: list[_PendingNote] = []
        binding_ids: dict[tuple[str, str], str] = {}
        for source_index, (payload, built_note, fields) in enumerate(
            zip(
                word_data_list,
                built_notes,
                worst_fields,
                strict=True,
            )
        ):
            worst_note = {
                "fields": fields,
                "tags": list(built_note["tags"]),
            }
            preflight_bindings: tuple[tuple[str, str], ...] = tuple(
                (
                    binding_ids.setdefault(
                        source,
                        f"asset_{len(binding_ids):032x}",
                    ),
                    longest_provider_filename,
                )
                for source in sorted(note_binding_sources[source_index])
            )
            first_field = built_note["fields"].get(self._verified_field_names[0])
            _, _, worst_content_bytes = self._validated_note_content(worst_note, preflight_bindings)
            worst_note_utf8_bytes += worst_content_bytes
            if worst_note_utf8_bytes > _MAX_CREATE_CALL_NOTE_UTF8_BYTES:
                _protocol_error(
                    "create_call_too_large",
                    "The create call may exceed its built-note UTF-8 limit after media storage",
                )
            pending = self._prepare_note(
                payload,
                built_note,
                source_index,
                wire_note=worst_note,
                canonical_first_field=(
                    self._canonical_dictionary_first_field_identity(
                        first_field,
                        canonical_dictionary_sources,
                    )
                    if isinstance(first_field, str)
                    else None
                ),
                preflight_media_bindings=preflight_bindings,
            )
            # One card per word: two words of one subtitle line share a first field when the
            # sentence comes first, and each still gets its card.
            if pending.word_key in seen_outgoing:
                skipped_outgoing_notes.append(pending)
                continue
            if pending.word_key:
                seen_outgoing.add(pending.word_key)
            pending_notes.append(pending)

        # This is the same block planner used for provider submission. Byte
        # sizing uses exact worst-case wire notes; block identity additionally
        # canonicalizes HTML-equivalent spellings of one rewritable dictionary
        # source without merging distinct exact provider candidates.
        self._chunk_pending_notes(pending_notes)

        for logical_name, path in card_media_paths:
            account_path(path, purpose="card", logical_name=logical_name)
        for logical_name, path in planned_dictionary_paths.items():
            account_path(path, purpose="dictionary", logical_name=logical_name)

        return _CreatePreflightPlan(
            planned_dictionary_paths,
            tuple(dictionary_sources),
            pending_reservations,
            tuple(pending_notes),
            tuple(skipped_outgoing_notes),
            source_utf8_bytes=source_utf8_bytes,
            note_utf8_bytes=max(note_utf8_bytes, worst_note_utf8_bytes),
            media_bytes=media_bytes,
            media_refs=media_refs,
        )

    def _plan_create_sub_calls(self, word_data_list: Sequence[Any]) -> list[_CreateSubCall]:
        """Plan the call as one sub-call, or skip over-limit notes and split the rest.

        Desktop's AnkiConnect path has no per-note or per-call byte ceiling, so
        an oversized glossary costs only its own card and a large selection is
        just more batches. When the whole call breaks a v1 size ceiling, each
        note is preflighted alone. A note over a size limit on its own is
        skipped; any other error still fails the call before a write. If no
        note fits, the first size error is raised, since a config-wide limit
        (tags, field names) breaks every note. The rest are packed into
        consecutive sub-calls whose summed single-note budgets fit; that sum
        never undercounts, because the call-level accounting only dedupes
        shared media. Count ceilings do not split: the source-item cap equals
        the curation cap, and Kotlin caps distinct stored assets per run.
        """

        try:
            plan = self._preflight_create_call(word_data_list)
        except BridgeProtocolError as error:
            if error.code not in _SIZE_LIMIT_ERROR_CODES or len(word_data_list) > _MAX_CREATE_CALL_SOURCE_ITEMS:
                raise
        else:
            return [_CreateSubCall(tuple(word_data_list), tuple(range(len(word_data_list))), plan)]

        fitting: list[tuple[int, Any, _CreatePreflightPlan]] = []
        first_skip: BridgeProtocolError | None = None
        for index, payload in enumerate(word_data_list):
            try:
                alone = self._preflight_create_call([payload])
            except BridgeProtocolError as error:
                if error.code not in _SIZE_LIMIT_ERROR_CODES:
                    raise
                first_skip = first_skip or error
                continue
            fitting.append((index, payload, alone))
        if first_skip is not None and not fitting:
            raise first_skip
        if sum(alone.media_refs for _, _, alone in fitting) > _MAX_CREATE_CALL_MEDIA_REFS:
            _protocol_error(
                "create_call_too_large",
                "The create call contains too many media references",
            )
        if first_skip is not None:
            logger.warning(
                "Anki create skipped %d of %d note(s) over a size limit outcome=skip",
                len(word_data_list) - len(fitting),
                len(word_data_list),
                exc_info=first_skip,
            )

        budgets = (
            _MAX_CREATE_CALL_SOURCE_UTF8_BYTES,
            _MAX_CREATE_CALL_NOTE_UTF8_BYTES,
            _MAX_CREATE_CALL_MEDIA_BYTES,
        )
        sub_calls: list[_CreateSubCall] = []
        current: list[tuple[int, Any]] = []
        totals = (0, 0, 0)
        for index, payload, alone in fitting:
            sizes = (alone.source_utf8_bytes, alone.note_utf8_bytes, alone.media_bytes)
            grown = tuple(total + size for total, size in zip(totals, sizes, strict=True))
            if current and any(value > budget for value, budget in zip(grown, budgets, strict=True)):
                sub_calls.append(
                    _CreateSubCall(
                        tuple(item for _, item in current),
                        tuple(position for position, _ in current),
                    )
                )
                current, grown = [], sizes
            current.append((index, payload))
            totals = grown
        sub_calls.append(
            _CreateSubCall(
                tuple(item for _, item in current),
                tuple(position for position, _ in current),
            )
        )
        return sub_calls

    @staticmethod
    def _duplicate_identity(fields: Mapping[str, str], first_field_name: str) -> tuple[str, str]:
        """Return one validated desktop-normalized duplicate identity."""

        first_field = fields.get(first_field_name)
        if not isinstance(first_field, str):
            _protocol_error(
                "invalid_note",
                f"The verified first field {first_field_name!r} is missing",
            )
        first_field_bytes = len(
            _strict_utf8_bytes(
                first_field,
                context="Verified Anki first field",
                code="invalid_note",
            )
        )
        from anki_miner.services.anki_note_builder import _strip_for_dedup

        key = _strip_for_dedup(first_field)
        if not key:
            _protocol_error(
                "invalid_note",
                "The verified Anki first field has an invalid duplicate identity",
            )
        # A size limit, not an invalid note: a sentence-first note type can carry
        # a paragraph here, and that must cost only its own card (AU-028).
        if (
            len(key) > _MAX_DUPLICATE_KEY_CHARS
            or len(first_field) > _MAX_DUPLICATE_FIRST_FIELD_CHARS
            or first_field_bytes > _MAX_RAW_FIRST_FIELD_UTF8_BYTES
        ):
            _protocol_error("note_too_large", "The verified Anki first field is too large")
        return key, first_field

    def _prepare_note(
        self,
        payload: Any,
        note: Mapping[str, Any],
        source_index: int,
        *,
        wire_note: Mapping[str, Any] | None = None,
        canonical_first_field: tuple[tuple[str, str], ...] | None = None,
        card_media_bindings: Sequence[_MediaAcknowledgement] = (),
        preflight_media_bindings: Sequence[tuple[str, str]] | None = None,
    ) -> _PendingNote:
        """Validate one built note before any duplicate/provider side effect."""

        if self._verified_field_names is None:
            _protocol_error("invalid_note", "The Anki target must be verified first")
        first_field_name = self._verified_field_names[0]
        fields, tags, _ = self._validated_note_content(note)
        media_bindings = (
            tuple(preflight_media_bindings)
            if preflight_media_bindings is not None
            else self._materialized_media_bindings(fields, card_media_bindings)
        )
        fields, tags, content_utf8_bytes = self._validated_note_content(note, media_bindings)
        key, first_field = self._duplicate_identity(fields, first_field_name)
        from anki_miner.services.anki_note_builder import _strip_for_dedup

        word_key = (
            _strip_for_dedup(fields.get(self.config.anki_fields["word"], "")) if self._checks_word_itself() else key
        )

        wire_key: str | None = None
        wire_first_field: str | None = None
        if wire_note is not None:
            fields, tags, content_utf8_bytes = self._validated_note_content(wire_note, media_bindings)
            wire_key, wire_first_field = self._duplicate_identity(fields, first_field_name)
        preflight_block_identity = (
            (wire_key if wire_key is not None else key, canonical_first_field)
            if canonical_first_field is not None
            else None
        )
        return _PendingNote(
            payload=payload,
            note={"fields": fields, "tags": tags},
            key=key,
            first_field=first_field,
            content_utf8_bytes=content_utf8_bytes,
            source_index=source_index,
            word_key=word_key,
            media_bindings=media_bindings,
            wire_key=wire_key,
            wire_first_field=wire_first_field,
            preflight_block_identity=preflight_block_identity,
        )

    @staticmethod
    def _create_limits() -> dict[str, int]:
        return {
            "maxNotes": _BATCH_SIZE,
            "maxFieldsPerNote": _MAX_NOTE_FIELDS,
            "maxCardsPerNote": _MAX_CARDS_PER_NOTE,
            "maxFieldNameUtf8Bytes": _MAX_FIELD_NAME_UTF8_BYTES,
            "maxFieldValueUtf8Bytes": _MAX_FIELD_VALUE_UTF8_BYTES,
            "maxTagsPerNote": _MAX_NOTE_TAGS,
            "maxTagUtf8Bytes": _MAX_TAG_UTF8_BYTES,
            "maxTagsUtf8BytesPerNote": _MAX_NOTE_TAGS_UTF8_BYTES,
            "maxNoteContentUtf8Bytes": _MAX_NOTE_CONTENT_UTF8_BYTES,
            "maxTotalContentUtf8Bytes": _MAX_CREATE_CONTENT_UTF8_BYTES,
            "maxMediaBindingsPerNote": _MAX_MEDIA_BINDINGS_PER_NOTE,
            "maxMediaBindingsTotal": _MAX_MEDIA_BINDINGS_TOTAL,
            "maxEnvelopeUtf8Bytes": _MAX_CREATE_ENVELOPE_UTF8_BYTES,
        }

    def _ignore_suspended_cards(self) -> bool:
        return bool(self.config.ignore_suspended_cards)

    def _excluded_deck_admission(self) -> bool:
        """Desktop ``AnkiService._scan_is_narrowed``: notes are admitted against the known words.

        Excluded decks and ignored suspended cards both leave notes out of the scan that Anki's
        duplicate rule still sees; ``allow_duplicate_cards`` already lets every note past that rule.
        """
        return bool(
            (self.config.excluded_decks or self._ignore_suspended_cards()) and not self.config.allow_duplicate_cards
        )

    def _checks_word_itself(self) -> bool:
        """Desktop ``AnkiService._checks_word_itself``: duplicates are judged on the word field.

        Anki keys duplicates on a note type's first field only. With the word mapped to a later
        field (a sentence-first note type), Anki would compare sentences: the second word mined
        from one subtitle line would be refused, and a word already carded would pass. Such a
        run adds with ``allowDuplicates`` and checks the word field itself (``_word_field_forms``).
        """
        return (
            self._verified_field_names is not None and self._verified_field_names[0] != self.config.anki_fields["word"]
        )

    def _admit_against_excluded_decks(
        self, pending_notes: Sequence[_PendingNote], seen: set[str]
    ) -> tuple[tuple[_PendingNote, ...], tuple[_PendingNote, ...]]:
        """Desktop ``AnkiService._admit_against_excluded_decks``: admitted notes and the refused ones.

        A note is refused when its folded front is already known outside the
        excluded decks, or another note of this call took it first. ``seen``
        holds the fronts earlier sub-calls of this call took or refused, and is
        updated in place. Kotlin then creates every admitted note even if an
        excluded deck holds the same front. The known words authorise that, so
        an unreadable scan raises rather than degrading.
        """

        existing = self.get_existing_vocabulary(allow_degraded=False)
        admitted: list[_PendingNote] = []
        refused: list[_PendingNote] = []
        for pending in pending_notes:
            key = self._dedup_key(pending.word_key)
            if not (key and (key in existing or key in seen)):
                admitted.append(pending)
            else:
                refused.append(pending)
            if key:
                seen.add(key)
        return tuple(admitted), tuple(refused)

    def _create_duplicate_scope(self) -> dict[str, Any]:
        snapshot_limits = {
            "maxNoteIdsPerCandidate": _MAX_DUPLICATE_HITS_PER_CANDIDATE,
            "maxTotalNoteIds": _MAX_DUPLICATE_TOTAL_HITS,
        }
        kind = "allowDuplicates" if self._excluded_deck_admission() or self._checks_word_itself() else "collection"
        return {"kind": kind, "limits": snapshot_limits}

    @staticmethod
    def _wire_note(pending: _PendingNote, client_id: str, occurrence: int) -> dict[str, Any]:
        return {
            "clientNoteId": client_id,
            "fields": dict(pending.note["fields"]),
            "tags": list(pending.note["tags"]),
            "mediaBindings": [
                {"assetId": asset_id, "actualFilename": actual_filename}
                for asset_id, actual_filename in pending.media_bindings
            ],
            "duplicateCandidate": {
                "key": pending.wire_key or pending.key,
                "firstField": pending.wire_first_field or pending.first_field,
                "occurrence": occurrence,
            },
        }

    def _create_request_payload(
        self,
        notes: Sequence[_PendingNote],
        baseline_token: str,
        client_ids: Sequence[str],
        occurrences: Sequence[int],
    ) -> dict[str, Any]:
        if self._verified_field_names is None:
            _protocol_error("invalid_note", "The Anki target must be verified first")
        if sum(len(note.media_bindings) for note in notes) > _MAX_MEDIA_BINDINGS_TOTAL:
            _protocol_error(
                "note_batch_too_large",
                "Create-note callback exceeds its media-binding limit",
            )
        return {
            "deckName": self.config.anki_deck_name,
            "modelName": self.config.anki_note_type,
            "firstFieldName": self._verified_field_names[0],
            "baselineToken": baseline_token,
            "duplicateScope": self._create_duplicate_scope(),
            "limits": self._create_limits(),
            "notes": [
                self._wire_note(note, client_id, occurrence)
                for note, client_id, occurrence in zip(notes, client_ids, occurrences, strict=True)
            ],
        }

    def _create_envelope_utf8_bytes(self, notes: Sequence[_PendingNote]) -> int:
        client_ids = [f"note_{index:032x}" for index in range(len(notes))]
        # A create submission may be any increasing subset of the 0..99 probe
        # occurrences. The largest values maximize canonical JSON digit count;
        # sizing with them is therefore the exact worst envelope for this note
        # count, including sparse duplicate-filtered submissions.
        occurrences = list(range(_BATCH_SIZE - len(notes), _BATCH_SIZE))
        payload = self._create_request_payload(
            notes,
            _PLACEHOLDER_BASELINE_TOKEN,
            client_ids,
            occurrences,
        )
        envelope = encode_message(
            "anki.createnotes.request",
            {
                **payload,
                "runId": self._callbacks.run_id,
                "requestId": _PLACEHOLDER_REQUEST_ID,
            },
        )
        return len(
            _strict_utf8_bytes(
                envelope,
                context="createNotes request envelope",
                code="invalid_note",
            )
        )

    def _create_batch_fits(self, notes: Sequence[_PendingNote]) -> bool:
        return bool(notes) and (
            len(notes) <= _BATCH_SIZE
            and sum(len(note.media_bindings) for note in notes) <= _MAX_MEDIA_BINDINGS_TOTAL
            and sum(note.content_utf8_bytes for note in notes) <= _MAX_CREATE_CONTENT_UTF8_BYTES
            and self._create_envelope_utf8_bytes(notes) <= _MAX_CREATE_ENVELOPE_UTF8_BYTES
        )

    def _chunk_pending_notes(self, notes: Sequence[_PendingNote]) -> list[list[_PendingNote]]:
        """Pack exact-size callbacks without splitting repeated identities.

        A repeated first field stays in one callback so Kotlin's collection-scope duplicate read
        sees it. A run that judges the word itself (``_checks_word_itself``) creates under
        allowDuplicates with no such read, and the words of one subtitle line share their
        sentence there, so each note is its own block.
        """

        if not notes:
            return []
        identities: list[object] = (
            list(range(len(notes)))
            if self._checks_word_itself()
            else [note.preflight_block_identity or (note.key, note.first_field) for note in notes]
        )
        last_occurrence = {identity: index for index, identity in enumerate(identities)}
        blocks: list[list[_PendingNote]] = []
        start = 0
        while start < len(notes):
            end = last_occurrence[identities[start]]
            cursor = start
            while cursor <= end:
                end = max(end, last_occurrence[identities[cursor]])
                cursor += 1
            blocks.append(list(notes[start : end + 1]))
            start = end + 1

        chunks: list[list[_PendingNote]] = []
        current: list[_PendingNote] = []
        for block in blocks:
            if not self._create_batch_fits(block):
                _protocol_error(
                    "note_batch_too_large",
                    "Repeated duplicate candidates cannot fit one safe callback",
                )
            candidate = [*current, *block]
            if current and not self._create_batch_fits(candidate):
                chunks.append(current)
                current = block
            else:
                current = candidate
        if current:
            chunks.append(current)
        return chunks

    def _duplicate_first_fields(self, candidates: Sequence[tuple[str, str]]) -> tuple[list[_DuplicateProbeResult], str]:
        if not candidates:
            _protocol_error("invalid_note", "Duplicate candidates must not be empty")
        if self._verified_field_names is None:
            _protocol_error("invalid_note", "The Anki target must be verified first")
        from anki_miner.services.anki_note_builder import _strip_for_dedup

        candidate_list = list(candidates)
        if (
            len(candidate_list) > _BATCH_SIZE
            or any(
                not isinstance(key, str) or not key or len(key) > _MAX_DUPLICATE_KEY_CHARS for key, _ in candidate_list
            )
            or any(
                not isinstance(first_field, str)
                or len(first_field) > _MAX_DUPLICATE_FIRST_FIELD_CHARS
                or _strip_for_dedup(first_field) != key
                for key, first_field in candidate_list
            )
        ):
            _protocol_error(
                "invalid_note",
                "Duplicate candidates must be normalized, non-empty, and bounded",
            )
        # Provider identity includes the exact first-field checksum. Collapse only
        # identical wire probes, then restore their position-aligned decisions.
        unique_candidates = list(dict.fromkeys(candidate_list))
        candidate_indexes = {candidate: index for index, candidate in enumerate(unique_candidates)}
        invalidated_token = self._outstanding_baseline_token
        scope = {
            "kind": "duplicates",
            "modelName": self.config.anki_note_type,
            "firstFieldName": self._verified_field_names[0],
            "candidates": [{"key": key, "firstField": first_field} for key, first_field in unique_candidates],
            "occurrences": [candidate_indexes[candidate] for candidate in candidate_list],
            # Kotlin atomically discards this abandoned all-duplicate
            # snapshot before retaining the replacement. A run therefore has
            # at most one outstanding baseline even across repeated calls.
            "invalidateBaselineToken": invalidated_token,
            "limits": {
                "maxHitsPerCandidate": _MAX_DUPLICATE_HITS_PER_CANDIDATE,
                "maxTotalHits": _MAX_DUPLICATE_TOTAL_HITS,
                "maxItemUtf8Bytes": _MAX_RAW_FIRST_FIELD_UTF8_BYTES,
                "maxTotalUtf8Bytes": _MAX_DUPLICATE_HITS_UTF8_BYTES,
            },
        }
        try:
            payload = self._callbacks.scan_first_fields({"scope": scope})
        except AnkiCallbackError as error:
            _raise_callback_error(error)
        try:
            return self._parse_duplicate_first_fields_result(
                payload,
                candidate_list=candidate_list,
                unique_candidates=unique_candidates,
                invalidated_token=invalidated_token,
            )
        except Exception:
            self._callbacks.mark_response_failure()
            raise

    def _parse_duplicate_first_fields_result(
        self,
        payload: dict[str, Any],
        *,
        candidate_list: Sequence[tuple[str, str]],
        unique_candidates: Sequence[tuple[str, str]],
        invalidated_token: str | None,
    ) -> tuple[list[_DuplicateProbeResult], str]:
        from anki_miner.services.anki_note_builder import _strip_for_dedup

        result = _expect_exact_keys(
            payload,
            {"runId", "requestId", "rawFirstFieldHits", "baselineToken"},
            context="duplicate lookup result",
        )
        baseline_token = _expect_string(
            result["baselineToken"],
            context="duplicate lookup baselineToken",
            nonempty=True,
        )
        if _BASELINE_TOKEN_RE.fullmatch(baseline_token) is None or baseline_token == invalidated_token:
            _protocol_error(
                "invalid_anki_response",
                "Duplicate lookup baselineToken is malformed or reused",
            )
        raw_buckets = result["rawFirstFieldHits"]
        if not isinstance(raw_buckets, list) or len(raw_buckets) != len(unique_candidates):
            _protocol_error(
                "invalid_anki_response",
                "Duplicate lookup raw fields must align with candidates",
            )
        total_hits = 0
        total_utf8_bytes = 0
        probe_results: list[_DuplicateProbeResult] = []
        for index, ((key, _), bucket) in enumerate(zip(unique_candidates, raw_buckets, strict=True)):
            if not isinstance(bucket, list) or len(bucket) > (_MAX_DUPLICATE_HITS_PER_CANDIDATE):
                _protocol_error(
                    "invalid_anki_response",
                    f"Duplicate lookup raw field bucket {index} is invalid",
                )
            total_hits += len(bucket)
            if total_hits > _MAX_DUPLICATE_TOTAL_HITS:
                _protocol_error(
                    "invalid_anki_response",
                    "Duplicate lookup returned too many raw fields",
                )
            normalized_match = False
            note_ids: set[int] = set()
            for raw_index, raw_hit in enumerate(bucket):
                row = _expect_exact_keys(
                    raw_hit,
                    {"noteId", "firstField"},
                    context=f"duplicate raw field {index}:{raw_index}",
                )
                note_id = _expect_positive_int(row["noteId"], context=f"duplicate noteId {index}:{raw_index}")
                if note_id in note_ids:
                    _protocol_error(
                        "invalid_anki_response",
                        f"Duplicate raw field bucket {index} repeats a note ID",
                    )
                note_ids.add(note_id)
                raw_value = row["firstField"]
                if not isinstance(raw_value, str):
                    _protocol_error(
                        "invalid_anki_response",
                        f"Duplicate raw field {index}:{raw_index} must be a string",
                    )
                raw_bytes = len(
                    _strict_utf8_bytes(
                        raw_value,
                        context=f"Duplicate raw field {index}:{raw_index}",
                        code="invalid_anki_response",
                    )
                )
                if raw_bytes > _MAX_RAW_FIRST_FIELD_UTF8_BYTES:
                    _protocol_error(
                        "invalid_anki_response",
                        f"Duplicate raw field {index}:{raw_index} is too large",
                    )
                total_utf8_bytes += raw_bytes
                if total_utf8_bytes > _MAX_DUPLICATE_HITS_UTF8_BYTES:
                    _protocol_error(
                        "invalid_anki_response",
                        "Duplicate lookup raw fields exceed the UTF-8 budget",
                    )
                if _strip_for_dedup(raw_value) == key:
                    normalized_match = True
            probe_results.append(_DuplicateProbeResult(is_duplicate=normalized_match, occurrence=-1))
        results_by_candidate = dict(zip(unique_candidates, probe_results, strict=True))
        self._outstanding_baseline_token = baseline_token
        return (
            [
                _DuplicateProbeResult(
                    is_duplicate=results_by_candidate[candidate].is_duplicate,
                    occurrence=occurrence,
                )
                for occurrence, candidate in enumerate(candidate_list)
            ],
            baseline_token,
        )

    def _parse_create_notes_result(
        self, payload: dict[str, Any], client_ids: Sequence[str]
    ) -> tuple[list[int | None], list[bool], list[bool], AnkiCallbackError | None]:
        result = _expect_exact_keys(
            payload,
            {"runId", "requestId", "results", "error"},
            context="createNotes result",
        )
        rows = result["results"]
        if not isinstance(rows, list) or len(rows) != len(client_ids):
            _protocol_error(
                "invalid_anki_response",
                "createNotes results must align with requested notes",
            )

        note_ids: list[int | None] = []
        successful: list[bool] = []
        # Per row: True where the provider found the note a duplicate.
        duplicates: list[bool] = []
        saw_terminal_failure = False
        saw_not_attempted = False
        saw_uncertain = False
        saw_committed_failure = False
        created_ids: set[int] = set()
        for index, (row_value, expected_id) in enumerate(zip(rows, client_ids, strict=True)):
            if not isinstance(row_value, dict):
                _protocol_error("invalid_anki_response", f"createNotes result {index} is invalid")
            status = row_value.get("status")
            if saw_not_attempted and status != "notAttempted":
                _protocol_error(
                    "invalid_anki_response",
                    "notAttempted createNotes rows must form a strict suffix",
                )
            if saw_terminal_failure and status != "notAttempted":
                _protocol_error(
                    "invalid_anki_response",
                    "A failed createNotes row must end provider attempts",
                )
            if status == "created":
                row = _expect_exact_keys(
                    row_value,
                    {"clientNoteId", "status", "noteId"},
                    context=f"createNotes result {index}",
                )
                note_id = _expect_positive_int(row["noteId"], context=f"noteId {index}")
                if note_id in created_ids:
                    _protocol_error(
                        "invalid_anki_response",
                        "createNotes returned duplicate note IDs",
                    )
                created_ids.add(note_id)
                note_ids.append(note_id)
                successful.append(True)
            elif status == "duplicate":
                row = _expect_exact_keys(
                    row_value,
                    {"clientNoteId", "status"},
                    context=f"createNotes result {index}",
                )
                note_ids.append(None)
                successful.append(False)
            elif status == "failed":
                row = _expect_exact_keys(
                    row_value,
                    {"clientNoteId", "status"},
                    context=f"createNotes result {index}",
                )
                note_ids.append(None)
                successful.append(False)
                saw_terminal_failure = True
            elif status == "committedFailed":
                row = _expect_exact_keys(
                    row_value,
                    {"clientNoteId", "status", "noteId"},
                    context=f"createNotes result {index}",
                )
                note_id = _expect_positive_int(row["noteId"], context=f"noteId {index}")
                if note_id in created_ids:
                    _protocol_error(
                        "invalid_anki_response",
                        "createNotes returned duplicate note IDs",
                    )
                created_ids.add(note_id)
                note_ids.append(note_id)
                successful.append(False)
                saw_terminal_failure = True
                saw_committed_failure = True
            elif status == "uncertain":
                row = _expect_exact_keys(
                    row_value,
                    {"clientNoteId", "status"},
                    context=f"createNotes result {index}",
                )
                note_ids.append(None)
                successful.append(False)
                saw_terminal_failure = True
                saw_uncertain = True
            elif status == "notAttempted":
                row = _expect_exact_keys(
                    row_value,
                    {"clientNoteId", "status"},
                    context=f"createNotes result {index}",
                )
                note_ids.append(None)
                successful.append(False)
                saw_not_attempted = True
            else:
                _protocol_error(
                    "invalid_anki_response",
                    f"createNotes result {index} status is invalid",
                )
            if row.get("clientNoteId") != expected_id:
                _protocol_error(
                    "mismatched_callback_response",
                    "createNotes results are not request-aligned",
                )
            duplicates.append(status == "duplicate")

        raw_error = result["error"]
        error = None if raw_error is None else _expect_error_detail(raw_error, operation="createNotes")
        if saw_not_attempted and not saw_terminal_failure:
            _protocol_error(
                "invalid_anki_response",
                "notAttempted createNotes rows require a preceding terminal carrier",
            )
        if saw_terminal_failure and error is None:
            _protocol_error(
                "invalid_anki_response",
                "terminal createNotes rows require a top-level error",
            )
        if error is not None and not saw_terminal_failure:
            _protocol_error(
                "invalid_anki_response",
                "createNotes top-level error requires a row-local terminal carrier",
            )
        if error is not None:
            if saw_uncertain and (error.code != "post_commit_uncertain" or error.retryable):
                _protocol_error(
                    "invalid_anki_response",
                    "An uncertain write requires a non-retryable post-commit error",
                )
            if error.code == "post_commit_uncertain" and not (saw_uncertain or saw_committed_failure):
                _protocol_error(
                    "invalid_anki_response",
                    "A post-commit create error requires a row-local carrier",
                )
            if saw_committed_failure and (error.code == "cancelled" or error.retryable):
                _protocol_error(
                    "invalid_anki_response",
                    "A known post-commit failure must be non-retryable",
                )
            if created_ids and error.retryable:
                _protocol_error(
                    "invalid_anki_response",
                    "A partial write cannot be declared safely retryable",
                )
        return note_ids, successful, duplicates, error

    def _create_note_batch(
        self,
        notes: Sequence[_PendingNote],
        baseline_token: str,
        occurrences: Sequence[int],
    ) -> tuple[list[int | None], list[bool], list[bool], AnkiCallbackError | None]:
        if not notes or len(notes) > _BATCH_SIZE:
            _protocol_error(
                "invalid_note",
                "Create-note batches must contain between 1 and 100 notes",
            )
        if _BASELINE_TOKEN_RE.fullmatch(baseline_token) is None or baseline_token != self._outstanding_baseline_token:
            _protocol_error("invalid_note", "Create-note duplicate baseline token is invalid")
        if (
            len(occurrences) != len(notes)
            or any(type(value) is not int or value < 0 for value in occurrences)
            or list(occurrences) != sorted(set(occurrences))
        ):
            _protocol_error("invalid_note", "Create-note duplicate occurrences are invalid")
        if not self._create_batch_fits(notes):
            _protocol_error("note_batch_too_large", "Create-note callback exceeds its byte limit")
        client_ids = [f"note_{uuid4().hex}" for _ in notes]
        request_payload = self._create_request_payload(notes, baseline_token, client_ids, occurrences)
        actual_envelope = encode_message(
            "anki.createnotes.request",
            {
                **request_payload,
                "runId": self._callbacks.run_id,
                "requestId": _PLACEHOLDER_REQUEST_ID,
            },
        )
        actual_envelope_bytes = len(
            _strict_utf8_bytes(
                actual_envelope,
                context="createNotes request envelope",
                code="invalid_note",
            )
        )
        if actual_envelope_bytes > _MAX_CREATE_ENVELOPE_UTF8_BYTES:
            _protocol_error("note_batch_too_large", "Create-note callback exceeds its byte limit")
        self._raise_if_cancelled("createNotes")
        # Initiating createNotes consumes the sole outstanding capability.
        # Kotlin enforces the same one-use transition before any insert.
        self._outstanding_baseline_token = None
        # From here until a VALIDATED response is parsed the honest answer is
        # "cannot tell": a dead provider or an unreadable reply is
        # indistinguishable from notes that were written and whose reply was
        # lost. Only the validated reply below downgrades this again, and only
        # to what held BEFORE this batch, so an all-duplicate batch cannot erase
        # an earlier batch's confirmed write.
        from anki_miner.models import AnkiWriteState

        state_before_request = self.anki_write_state
        self.anki_write_state = AnkiWriteState.NOTE_WRITE_UNCERTAIN
        try:
            payload = self._callbacks.create_notes(request_payload)
        except AnkiCallbackError as error:
            if error.code == "post_commit_uncertain":
                self._reject_callback_error(error)
                _protocol_error(
                    "invalid_anki_response",
                    "Post-commit uncertainty requires an aligned createNotes result",
                )
            self._accept_callback_error(error)
            _raise_callback_error(error)
        try:
            outcome = self._parse_create_notes_result(payload, client_ids)
        except Exception:
            self._reject_terminal_payload(payload)
            raise
        self._accept_terminal_payload(payload)
        if any(note_id is not None for note_id in outcome[0]):
            self.anki_write_state = AnkiWriteState.NOTE_WRITE_CONFIRMED
        elif any(row["status"] == "uncertain" for row in payload["results"]):
            # The aligned response proves which request became uncertain, not
            # that no provider write occurred. Keep the pre-dispatch state.
            self.anki_write_state = AnkiWriteState.NOTE_WRITE_UNCERTAIN
        else:
            self.anki_write_state = state_before_request
        return outcome

    def create_cards_batch(self, word_data_list: list[Any], progress_callback: Any | None = None) -> list[int]:
        """Create cards in desktop-compatible batches and preserve partial state.

        Returns the ordered created note ids, matching the desktop service: the
        processor takes ``len(...)`` of this as the card count and stamps the ids
        onto the result, so returning a count would break both.
        """

        if not word_data_list:
            self.last_created_note_ids = []
            self.last_created_mined_forms = []
            self.last_created_lemmas = []
            self.last_skipped_duplicates = 0
            self.last_media_store_failures = 0
            self.last_not_created = {}
            return []

        self.last_created_note_ids = []
        self.last_created_mined_forms = []
        self.last_created_lemmas = []
        self.last_skipped_duplicates = 0
        self.last_media_store_failures = 0
        self.last_not_created = {}
        # Desktop deliberately renders HTTP(S) glossary images. Android strips
        # every auto-loading image except a renderer-marked private dictionary
        # asset before any note identity, media scan, or provider mutation.
        word_data_list = self._sanitize_dictionary_payloads(word_data_list)
        word_data_list = self._strip_source_prefix(word_data_list)
        sub_calls = self._plan_create_sub_calls(word_data_list)

        all_created_ids: list[int] = []
        created_word_keys: list[str] = []
        created_mined_forms: list[str] = []
        created_lemmas: list[str] = []
        skipped_duplicates = 0
        total_created = 0
        bold_used = 0
        bold_fallback = 0

        if progress_callback:
            progress_callback.on_start(len(word_data_list), "Creating Anki cards")

        allow_duplicates = self._excluded_deck_admission()
        own_check = self._checks_word_itself()
        # The word-field forms already carded, read once per call and only when the word is not the
        # first field; a word let through joins them for the rest of the call.
        carded_word_forms: set[str] | None = None
        # Call-wide, so a later sub-call neither re-admits a front an earlier
        # one took nor retries a dictionary asset whose store already failed.
        admitted_keys: set[str] = set()
        failed_dictionary_sources: set[str] = set()

        # Desktop's not_created, plus the notes a sub-call split skipped over a size limit.
        planned = {id(payload) for sub_call in sub_calls for payload in sub_call.payloads}
        not_created: dict[str, str] = {}

        def record_not_created(payloads: Iterable[Any], state: str) -> None:
            for payload in payloads:
                if mined_form := _payload_mined_form(payload):
                    not_created[mined_form] = state

        record_not_created((payload for payload in word_data_list if id(payload) not in planned), "refused")
        # The payloads of a createNotes request no validated answer has come back for.
        in_flight: list[Any] = []

        def probe_survivors(
            notes: Sequence[_PendingNote],
            probes: Sequence[_DuplicateProbeResult],
            *,
            words_judged: bool = False,
        ) -> list[tuple[_PendingNote, int]]:
            """The notes the duplicate probe admits, with their occurrences; the rest are duplicates.

            Under the narrowed admission a probed duplicate still passes when the known-words scan
            vouched for it. A front outside the language's script (vi ``mua``) never reaches that
            scan, so its absence there proves nothing and Anki's duplicate rule decides (desktop
            5e0ff6a6d). With the word off the first field that rule is the word field's
            (``_checks_word_itself``): the probe only fetched the baseline Kotlin creates against.
            ``words_judged`` re-probes notes whose word an earlier probe already judged.
            """
            nonlocal carded_word_forms
            survivors: list[tuple[_PendingNote, int]] = []
            for pending, probe in zip(notes, probes, strict=True):
                key = self._dedup_key(pending.word_key)
                vouched = bool(allow_duplicates and key and self._is_target_script(key))
                if not own_check:
                    duplicate = probe.is_duplicate and not vouched
                elif vouched or words_judged or not key:
                    duplicate = False
                else:
                    if carded_word_forms is None:
                        carded_word_forms = self._word_field_forms()
                    duplicate = key in carded_word_forms
                    carded_word_forms.add(key)
                if not duplicate:
                    survivors.append((pending, probe.occurrence))
                else:
                    record_not_created([pending.payload], "duplicate")
            return survivors

        try:
            progress_reported = 0
            for sub_call in sub_calls:
                # Each sub-call keeps the preflight's all-or-nothing contract
                # for its own media and notes.
                preflight_plan = (
                    sub_call.plan if sub_call.plan is not None else self._preflight_create_call(sub_call.payloads)
                )
                skipped_duplicates += len(preflight_plan.skipped_outgoing_notes)
                record_not_created((pending.payload for pending in preflight_plan.skipped_outgoing_notes), "duplicate")
                pending_notes = preflight_plan.pending_notes
                if allow_duplicates:
                    pending_notes, refused = self._admit_against_excluded_decks(pending_notes, admitted_keys)
                    skipped_duplicates += len(refused)
                    record_not_created((pending.payload for pending in refused), "duplicate")

                callback_batches = self._chunk_pending_notes(pending_notes)
                # Outgoing duplicates were removed by structural preflight. Hash
                # the remaining call graph once to retain the cross-batch content
                # and provider-namespace proof, but do not store any asset yet.
                survivor_payloads = [pending.payload for pending in pending_notes]
                survivor_plan = self._preflight_create_call(survivor_payloads)
                media_work_budget = _MediaWorkBudget()
                prepared_card_media = self._prepare_card_media(
                    survivor_payloads,
                    media_work_budget,
                )
                prepared_dictionary_media = self._prepare_dictionary_media(
                    survivor_plan,
                    media_work_budget,
                )
                all_prepared_assets = [
                    *prepared_card_media.assets,
                    *prepared_dictionary_media.assets,
                ]
                self._validate_asset_provider_namespaces(
                    all_prepared_assets,
                    additional_reservations=(survivor_plan.pending_media_name_reservations),
                )
                self._raise_if_cancelled("createNotes")
                # Commit reservations only after every survivor digest and the
                # combined card/dictionary namespace proof has succeeded.
                self._reserved_media_name_owners.update(survivor_plan.pending_media_name_reservations)

                handled_card_originals: set[str] = set()
                stored_card_filenames: set[str] = set()
                card_bindings_by_media_identity: dict[int, tuple[_MediaAcknowledgement, ...]] = {}
                handled_dictionary_sources: set[str] = set()

                for original_batch in callback_batches:
                    self._raise_if_cancelled("createNotes")
                    duplicate_probes, baseline_token = self._duplicate_first_fields(
                        [(pending.key, pending.first_field) for pending in original_batch]
                    )
                    submissions = probe_survivors(original_batch, duplicate_probes)
                    skipped_duplicates += len(original_batch) - len(submissions)

                    if submissions:
                        submit_templates = [pending for pending, _ in submissions]
                        occurrences = [occurrence for _, occurrence in submissions]
                        batch_payloads = self._sanitize_dictionary_payloads(
                            [pending.payload for pending in submit_templates],
                            failed_dictionary_sources,
                        )
                        batch_plan = self._preflight_create_call(batch_payloads)
                        submitted_media_ids = {id(pending.payload.media) for pending in submit_templates}
                        needed_card_originals = {
                            original
                            for original, refs in prepared_card_media.refs.items()
                            if any(id(ref.media) in submitted_media_ids for ref in refs)
                        }
                        new_card_originals = needed_card_originals - handled_card_originals
                        selected_card_assets = tuple(
                            asset
                            for asset in prepared_card_media.assets
                            if prepared_card_media.originals_by_id[asset.asset_id] in new_card_originals
                        )
                        selected_card_asset_ids = {asset.asset_id for asset in selected_card_assets}
                        selected_card_media = _PreparedCardMedia(
                            selected_card_assets,
                            {
                                asset_id: original
                                for asset_id, original in prepared_card_media.originals_by_id.items()
                                if asset_id in selected_card_asset_ids
                            },
                            {original: prepared_card_media.refs[original] for original in new_card_originals},
                        )
                        stored_card_batch = self._store_prepared_card_media(selected_card_media)
                        handled_card_originals.update(new_card_originals)
                        stored_card_filenames.update(stored_card_batch.filenames)
                        for identity, bindings in stored_card_batch.bindings_by_media_identity.items():
                            existing = card_bindings_by_media_identity.get(identity, ())
                            card_bindings_by_media_identity[identity] = (
                                *existing,
                                *(
                                    binding
                                    for binding in bindings
                                    if all(prior.asset_id != binding.asset_id for prior in existing)
                                ),
                            )

                        needed_dictionary_sources = set(batch_plan.dictionary_media_sources)
                        new_dictionary_sources = needed_dictionary_sources - handled_dictionary_sources
                        selected_dictionary_sources_by_id = {
                            asset_id: source
                            for asset_id, source in prepared_dictionary_media.sources_by_id.items()
                            if source in new_dictionary_sources
                        }
                        selected_dictionary_asset_ids = set(selected_dictionary_sources_by_id)
                        selected_dictionary_media = _PreparedDictionaryMedia(
                            tuple(
                                asset
                                for asset in prepared_dictionary_media.assets
                                if asset.asset_id in selected_dictionary_asset_ids
                            ),
                            selected_dictionary_sources_by_id,
                            frozenset(prepared_dictionary_media.confirmed_missing_sources & new_dictionary_sources),
                            frozenset(prepared_dictionary_media.unavailable_sources & new_dictionary_sources),
                        )
                        stored_dictionary_batch = self._store_prepared_dictionary_media(
                            batch_payloads,
                            selected_dictionary_media,
                        )
                        handled_dictionary_sources.update(new_dictionary_sources)
                        failed_dictionary_sources.update(stored_dictionary_batch.failed_sources)

                        submit_notes: list[_PendingNote] = []
                        identity_changed = False
                        for template, item in zip(
                            submit_templates,
                            stored_dictionary_batch.payloads,
                            strict=True,
                        ):
                            built = self._build_note(item, stored_card_filenames)
                            if built.used_precomputed_bold:
                                bold_used += 1
                            if built.used_bold_fallback:
                                bold_fallback += 1
                            pending = self._prepare_note(
                                item,
                                built.note,
                                template.source_index,
                                card_media_bindings=(
                                    card_bindings_by_media_identity.get(
                                        id(item.media),
                                        (),
                                    )
                                ),
                            )
                            if pending.key != template.key or pending.first_field != template.first_field:
                                identity_changed = True
                            submit_notes.append(pending)

                        if identity_changed:
                            # A nonstandard target may put rewritten dictionary
                            # HTML in its first field. Its provider identity is not
                            # stable until storage returns the actual filename.
                            duplicate_probes, baseline_token = self._duplicate_first_fields(
                                [(pending.key, pending.first_field) for pending in submit_notes]
                            )
                            rewritten_submissions = probe_survivors(submit_notes, duplicate_probes, words_judged=True)
                            skipped_duplicates += len(submit_notes) - len(rewritten_submissions)
                            submit_notes = [pending for pending, _occurrence in rewritten_submissions]
                            occurrences = [occurrence for _pending, occurrence in rewritten_submissions]

                        if submit_notes:
                            # Uncertain until an answer is validated: desktop's in_flight.
                            in_flight = [pending.payload for pending in submit_notes]
                            note_ids, successful, duplicate_rows, partial_error = self._create_note_batch(
                                submit_notes,
                                baseline_token,
                                occurrences,
                            )
                            skipped_duplicates += sum(duplicate_rows)
                            repeated_created_ids = set(all_created_ids).intersection(
                                note_id for note_id in note_ids if note_id is not None
                            )
                            if repeated_created_ids:
                                self._callbacks.mark_response_failure()
                                _protocol_error(
                                    "invalid_anki_response",
                                    "createNotes reused a note ID from an earlier batch",
                                )
                            in_flight = []
                            for pending, was_successful, duplicate in zip(
                                submit_notes, successful, duplicate_rows, strict=True
                            ):
                                if not was_successful:
                                    record_not_created([pending.payload], "duplicate" if duplicate else "refused")
                            total_created += sum(successful)
                            all_created_ids.extend(note_id for note_id in note_ids if note_id is not None)
                            confirmed_notes = [
                                pending
                                for pending, was_successful in zip(
                                    submit_notes,
                                    successful,
                                    strict=True,
                                )
                                if was_successful
                            ]
                            created_word_keys.extend(pending.word_key for pending in confirmed_notes)
                            # The payload's mined_form, not the first field: the
                            # first field is the rendered Expression, and the engine
                            # keys the known-word database on the mined form.
                            for pending in confirmed_notes:
                                word = getattr(pending.payload, "word", None)
                                mined_form = getattr(word, "mined_form", "")
                                if mined_form:
                                    created_mined_forms.append(mined_form)
                                    created_lemmas.append(getattr(word, "lemma", ""))
                            if partial_error is not None:
                                _raise_callback_error(partial_error)

                    # source_index counts within this sub-call; progress counts the call.
                    processed_through = sub_call.source_indices[original_batch[-1].source_index] + 1
                    while progress_callback and progress_reported + _BATCH_SIZE <= processed_through:
                        progress_reported += _BATCH_SIZE
                        progress_callback.on_progress(
                            progress_reported,
                            f"Cards created: {total_created}/{len(word_data_list)}",
                        )

            if progress_callback and progress_reported < len(word_data_list):
                progress_callback.on_progress(
                    len(word_data_list),
                    f"Cards created: {total_created}/{len(word_data_list)}",
                )
            if progress_callback:
                progress_callback.on_complete()
        except AnkiOperationCancelled:
            if not all_created_ids:
                raise
            # Desktop AnkiService.create_cards_batch breaks out of its batch
            # loop when Stop lands after a commit: it returns the committed
            # IDs and skips on_complete. _phase5 then appends CANCELLED_ERROR
            # and records the created words as known, so the run ends
            # cancelled with its cards. A stop before any write still escapes
            # as the bridge-only BaseException.
            self._request_cancellation()
        finally:
            record_not_created(in_flight, "uncertain")
            self.last_not_created = not_created
            self.last_created_note_ids = all_created_ids
            self.last_created_mined_forms = created_mined_forms
            self.last_created_lemmas = created_lemmas
            self.last_skipped_duplicates = skipped_duplicates
            if self._existing_vocab_cache is not None:
                for word_key in created_word_keys:
                    key = self._dedup_key(word_key)
                    if key and self._is_target_script(key):
                        self._existing_vocab_cache.add(key)

        if skipped_duplicates:
            logger.info(
                "%d note(s) were not created (likely already in your collection).",
                skipped_duplicates,
            )
        if self.config.bold_target_in_sentence and word_data_list:
            logger.info(
                "bold_target_in_sentence=on: precomputed bold used on %d/%d cards (escape fallback: %d)",
                bold_used,
                len(word_data_list),
                bold_fallback,
            )
        return list(all_created_ids)


# Concise injection name for callers which do not care about the transport.
AnkiAdapter = AndroidAnkiAdapter
