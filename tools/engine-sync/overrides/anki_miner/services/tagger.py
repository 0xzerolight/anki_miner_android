"""Process-wide shared tokenizer with lazy, lock-guarded construction.

Android selects one verified tokenizer backend before any parsing starts. The
engine keeps the desktop shared-tagger contract: construction happens once and
every call is serialized through one re-entrant lock.
"""

from __future__ import annotations

import threading
from collections import deque
from collections.abc import Callable, Sequence
from typing import Any

TaggerFactory = Callable[[], Any]

_tagger_lock = threading.Lock()
_tagger_factory: TaggerFactory | None = None
_tagger: Any | None = None
_locked_tagger: "LockedTagger | None" = None

#: Lines one ``LockedTagger.prefetch`` call tags, and spaCy's ``nlp.pipe`` batch size. ``prefetch``
#: holds the one process-wide parse lock for the whole call, stalling every other tab's tagging (ja
#: included): 256 lines hold it ~0.27 s on de (~1.9 s on hu's larger model), a whole file several
#: times that, for no more speed (de, 700 lines: 0.74 s in chunks of 128 or 256, 0.83 s in 32s).
PREFETCH_BATCH = 256


class LockedTagger:
    """Thread-safe wrapper over the selected tokenizer backend."""

    _parse_lock: threading.RLock = threading.RLock()

    def __init__(self, inner: Any) -> None:
        object.__setattr__(self, "_inner", inner)

    def __call__(self, text: str, *args: Any, **kwargs: Any) -> Any:
        with self._parse_lock:
            return self._inner(text, *args, **kwargs)

    def parse(self, *args: Any, **kwargs: Any) -> Any:
        with self._parse_lock:
            return self._inner.parse(*args, **kwargs)

    @property
    def can_prefetch(self) -> bool:
        """Whether the engine tags many lines in one call (``prefetch``): spaCy and Kiwi, not fugashi.

        A property on the class, so ``__getattr__`` never answers it, and read
        off the engine's class: a ``Mock`` engine answers every attribute on the
        instance, never on its class, so a test double keeps the per-line path.
        """
        return callable(getattr(type(self._inner), "prefetch", None))

    def prefetch(self, texts: Sequence[str]) -> None:
        """Tag ``texts`` ahead in one engine call, under the parse lock; each later call of a text takes its result."""
        with self._parse_lock:
            self._inner.prefetch(texts)

    def discard_prefetch(self) -> None:
        """Drop every result ``prefetch`` made that no call has taken."""
        with self._parse_lock:
            self._inner.discard_prefetch()

    def __getattr__(self, name: str) -> Any:
        return getattr(object.__getattribute__(self, "_inner"), name)

    def __repr__(self) -> str:
        inner = object.__getattribute__(self, "_inner")
        return f"LockedTagger({inner!r})"


class PrefetchedResults:
    """An engine's results computed ahead for given texts, handed out one per call of the same text.

    Each text keeps a queue, one result per time it was given: no result is
    shared by two calls, because a call may change what it got (spaCy's
    ``relemmatise_capitalised`` rewrites a doc's lemmas). Touched only under the
    engine's ``LockedTagger`` lock.
    """

    def __init__(self) -> None:
        self._by_text: dict[str, deque[Any]] = {}

    def add(self, texts: Sequence[str], results: Any) -> None:
        """Queue each of ``results`` under the text at the same position of ``texts``."""
        for text, result in zip(texts, results, strict=True):
            self._by_text.setdefault(text, deque()).append(result)

    def take(self, text: str) -> Any | None:
        """The oldest queued result for ``text``, removed; ``None`` when none is queued."""
        queued = self._by_text.get(text)
        if not queued:
            return None
        result = queued.popleft()
        if not queued:
            del self._by_text[text]
        return result

    def clear(self) -> None:
        """Drop every queued result."""
        self._by_text.clear()


def configure_tagger_factory(factory: TaggerFactory) -> None:
    """Install the immutable Android tokenizer factory before first use."""

    if not callable(factory):
        raise TypeError("Tokenizer factory must be callable")

    global _tagger_factory
    with _tagger_lock:
        if _tagger is not None or _locked_tagger is not None:
            raise RuntimeError("Tokenizer backend was configured after first use")
        if _tagger_factory is None:
            _tagger_factory = factory
        elif _tagger_factory is not factory:
            raise RuntimeError("Tokenizer backend is already configured")


def get_shared_tagger() -> LockedTagger:
    """Return the one lock-guarded tagger built by the selected backend."""

    global _tagger, _locked_tagger
    if _locked_tagger is None:
        with _tagger_lock:
            if _locked_tagger is None:
                factory = _tagger_factory
                if factory is None:
                    raise RuntimeError(
                        "Android tokenizer backend has not been configured"
                    )
                if _tagger is None:
                    _tagger = factory()
                _locked_tagger = LockedTagger(_tagger)
    return _locked_tagger
