"""Business logic services for Anki Miner.

Android divergence: ``ValidationService`` is not re-exported. Desktop's
validation service imports ``anki_miner.utils.ytdlp_resolver`` at module top,
and yt-dlp is cut from Android, so the import-closure gate rejects it. Nothing
on Android calls the service — this package re-export was its only path into
the vendored closure, so dropping it keeps ~300 lines of unreachable desktop
code out of the APK instead of shadowing the whole module to delete one import.
``ValidationResult`` itself lives in ``anki_miner.models.processing`` and is
unaffected. Upstream made the export lazy rather than eager, which does not
help here: the closure gate follows function-scoped imports too, so the
``__getattr__`` branch, the ``TYPE_CHECKING`` import and the ``__all__`` entry
are all dropped.
"""

from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from .anki_service import AnkiService
    from .definition_service import DefinitionService
    from .dictionary.providers import IndexedDictProvider
    from .media_extractor import MediaExtractorService
    from .shortcut_service import ShortcutResult, ShortcutService
    from .stats_service import StatsService
    from .subtitle_parser import SubtitleParserService
    from .word_filter import WordFilterService


def __getattr__(name: str) -> object:
    # API setup imports the pack installers. Load the mining stack only
    # when a caller asks for one of its services.
    if name == "AnkiService":
        from .anki_service import AnkiService

        return AnkiService
    if name == "DefinitionService":
        from .definition_service import DefinitionService

        return DefinitionService
    if name == "IndexedDictProvider":
        from .dictionary.providers import IndexedDictProvider

        return IndexedDictProvider
    if name == "MediaExtractorService":
        from .media_extractor import MediaExtractorService

        return MediaExtractorService
    if name == "ShortcutResult":
        from .shortcut_service import ShortcutResult

        return ShortcutResult
    if name == "ShortcutService":
        from .shortcut_service import ShortcutService

        return ShortcutService
    if name == "StatsService":
        from .stats_service import StatsService

        return StatsService
    if name == "SubtitleParserService":
        from .subtitle_parser import SubtitleParserService

        return SubtitleParserService
    if name == "WordFilterService":
        from .word_filter import WordFilterService

        return WordFilterService
    raise AttributeError(name)


def __dir__() -> list[str]:
    return sorted(set(globals()) | set(__all__))


__all__ = [
    "SubtitleParserService",
    "WordFilterService",
    "MediaExtractorService",
    "DefinitionService",
    "AnkiService",
    "StatsService",
    "IndexedDictProvider",
    "ShortcutService",
    "ShortcutResult",
]
