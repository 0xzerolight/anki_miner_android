"""Guard the Kotlin mirror of the engine's own configuration defaults.

``EngineDefaults.kt`` restates a slice of ``AnkiMinerConfig`` so the settings screen can show the
value a blank field inherits. That display is only trustworthy while the two agree: a stale mirror
replaces an honest blank with a confidently wrong number, and an ``engine.lock`` bump that moves a
dataclass default is exactly when it would go stale.

Both sides are read with ``ast``/text parsing rather than imported, so this runs in the secretless
host job without the engine's runtime dependencies.
"""

from __future__ import annotations

import ast
import re
import unittest
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[3]
CONFIG_PY = REPO_ROOT / "app/src/main/python/anki_miner/config/config.py"
DEFAULTS_KT = (
    REPO_ROOT
    / "app/src/main/kotlin/com/ankiminer/android/data/settings/EngineDefaults.kt"
)
MEDIA_WORKERS_KT = REPO_ROOT / "app/src/main/kotlin/com/ankiminer/android/data/settings/MediaWorkers.kt"

# Kotlin constant -> engine dataclass field. Every entry is checked in both directions:
# a missing Kotlin constant and a missing engine field both fail.
MIRRORED_FIELDS = {
    "DECK_NAME": "anki_deck_name",
    "TAGS": "anki_tags",
    "AUDIO_PADDING_SECONDS": "audio_padding",
    "SCREENSHOT_OFFSET_SECONDS": "screenshot_offset",
    "SUBTITLE_OFFSET_SECONDS": "subtitle_offset",
    "AUDIO_BITRATE_KBPS": "audio_bitrate",
    "AUDIO_FORMAT": "audio_format",
    "ANIMATED_SCREENSHOTS_ENABLED": "screenshot_animated",
    "ANIMATED_SCREENSHOT_MATCH_AUDIO": "screenshot_animated_match_audio",
    "ANIMATED_SCREENSHOT_DURATION_SECONDS": "screenshot_animated_clip_duration",
    "ANIMATED_SCREENSHOT_QUALITY": "screenshot_animated_quality",
    "ANIMATED_SCREENSHOT_FPS": "screenshot_animated_fps",
    "ANIMATED_SCREENSHOT_HEIGHT": "screenshot_animated_height",
    "SUBTITLE_REGEX_FILTER": "subtitle_regex_filter",
    "SUBTITLE_REGEX_REPLACEMENT": "subtitle_regex_replacement",
    "USE_SUBTITLE_REGEX_FILTER": "use_subtitle_regex_filter",
    "USE_KNOWN_WORDS_DATABASE": "use_known_words_db",
    "USE_BLACKLIST": "use_blacklist",
    "USE_WHITELIST": "use_whitelist",
    "EXCLUDE_HIRAGANA_ONLY": "exclude_hiragana_only_words",
    "EXCLUDE_KATAKANA_ONLY": "exclude_katakana_only_words",
    "BOLD_TARGET_IN_SENTENCE": "bold_target_in_sentence",
    "DEDUPLICATE_SENTENCES": "deduplicate_sentences",
    "USE_I_PLUS_ONE_FILTER": "use_i_plus_one_filter",
    "SENTENCE_RULE_MAX_UNKNOWN": "sentence_rule_max_unknown",
    "MAX_SENTENCE_DURATION_SECONDS": "max_sentence_duration_seconds",
    "MAX_SENTENCE_CHARACTERS": "max_sentence_chars",
    "MAX_FREQUENCY_RANK": "max_frequency_rank",
    "MIN_FREQUENCY_RANK": "min_frequency_rank",
    "FREQUENCY_KEEP_UNRANKED": "frequency_keep_unranked",
    "KNOWN_WORDS_MATCH_KANA_VARIANTS": "known_words_match_kana_variants",
    "STRICT_CARD_ORDER": "strict_card_order",
    "MERGE_INCOMPLETE_CUES": "merge_incomplete_cues",
    "READING_MINIMUM_OCCURRENCE": "reading_min_occurrence",
    "PITCH_CATEGORY_FORMAT": "pitch_category_format",
    "PICK_BEST_SENTENCE": "pick_best_sentence",
    "SKIP_OPENING_ENDING": "skip_opening_ending",
    "NORMALIZE_AUDIO_LOUDNESS": "normalize_audio_loudness",
    "CROP_MANGA_TO_TEXT": "crop_manga_to_text",
    "KNOWN_FROM_REVIEWED_CARDS": "known_from_reviewed_cards",
    "IGNORE_SUSPENDED_CARDS": "ignore_suspended_cards",
    "MINE_NUMBER_COUNTERS": "mine_number_counters",
    "MINE_GRAMMAR_POINTS": "mine_grammar_points",
    "MINE_INTERJECTIONS": "mine_interjections",
    "MINE_TE_AUXILIARIES": "mine_te_auxiliaries",
}

# Kotlin enum entry -> the wire string the engine stores. Keeps the two enum-valued mirrors
# comparable with the plain literals.
KOTLIN_ENUM_WIRE_VALUES = {
    "AudioFormat.MP3": "mp3",
    "AudioFormat.OPUS": "opus",
    "PitchCategoryFormat.JAPANESE": "jp",
    "PitchCategoryFormat.ROMAJI": "romaji",
}

_KOTLIN_CONST = re.compile(
    r"^\s*(?:const\s+)?val\s+(?P<name>[A-Z][A-Z0-9_]*)\s*:\s*\w+\s*=\s*(?P<value>.+?)\s*$",
    re.MULTILINE,
)
# ``val NAME: List<String> = listOf(...)`` whose items are raw strings: the one list-valued mirror.
_KOTLIN_STRING_LIST = re.compile(
    r"^\s*val\s+(?P<name>[A-Z][A-Z0-9_]*)\s*:\s*List<String>\s*=\s*listOf\((?P<items>.*?)\)\s*$",
    re.MULTILINE | re.DOTALL,
)
_KOTLIN_RAW_STRING = re.compile(r'"""(.*?)"""', re.DOTALL)

# Kotlin list constant -> the module-level engine constant it mirrors.
MIRRORED_LISTS = {"SUBTITLE_CLEANUP_PIECES": "SUBTITLE_CLEANUP_PIECES"}


def _engine_constants(tree: ast.Module) -> dict[str, object]:
    """The module-level constants a dataclass default names: the built-in subtitle cleanup.

    ``DEFAULT_SUBTITLE_CLEANUP_PATTERN`` is ``"|".join(SUBTITLE_CLEANUP_PIECES)``; any other shape
    fails here rather than being guessed at.
    """
    found: dict[str, object] = {}
    for node in tree.body:
        target = node.target if isinstance(node, ast.AnnAssign) else None
        if isinstance(node, ast.Assign) and len(node.targets) == 1:
            target = node.targets[0]
        if not isinstance(target, ast.Name) or node.value is None:
            continue
        if target.id == "SUBTITLE_CLEANUP_PIECES":
            found[target.id] = ast.literal_eval(node.value)
        elif target.id == "DEFAULT_SUBTITLE_CLEANUP_PATTERN":
            value = node.value
            if not (
                isinstance(value, ast.Call)
                and isinstance(value.func, ast.Attribute)
                and value.func.attr == "join"
                and isinstance(value.func.value, ast.Constant)
                and [ast.unparse(argument) for argument in value.args] == ["SUBTITLE_CLEANUP_PIECES"]
            ):
                raise AssertionError(f"DEFAULT_SUBTITLE_CLEANUP_PATTERN changed shape: {ast.unparse(value)}")
            found[target.id] = value.func.value.value.join(found["SUBTITLE_CLEANUP_PIECES"])
    return found


def _engine_defaults() -> dict[str, object]:
    """Every ``AnkiMinerConfig`` field whose default is a literal or names a resolved constant."""
    tree = ast.parse(CONFIG_PY.read_text(encoding="utf-8"))
    constants = _engine_constants(tree)
    for node in ast.walk(tree):
        if isinstance(node, ast.ClassDef) and node.name == "AnkiMinerConfig":
            found: dict[str, object] = {}
            for statement in node.body:
                if not isinstance(statement, ast.AnnAssign):
                    continue
                if not isinstance(statement.target, ast.Name) or statement.value is None:
                    continue
                if isinstance(statement.value, ast.Name) and statement.value.id in constants:
                    found[statement.target.id] = constants[statement.value.id]
                    continue
                try:
                    found[statement.target.id] = ast.literal_eval(statement.value)
                except ValueError:
                    # Non-literal defaults (field factories, computed values) are not mirrored.
                    continue
            return found
    raise AssertionError(f"AnkiMinerConfig not found in {CONFIG_PY}")


def _kotlin_defaults() -> dict[str, object]:
    """Parse the mirror's constants into comparable Python values."""
    found: dict[str, object] = {}
    for match in _KOTLIN_CONST.finditer(DEFAULTS_KT.read_text(encoding="utf-8")):
        raw = match.group("value")
        if raw in KOTLIN_ENUM_WIRE_VALUES:
            value: object = KOTLIN_ENUM_WIRE_VALUES[raw]
        elif raw in ("true", "false"):
            value = raw == "true"
        elif raw.startswith('"""') and raw.endswith('"""') and len(raw) >= 6:
            value = raw[3:-3]
        elif raw.startswith('"') and raw.endswith('"'):
            value = raw[1:-1]
        else:
            try:
                value = int(raw) if "." not in raw else float(raw)
            except ValueError:
                raise AssertionError(
                    f"{match.group('name')} = {raw!r} is not a literal this guard can compare. "
                    "Keep EngineDefaults literal, or extend KOTLIN_ENUM_WIRE_VALUES."
                ) from None
        found[match.group("name")] = value
    return found


def _kotlin_lists() -> dict[str, list[str]]:
    return {
        match.group("name"): _KOTLIN_RAW_STRING.findall(match.group("items"))
        for match in _KOTLIN_STRING_LIST.finditer(DEFAULTS_KT.read_text(encoding="utf-8"))
    }


class EngineDefaultsMirrorTests(unittest.TestCase):
    def test_every_mirrored_constant_matches_the_engine(self) -> None:
        engine = _engine_defaults()
        kotlin = _kotlin_defaults()
        mismatches = []
        for constant, field in MIRRORED_FIELDS.items():
            self.assertIn(
                constant, kotlin, f"EngineDefaults.kt is missing {constant} ({field})"
            )
            self.assertIn(
                field, engine, f"AnkiMinerConfig no longer has {field} ({constant})"
            )
            if kotlin[constant] != engine[field]:
                mismatches.append(
                    f"  {constant} = {kotlin[constant]!r} but {field} = {engine[field]!r}"
                )
        self.assertEqual(
            [],
            mismatches,
            "EngineDefaults.kt has drifted from the engine. The settings screen shows these as\n"
            "the value a blank field inherits, so a stale mirror lies to the user:\n"
            + "\n".join(mismatches),
        )

    def test_the_media_workers_cap_matches_the_engine(self) -> None:
        """max_parallel_workers has no literal default: Kotlin recomputes default_media_workers()."""
        tree = ast.parse(CONFIG_PY.read_text(encoding="utf-8"))
        engine = [
            ast.literal_eval(node.value)
            for node in tree.body
            if isinstance(node, ast.Assign)
            and [ast.unparse(target) for target in node.targets] == ["MEDIA_WORKERS_CAP"]
        ]
        kotlin = re.findall(r"const val CAP: Int = (\d+)", MEDIA_WORKERS_KT.read_text(encoding="utf-8"))
        self.assertEqual(1, len(engine), "config.py no longer defines MEDIA_WORKERS_CAP")
        self.assertEqual([str(engine[0])], kotlin)

    def test_the_earlier_cleanup_defaults_match_the_engine(self) -> None:
        """A stored earlier default reads as unset on both sides (desktop 14aaea729)."""
        tree = ast.parse(CONFIG_PY.read_text(encoding="utf-8"))
        values = [
            node.value
            for node in tree.body
            if isinstance(node, ast.AnnAssign)
            and isinstance(node.target, ast.Name)
            and node.target.id == "PREVIOUS_SUBTITLE_CLEANUP_DEFAULTS"
        ]
        self.assertEqual(1, len(values), "config.py no longer defines PREVIOUS_SUBTITLE_CLEANUP_DEFAULTS")
        # A frozenset of "|".join((...)) literals: evaluated with nothing but frozenset in scope.
        engine = eval(  # noqa: S307
            compile(ast.Expression(values[0]), str(CONFIG_PY), "eval"),
            {"__builtins__": {}, "frozenset": frozenset},
        )
        match = re.search(
            r"val PREVIOUS_SUBTITLE_REGEX_FILTERS: Set<String> =\s*setOf\((?P<items>.*?)\)\s*$",
            DEFAULTS_KT.read_text(encoding="utf-8"),
            re.MULTILINE | re.DOTALL,
        )
        self.assertIsNotNone(match, "EngineDefaults.kt is missing PREVIOUS_SUBTITLE_REGEX_FILTERS")
        kotlin = _KOTLIN_RAW_STRING.findall(match.group("items"))
        self.assertEqual(len(engine), len(kotlin))
        self.assertEqual(set(engine), set(kotlin))
        self.assertNotIn(_kotlin_defaults()["SUBTITLE_REGEX_FILTER"], engine)

    def test_the_built_in_subtitle_cleanup_matches_the_engine(self) -> None:
        """The pieces the Sentences cleanup box toggles, and the default pattern they join into."""
        constants = _engine_constants(ast.parse(CONFIG_PY.read_text(encoding="utf-8")))
        kotlin = _kotlin_lists()
        for constant, engine_name in MIRRORED_LISTS.items():
            self.assertIn(constant, kotlin, f"EngineDefaults.kt is missing {constant}")
            self.assertEqual(list(constants[engine_name]), kotlin[constant])
        self.assertEqual(
            constants["DEFAULT_SUBTITLE_CLEANUP_PATTERN"],
            _kotlin_defaults()["SUBTITLE_REGEX_FILTER"],
        )
        self.assertEqual("|".join(kotlin["SUBTITLE_CLEANUP_PIECES"]), _kotlin_defaults()["SUBTITLE_REGEX_FILTER"])

    def test_mirror_declares_nothing_the_map_does_not_cover(self) -> None:
        """A new constant must be mapped, or it is guarded by nothing."""
        unmapped = sorted(set(_kotlin_defaults()) - set(MIRRORED_FIELDS))
        self.assertEqual([], sorted(set(_kotlin_lists()) - set(MIRRORED_LISTS)))
        self.assertEqual(
            [],
            unmapped,
            f"EngineDefaults.kt declares {unmapped} with no entry in MIRRORED_FIELDS",
        )


if __name__ == "__main__":
    unittest.main()
