from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import threading
import time
import unittest
import unittest.mock

TAGGER_PATH = (
    Path(__file__).parents[3] / "app/src/main/python/anki_miner/services/tagger.py"
)


def _load_tagger():
    spec = importlib.util.spec_from_file_location(
        f"android_tagger_probe_{id(object())}", TAGGER_PATH
    )
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class TaggerOverlayTests(unittest.TestCase):
    def test_neutral_engine_closure_has_no_fugashi_dependency(self) -> None:
        manifest = json.loads(
            (TAGGER_PATH.parents[2] / ".engine-sync-manifest.json").read_text(
                encoding="utf-8"
            )
        )
        external = manifest["external_imports"]
        self.assertNotIn("fugashi", external["eager"])
        self.assertNotIn("fugashi", external["deferred"])
        self.assertEqual(
            "overlay",
            manifest["files"]["anki_miner/services/tagger.py"]["origin"],
        )

    def test_backend_is_mandatory_and_process_immutable(self) -> None:
        tagger = _load_tagger()
        with self.assertRaisesRegex(RuntimeError, "has not been configured"):
            tagger.get_shared_tagger()

        factory = lambda: object()
        tagger.configure_tagger_factory(factory)
        tagger.configure_tagger_factory(factory)
        shared = tagger.get_shared_tagger()
        self.assertIs(shared, tagger.get_shared_tagger())
        with self.assertRaisesRegex(RuntimeError, "after first use"):
            tagger.configure_tagger_factory(factory)

    def test_concurrent_first_use_builds_once_and_serializes_calls(self) -> None:
        tagger = _load_tagger()
        guard = threading.Lock()
        builds = 0
        active = 0
        maximum = 0

        class SlowTagger:
            def __call__(self, text: str) -> str:
                nonlocal active, maximum
                with guard:
                    active += 1
                    maximum = max(maximum, active)
                time.sleep(0.01)
                with guard:
                    active -= 1
                return text

        def factory() -> SlowTagger:
            nonlocal builds
            builds += 1
            return SlowTagger()

        tagger.configure_tagger_factory(factory)
        results: list[str] = []
        errors: list[BaseException] = []

        def invoke() -> None:
            try:
                results.append(tagger.get_shared_tagger()("猫"))
            except BaseException as error:
                errors.append(error)

        threads = [
            threading.Thread(
                target=invoke,
                name=f"tagger-worker-{index}",
                daemon=True,
            )
            for index in range(6)
        ]
        for thread in threads:
            thread.start()
        deadline = time.monotonic() + 2
        for thread in threads:
            thread.join(max(0.0, deadline - time.monotonic()))

        alive = [thread.name for thread in threads if thread.is_alive()]
        self.assertEqual([], alive, f"tagger workers did not stop; errors={errors!r}")
        self.assertEqual([], errors)
        self.assertEqual(1, builds)
        self.assertEqual(1, maximum)
        self.assertEqual(["猫"] * 6, sorted(results))

    def test_an_engine_without_prefetch_keeps_the_per_line_path(self) -> None:
        # Desktop 9fdd4a0a9: the parser reads can_prefetch on every LockedTagger;
        # __getattr__ must never answer it, or a backend without it raises.
        tagger = _load_tagger()
        self.assertFalse(tagger.LockedTagger(object()).can_prefetch)
        # A Mock answers every attribute on the instance, never on its class.
        self.assertFalse(tagger.LockedTagger(unittest.mock.Mock()).can_prefetch)

    def test_prefetch_and_discard_run_under_the_parse_lock(self) -> None:
        tagger = _load_tagger()
        lock = tagger.LockedTagger._parse_lock
        seen: list[tuple[str, object, bool]] = []

        class BatchEngine:
            def __call__(self, text: str) -> str:
                return text

            def prefetch(self, texts: list[str]) -> None:
                seen.append(("prefetch", list(texts), lock._is_owned()))

            def discard_prefetch(self) -> None:
                seen.append(("discard", None, lock._is_owned()))

        locked = tagger.LockedTagger(BatchEngine())
        self.assertTrue(locked.can_prefetch)
        locked.prefetch(["a", "b"])
        locked.discard_prefetch()

        self.assertEqual([("prefetch", ["a", "b"], True), ("discard", None, True)], seen)
        self.assertEqual(256, tagger.PREFETCH_BATCH)

    def test_prefetched_results_hand_out_one_result_per_occurrence(self) -> None:
        tagger = _load_tagger()
        results = tagger.PrefetchedResults()
        results.add(["a", "b", "a"], ["a1", "b1", "a2"])

        self.assertEqual("a1", results.take("a"))
        self.assertEqual("a2", results.take("a"))
        self.assertIsNone(results.take("a"))
        results.clear()
        self.assertIsNone(results.take("b"))


if __name__ == "__main__":
    unittest.main()
