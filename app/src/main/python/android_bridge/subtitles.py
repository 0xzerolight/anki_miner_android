"""Raw subtitle cue extraction for the S4 curator player and timing workbench.

Two callers, one op:
- During curation: ``runId`` names the parked run; its registered config parses
  the run's own subtitle copy, so cue times land on the same (offset-shifted)
  timeline as the ``CurationSentence`` payload. No offset math in Kotlin.
  The run's opening/ending chapters are left out as well: Kotlin previews
  line expansion on this list and sends back counts, which the run applies to
  its own filtered cues.
- Pre-run workbench: ``runId`` is null; a default config with the offset forced
  to 0.0 yields unshifted times and Kotlin applies the candidate offset itself.
  The optional ``language`` (absent = ja) picks that config's mining language:
  the cues are cleaned by a parser built like that language's run would build it.
  With a ``runId`` the run's own language decides, and a ``language`` that
  disagrees with it is refused.

The parser's ``__init__`` builds the shared tagger, which requires
``tokenizer.configure`` to have run this process; the pre-run caller does that
first. ``parse_raw_entries`` itself never tokenizes. Construction is isolated
from parsing so a construction ``RuntimeError`` maps to the tokenizer code and
nothing else does.
"""

from __future__ import annotations

import logging
import re
from collections.abc import Callable, Iterator, Mapping
from pathlib import Path

from .languages import (
    JAPANESE,
    base_config,
    config_language,
    payload_language,
    profile_parser,
    release_other_taggers,
)
from .protocol import BridgeProtocolError, encode_message

logger = logging.getLogger(__name__)

_RUN_ID_RE = re.compile(r"^run_[0-9a-f]{32}$")
ALLOWED_SUFFIXES = {".ass", ".lrc", ".srt", ".ssa", ".vtt"}
MAX_SUBTITLE_BYTES = 32 * 1024 * 1024  # matches SafJobFileOwner's staging cap
MAX_CUES = 20_000
MAX_RESULT_UTF8_BYTES = 2 * 1024 * 1024
_SRT_TIMESTAMP_RE = re.compile(r"(\d{1,2}):(\d{1,2}):(\d{1,2})[.,](\d{1,3})")
_VTT_TIMESTAMP_RE = re.compile(r"(\d{0,4}:)?(\d{2}):(\d{2})\.(\d{2,3})")


def _fail(code: str, message: str) -> BridgeProtocolError:
    return BridgeProtocolError(code, message)


def _detect_cue_format(path: Path, encoding: str) -> str:
    with path.open("r", encoding=encoding) as subtitle:
        fragment = subtitle.read(10_000)
    from anki_miner.services.lrc_format import register_lrc_format
    from pysubs2.exceptions import FormatAutodetectionError
    from pysubs2.formats import autodetect_format

    # pysubs2 knows .lrc only once this runs, and the preflight can be the first
    # engine subtitle code a process runs.
    register_lrc_format()
    try:
        cue_format = autodetect_format(fragment)
    except FormatAutodetectionError:
        # A UTF-8 BOM hides WEBVTT from the sniffer; the engine's _load_subs
        # goes by the extension then, so the cue view does too.
        if path.suffix.lower() != ".vtt":
            raise
        cue_format = "vtt"
    if cue_format not in {"ass", "lrc", "srt", "ssa", "vtt"}:
        raise ValueError(f"Unsupported subtitle content format: {cue_format}")
    return cue_format


def _iter_subrip_cues(path: Path, encoding: str, cue_format: str) -> Iterator[tuple[str, bool]]:
    timestamp_re = _VTT_TIMESTAMP_RE if cue_format == "vtt" else _SRT_TIMESTAMP_RE
    following_lines: list[str] | None = None
    buffered_utf8_bytes = 0

    with path.open("r", encoding=encoding) as subtitle:
        for line in subtitle:
            if len(timestamp_re.findall(line)) == 2:
                if following_lines is not None:
                    text = "".join(following_lines).strip()
                    yield re.sub(r"\n+ *\d+ *$", "", text), False
                following_lines = []
                buffered_utf8_bytes = 0
            elif following_lines is not None:
                buffered_utf8_bytes += len(line.encode("utf-8"))
                if buffered_utf8_bytes > MAX_RESULT_UTF8_BYTES:
                    raise _fail("subtitle_cues_too_large", "Cue text exceeds the transport bound")
                following_lines.append(line)

    if following_lines is not None:
        text = "".join(following_lines).strip()
        yield re.sub(r"\n+ *\d+ *$", "", text), False


def _iter_substation_cues(path: Path, encoding: str) -> Iterator[tuple[str, bool]]:
    with path.open("r", encoding=encoding) as subtitle:
        for line in subtitle:
            stripped = line.strip()
            if not (stripped.startswith("Dialogue:") or stripped.startswith("Comment:")):
                continue
            event_type, rest = stripped.split(":", 1)
            fields = rest.strip().split(",", 9)
            text = fields[9] if len(fields) == 10 else ""
            yield text, event_type == "Comment"


def _iter_lrc_cues(path: Path, encoding: str) -> Iterator[tuple[str, bool]]:
    from anki_miner.services.lrc_format import parse_lrc

    for _start, _end, text in parse_lrc(path.read_text(encoding=encoding)):
        yield text, False


def _iter_raw_cues(path: Path, encoding: str) -> Iterator[tuple[str, bool]]:
    cue_format = _detect_cue_format(path, encoding)
    if cue_format in {"ass", "ssa"}:
        yield from _iter_substation_cues(path, encoding)
    elif cue_format == "lrc":
        yield from _iter_lrc_cues(path, encoding)
    else:
        yield from _iter_subrip_cues(path, encoding, cue_format)


def _scan_cue_budgets(
    path: Path,
    encoding: str,
    cue_text_size: Callable[[str, int], int] | None = None,
) -> None:
    cue_text_bytes = 0
    for cue_count, (raw_text, is_comment) in enumerate(_iter_raw_cues(path, encoding), 1):
        if cue_count > MAX_CUES:
            raise _fail("subtitle_cues_too_large", f"Subtitle has more than {MAX_CUES} cues")

        if cue_text_size is None:
            cue_text_bytes += len(raw_text.encode("utf-8"))
        elif not is_comment:
            cue_text_bytes += cue_text_size(raw_text, MAX_RESULT_UTF8_BYTES - cue_text_bytes)
        if cue_text_bytes > MAX_RESULT_UTF8_BYTES:
            raise _fail("subtitle_cues_too_large", "Cue text exceeds the transport bound")


def _preflight_cue_budgets(path: Path) -> str:
    utf8_failure: UnicodeDecodeError
    try:
        _scan_cue_budgets(path, "utf-8")
        return "utf-8"
    except UnicodeDecodeError as error:
        utf8_failure = error

    try:
        _scan_cue_budgets(path, "cp932")
        return "cp932"
    except UnicodeDecodeError:
        from anki_miner.utils.subtitle_encoding import _detect_encoding, _read_head

        # The detector takes the engine's own bounded head, not a path: handed
        # a path it raised TypeError, so every subtitle that was neither UTF-8
        # nor cp932 (a UTF-16 or EUC-JP file) failed to show its cues.
        encoding = _detect_encoding(_read_head(path))
        if encoding is not None:
            try:
                _scan_cue_budgets(path, encoding)
                return encoding
            except (LookupError, UnicodeDecodeError):
                # instrumentation: intentionally silent — rejected detector encoding preserves the original UTF-8 failure
                pass
        raise utf8_failure from None


def _filtered_utf8_size(
    pattern: re.Pattern[str],
    replacement: str,
    text: str,
    max_bytes: int,
) -> int:
    total = 0
    seen_text = False
    pending_space = False

    def count_chunk(chunk: str) -> None:
        nonlocal pending_space, seen_text, total
        for char in chunk:
            if char.isspace():
                pending_space = seen_text
                continue
            if pending_space:
                total += 1
                pending_space = False
            total += len(char.encode("utf-8"))
            seen_text = True
            if total > max_bytes:
                raise _fail("subtitle_cues_too_large", "Cue text exceeds the transport bound")

    cursor = 0
    for match in pattern.finditer(text):
        count_chunk(text[cursor : match.start()])
        max_group_chars = max(
            (end - start for start, end in (match.span(group) for group in range(pattern.groups + 1)) if start >= 0),
            default=0,
        )
        expansion_bound = 4 * (len(replacement) + replacement.count("\\") * max_group_chars)
        if expansion_bound > MAX_RESULT_UTF8_BYTES:
            raise _fail("subtitle_cues_too_large", "Cue text exceeds the transport bound")
        count_chunk(match.expand(replacement))
        cursor = match.end()
    count_chunk(text[cursor:])
    return total


def _cleaned_cue_utf8_size(
    parser: object,
    config: object,
    raw_text: str,
    max_bytes: int,
) -> int:
    from anki_miner.services import subtitle_parser

    # The engine's _clean_line_text passes the parser's normaliser and cue-line
    # gate; both are None for ja, whose call keeps its pre-transition shape.
    seams = (
        {}
        if config_language(config) == JAPANESE
        else {"normalize": parser.normalize, "has_target_script": parser.has_target_script}
    )
    cleaned = subtitle_parser.clean_subtitle_text(raw_text, **seams)
    pattern = getattr(parser, "_filter_pattern", None)
    if pattern is None:
        size = len(cleaned.encode("utf-8"))
        if size > max_bytes:
            raise _fail("subtitle_cues_too_large", "Cue text exceeds the transport bound")
        return size
    return _filtered_utf8_size(
        pattern,
        config.subtitle_regex_replacement,
        cleaned,
        max_bytes,
    )


def get_cues(payload: Mapping[str, object]) -> str:
    if set(payload) - {"language"} != {"runId", "subtitlePath"}:
        raise _fail(
            "invalid_subtitle_cues_request",
            "Expected payload fields: ['runId', 'subtitlePath'] and an optional 'language'",
        )
    run_id = payload["runId"]
    if run_id is not None and (not isinstance(run_id, str) or not _RUN_ID_RE.fullmatch(run_id)):
        raise _fail("invalid_subtitle_cues_request", "runId must be null or an opaque run ID")
    raw_path = payload["subtitlePath"]
    if not isinstance(raw_path, str) or not raw_path:
        raise _fail("invalid_subtitle_cues_request", "subtitlePath must be a non-empty string")
    path = Path(raw_path)
    if not path.is_absolute():
        raise _fail("invalid_subtitle_cues_request", "subtitlePath must be absolute")
    if path.suffix.lower() not in ALLOWED_SUFFIXES:
        raise _fail("invalid_subtitle_cues_request", f"Unsupported subtitle suffix: {path.suffix!r}")

    language = payload_language(payload)
    config = _resolve_config(run_id, language)
    if "language" in payload and config_language(config) != language:
        raise _fail("invalid_subtitle_cues_request", "language does not match the run's mining language")

    try:
        if path.stat().st_size > MAX_SUBTITLE_BYTES:
            raise _fail("subtitle_cues_too_large", "Subtitle file exceeds the staging cap")
    except OSError as error:
        raise _fail("subtitle_cues_parse_failed", "The subtitle file could not be read") from error

    try:
        encoding = _preflight_cue_budgets(path)
    except BridgeProtocolError:
        raise
    except Exception as error:
        logger.warning("Subtitle cue preflight failed: %s", error, exc_info=error)
        raise _fail("subtitle_cues_parse_failed", "The subtitle file could not be read") from error

    release_other_taggers(config_language(config))
    # Construction isolated: only THIS RuntimeError means "tokenizer unconfigured".
    try:
        parser = _build_parser(config)
    except RuntimeError as error:
        raise _fail("subtitle_cues_tokenizer_unconfigured", "Tokenizer backend is not configured") from error

    try:
        _scan_cue_budgets(
            path,
            encoding,
            lambda raw_text, max_bytes: _cleaned_cue_utf8_size(
                parser,
                config,
                raw_text,
                max_bytes,
            ),
        )
    except BridgeProtocolError:
        raise
    except Exception as error:
        logger.warning("Subtitle cue transform preflight failed: %s", error, exc_info=error)
        raise _fail("subtitle_cues_parse_failed", "The subtitle file could not be read") from error

    try:
        if run_id is not None:
            _skip_op_ed_chapters(parser, config, run_id, path)
        entries = parser.parse_raw_entries(path)
    except BridgeProtocolError:
        raise
    except Exception as error:
        logger.warning("Subtitle cue parse failed: %s", error, exc_info=error)
        raise _fail("subtitle_cues_parse_failed", "The subtitle file could not be parsed") from error

    if len(entries) > MAX_CUES:
        raise _fail("subtitle_cues_too_large", f"Subtitle has more than {MAX_CUES} cues")
    cues = [{"start": start, "end": end, "text": text} for start, end, text in entries]
    total = sum(len(cue["text"].encode("utf-8")) for cue in cues)
    if total > MAX_RESULT_UTF8_BYTES:
        raise _fail("subtitle_cues_too_large", "Cue text exceeds the transport bound")
    return encode_message(
        "subtitle.cues.result",
        {"runId": run_id, "subtitlePath": raw_path, "cues": cues},
    )


def _resolve_config(run_id: str | None, language: str = JAPANESE) -> object:
    if run_id is None:
        from dataclasses import replace

        return replace(base_config(language), subtitle_offset=0.0)
    from .definitions import get_run_config

    config = get_run_config(run_id)
    if config is None:
        raise _fail("subtitle_cues_run_unknown", "No active run owns this subtitle")
    return config


def _skip_op_ed_chapters(parser: object, config: object, run_id: str, path: Path) -> None:
    """Give *parser* the ranges the run's own parser got (``_register_op_ed_chapters``)."""
    from .definitions import get_run_video_path

    video_path = get_run_video_path(run_id)
    if video_path is None or config.skip_opening_ending is not True:
        return
    from anki_miner.services.subtitle_cleaner import op_ed_skip_ranges
    from anki_miner.utils.ffmpeg_resolver import resolve_ffprobe

    ranges = op_ed_skip_ranges(video_path, resolve_ffprobe(config))
    parser.set_skip_ranges(path, ranges, offset=config.subtitle_offset)


def _build_parser(config: object):
    return profile_parser(config)
