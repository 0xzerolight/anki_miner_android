from __future__ import annotations

import ast
import errno
import hashlib
import importlib.util
import io
import json
import shutil
import sqlite3
import stat
import tarfile
import zipfile
from dataclasses import replace
from pathlib import Path

import android_bridge.local_resources as local_resources
import android_bridge.resource_catalog as resource_catalog
import android_bridge.resources as resources
import pytest
from android_bridge import boundary
from android_bridge.protocol import BridgeProtocolError, decode_envelope, encode_message
from android_bridge.resource_catalog import (
    FrequencyResource,
    PitchResource,
    ResourceCatalog,
    UniDicResource,
    YomitanResource,
    load_resource_catalog,
    parse_catalog_json,
)
from android_bridge.unidic_resource import calculate_unidic_tree_sha256
from conftest import FakeCallbacks


def _engine_schema_version(family: str) -> int:
    storage_source = Path(resources.__file__).resolve().parents[1] / "anki_miner" / "services" / family / "storage.py"
    module = ast.parse(storage_source.read_text(encoding="utf-8"))
    schema_versions = [
        ast.literal_eval(node.value)
        for node in module.body
        if isinstance(node, ast.Assign)
        and any(isinstance(target, ast.Name) and target.id == "SCHEMA_VERSION" for target in node.targets)
    ]
    assert len(schema_versions) == 1, f"{family}/storage.py must declare exactly one SCHEMA_VERSION"
    return schema_versions[0]


@pytest.mark.parametrize(
    ("family", "bridge_constant"),
    [
        ("dictionary", "_DICTIONARY_SCHEMA_VERSION"),
        ("frequency", "_FREQUENCY_SCHEMA_VERSION"),
        ("pitch_accent", "_PITCH_SCHEMA_VERSION"),
        ("audio_packs", "_AUDIO_PACK_SCHEMA_VERSION"),
    ],
)
def test_resource_schema_versions_match_the_vendored_engine(family: str, bridge_constant: str) -> None:
    """Every registry compares on exact equality, so the bridge must too.

    A stale constant here is silent: the source stays in the chain, the engine
    refuses to load it, and mining loses the field with nothing said.
    """
    assert getattr(resources, bridge_constant) == _engine_schema_version(family)


def _catalog_unidic() -> UniDicResource:
    resource = load_resource_catalog().get("unidic-lite-1.0.8")
    assert isinstance(resource, UniDicResource)
    return resource


def _fixture_dicdir(root: Path) -> Path:
    dicdir = root / "dicdir"
    dicdir.mkdir(parents=True)
    filenames = (
        "AUTHORS",
        "BSD",
        "COPYING",
        "ChangeLog",
        "GPL",
        "INSTALL",
        "LGPL",
        "README.md",
        "char.bin",
        "dicrc",
        "left-id.def",
        "matrix.bin",
        "mecabrc",
        "rewrite.def",
        "right-id.def",
        "sys.dic",
        "unidic-mecab.pdf",
        "unk.dic",
        "version",
    )
    for index, filename in enumerate(filenames):
        (dicdir / filename).write_bytes(f"fixture-{index}:{filename}\n".encode())
    return dicdir


def _tar_bytes(
    dicdir: Path,
    *,
    additions: list[tarfile.TarInfo] | None = None,
    duplicate: str | None = None,
) -> bytes:
    output = io.BytesIO()
    prefix = "fixture-1.0/unidic_lite/dicdir"
    with tarfile.open(fileobj=output, mode="w:gz", format=tarfile.PAX_FORMAT) as archive:
        root = tarfile.TarInfo("fixture-1.0")
        root.type = tarfile.DIRTYPE
        archive.addfile(root)
        for path in sorted(dicdir.iterdir()):
            content = path.read_bytes()
            info = tarfile.TarInfo(f"{prefix}/{path.name}")
            info.size = len(content)
            archive.addfile(info, io.BytesIO(content))
            if duplicate == path.name:
                archive.addfile(info, io.BytesIO(content))
        for info in additions or []:
            content = b"extra" if info.isreg() else None
            if info.isreg():
                info.size = len(content)
            archive.addfile(info, io.BytesIO(content) if content is not None else None)
    return output.getvalue()


def _fixture_unidic_resource(dicdir: Path, archive: bytes) -> UniDicResource:
    source = _catalog_unidic()
    total = sum(path.stat().st_size for path in dicdir.iterdir())
    return replace(
        source,
        archive=replace(
            source.archive,
            size_bytes=len(archive),
            sha256=hashlib.sha256(archive).hexdigest(),
        ),
        install=replace(
            source.install,
            member_prefix="fixture-1.0/unidic_lite/dicdir/",
            tree_sha256=calculate_unidic_tree_sha256(dicdir),
            file_count=19,
            size_bytes=total,
        ),
    )


def _write(path: Path, content: bytes) -> Path:
    path.write_bytes(content)
    return path


def test_catalog_freezes_external_identity_and_attribution() -> None:
    catalog = load_resource_catalog()
    unidic = catalog.get("unidic-lite-1.0.8")
    jitendex = catalog.get("jitendex-2026.07.09.0")

    assert isinstance(unidic, UniDicResource)
    assert unidic.archive.sha256 == "db9d4572d9fdd4d00a97949d4b0741ec480ee05a7e7e2e32f547500dae27b245"
    assert unidic.archive.size_bytes == 47_356_746
    assert unidic.install.file_count == 19
    assert unidic.install.size_bytes == 260_467_176
    assert unidic.install.tree_sha256 == "bd942f1b395aa7c56fe20321dc7f021930e29107f6b2949a49f5c56caab55ea7"
    assert {notice.license for notice in unidic.attribution} == {"MIT", "BSD-3-Clause"}

    assert isinstance(jitendex, YomitanResource)
    assert jitendex.slot_id == "jitendex"
    assert jitendex.archive.sha256 == "807d911114af9d2154d270702972aafb2b6a6c2dc2400afa98db870d035c1a0b"
    assert jitendex.dictionary.title == "Jitendex.org [2026-07-09]"
    assert jitendex.dictionary.revision == "2026.07.09.0"
    assert jitendex.dictionary.member_count == 473
    assert jitendex.dictionary.uncompressed_bytes == 540_565_403
    assert jitendex.dictionary.file_bytes_limit == 16 * 1024 * 1024
    assert {notice.license for notice in jitendex.attribution} >= {
        "CC-BY-SA-4.0",
        "EDRDG-Licence",
        "CC-BY-2.0-FR",
    }


def test_catalog_freezes_local_resource_identity() -> None:
    catalog = load_resource_catalog()
    frequency = catalog.get("jpdb-v2.2-kana-2024-10-13")
    pitch = catalog.get("kanjium-pitch-8a0cdaa1")

    assert isinstance(frequency, FrequencyResource)
    assert (frequency.kind, frequency.source_id, frequency.archive.format) == ("frequency", "jpdb", "zip")
    assert frequency.archive.sha256 == "4fa06c784155ea0ea0953740b99d421296c775ee0d035cfe1ff65a40d7d3e685"
    assert frequency.archive.size_bytes == 5_996_363
    assert frequency.attribution

    assert isinstance(pitch, PitchResource)
    assert (pitch.kind, pitch.source_id, pitch.archive.format) == ("pitch", "kanjium", "tsv")
    assert pitch.archive.sha256 == "8bd0dd127dab32ceec94cb03ab1ba6b68858ea73421dfa1731af2f373deb4f20"
    assert pitch.archive.size_bytes == 3_226_405
    assert {notice.license for notice in pitch.attribution} >= {"CC-BY-SA-4.0", "EDRDG-Licence"}


def test_catalog_recommended_set_names_existing_resources_in_install_order() -> None:
    catalog = load_resource_catalog()

    assert catalog.recommended == (
        "jmdict-en-2026-07-17",
        "jpdb-v2.2-kana-2024-10-13",
        "kanjium-pitch-8a0cdaa1",
    )
    assert set(catalog.recommended) <= {resource.resource_id for resource in catalog.resources}
    assert "jitendex-2026.07.09.0" not in catalog.recommended


@pytest.mark.parametrize(
    ("mutate", "match"),
    [
        (lambda payload: payload["recommended"].append("does-not-exist"), "unknown resource"),
        (lambda payload: payload["recommended"].append(payload["recommended"][0]), "repeats"),
        (lambda payload: payload.__setitem__("recommended", ["x"] * 9), "bounded array"),
    ],
    ids=["unknown-id", "duplicate-id", "oversized"],
)
def test_catalog_parser_rejects_a_malformed_recommended_set(mutate, match: str) -> None:
    payload = load_resource_catalog().payload()
    mutate(payload)

    with pytest.raises(BridgeProtocolError, match=match):
        parse_catalog_json(json.dumps(payload))


def _local_entry(payload: dict, kind: str) -> dict:
    return next(entry for entry in payload["resources"] if entry["kind"] == kind)


def test_catalog_rejects_a_pitch_format_the_importer_cannot_take() -> None:
    """``txt`` is a legal frequency format and an illegal pitch one.

    The bridge renames the download to ``source.<format>`` and the engine
    dispatches on that suffix, so a format the importer never accepts must be
    rejected at parse rather than after the transfer.
    """

    payload = load_resource_catalog().payload()
    _local_entry(payload, "pitch")["archive"]["format"] = "txt"

    with pytest.raises(BridgeProtocolError, match="Archive format"):
        parse_catalog_json(json.dumps(payload))


def test_catalog_rejects_a_local_archive_beyond_its_importer_limit() -> None:
    payload = load_resource_catalog().payload()
    _local_entry(payload, "pitch")["archive"]["sizeBytes"] = 65 * 1024 * 1024

    with pytest.raises(BridgeProtocolError, match="importer limit"):
        parse_catalog_json(json.dumps(payload))


def test_catalog_local_formats_match_the_importer_contract() -> None:
    """A future importer change must not leave a pinnable-but-unimportable format."""

    assert resource_catalog._FREQUENCY_FORMATS == local_resources._FREQUENCY_FORMATS
    assert resource_catalog._PITCH_FORMATS == local_resources._PITCH_FORMATS


def test_catalog_parser_rejects_duplicate_keys_unknown_fields_and_mutable_urls() -> None:
    with pytest.raises(BridgeProtocolError, match="duplicate key"):
        parse_catalog_json('{"schemaVersion":2,"schemaVersion":2,"resources":[],"recommended":[]}')

    payload = load_resource_catalog().payload()
    payload["unexpected"] = True
    with pytest.raises(BridgeProtocolError, match="exactly"):
        parse_catalog_json(json.dumps(payload))

    payload.pop("unexpected")
    payload["resources"][0]["archive"]["url"] = "http://example.invalid/latest"
    with pytest.raises(BridgeProtocolError, match="HTTPS"):
        parse_catalog_json(json.dumps(payload))

    payload["resources"][0]["archive"]["url"] = load_resource_catalog().payload()["resources"][0]["archive"]["url"]
    payload["resources"][1]["slotId"] = "ambiguous--slot"
    with pytest.raises(BridgeProtocolError, match="slot id is invalid"):
        parse_catalog_json(json.dumps(payload))


@pytest.mark.parametrize(
    "schema_version",
    [True, 3.0, 2, 4],
    ids=["boolean", "floating-point", "superseded", "unsupported"],
)
def test_catalog_parser_rejects_non_integer_or_unsupported_schema_versions(
    schema_version: object,
) -> None:
    payload = load_resource_catalog().payload()
    payload["schemaVersion"] = schema_version

    with pytest.raises(BridgeProtocolError) as failure:
        parse_catalog_json(json.dumps(payload))

    assert failure.value.code == "invalid_resource_catalog"


def test_unidic_install_verifies_tree_then_publishes_completion_manifest_last(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    source_tree = _fixture_dicdir(tmp_path / "source")
    archive = _tar_bytes(source_tree)
    resource = _fixture_unidic_resource(source_tree, archive)
    source = _write(tmp_path / "unidic.tar.gz", archive)
    home = tmp_path / "files"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    monkeypatch.setattr(
        resources,
        "load_resource_catalog",
        lambda: ResourceCatalog(resources=(resource,), recommended=(resource.resource_id,)),
    )

    decoded = decode_envelope(
        resources.install_unidic(
            {
                "operationId": "install-one",
                "resourceId": resource.resource_id,
                "archivePath": str(source),
            }
        ),
        expected_type="resource.unidic.installed",
    )
    final = home / "resources" / "tokenizer" / resource.resource_id
    assert decoded.payload["alreadyInstalled"] is False
    assert decoded.payload["fileCount"] == 19
    assert resources._valid_unidic_install(final, resource)
    assert json.loads((final / resources._MANIFEST_NAME).read_text()) == resources._unidic_manifest(resource)
    assert not list(final.parent.glob(".installing-*"))

    # A proven install is idempotent and does not need to reopen the source.
    source.unlink()
    repeated = decode_envelope(
        resources.install_unidic(
            {
                "operationId": "install-two",
                "resourceId": resource.resource_id,
                "archivePath": str(source),
            }
        ),
        expected_type="resource.unidic.installed",
    )
    assert repeated.payload["alreadyInstalled"] is True


def test_unidic_install_reports_byte_progress_and_finalizing_before_publish(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    source_tree = _fixture_dicdir(tmp_path / "source")
    archive = _tar_bytes(source_tree)
    resource = _fixture_unidic_resource(source_tree, archive)
    source = _write(tmp_path / "unidic.tar.gz", archive)
    home = tmp_path / "files"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    monkeypatch.setattr(
        resources,
        "load_resource_catalog",
        lambda: ResourceCatalog(resources=(resource,), recommended=(resource.resource_id,)),
    )
    callbacks = FakeCallbacks()

    decode_envelope(
        resources.install_unidic(
            {
                "operationId": "install-progress",
                "resourceId": resource.resource_id,
                "archivePath": str(source),
            },
            callbacks=callbacks,
        ),
        expected_type="resource.unidic.installed",
    )

    envelopes = [message["payload"] for message in callbacks.messages]
    assert envelopes, "expected at least one progress envelope"
    installing = [e for e in envelopes if e["phase"] == "installing"]
    assert installing
    assert all(e["kind"] == "bytes" for e in installing)
    currents = [e["current"] for e in installing]
    assert currents == sorted(currents)
    assert all(e["total"] == resource.install.size_bytes for e in installing)
    assert currents[-1] == resource.install.size_bytes

    finalizing_index = next(index for index, e in enumerate(envelopes) if e["phase"] == "finalizing")
    assert envelopes[finalizing_index] == {
        "operationId": "install-progress",
        "phase": "finalizing",
        "kind": "items",
        "current": 0,
        "total": 0,
    }
    assert all(e["phase"] == "installing" for e in envelopes[:finalizing_index])


def test_unidic_install_with_no_callbacks_emits_nothing_and_does_not_error(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    source_tree = _fixture_dicdir(tmp_path / "source")
    archive = _tar_bytes(source_tree)
    resource = _fixture_unidic_resource(source_tree, archive)
    source = _write(tmp_path / "unidic.tar.gz", archive)
    home = tmp_path / "files"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    monkeypatch.setattr(
        resources,
        "load_resource_catalog",
        lambda: ResourceCatalog(resources=(resource,), recommended=(resource.resource_id,)),
    )

    decoded = decode_envelope(
        resources.install_unidic(
            {
                "operationId": "install-no-callbacks",
                "resourceId": resource.resource_id,
                "archivePath": str(source),
            }
        ),
        expected_type="resource.unidic.installed",
    )
    assert decoded.payload["alreadyInstalled"] is False


def test_unidic_install_repairs_corrupt_tree_with_intact_completion_metadata(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    source_tree = _fixture_dicdir(tmp_path / "source")
    archive = _tar_bytes(source_tree)
    resource = _fixture_unidic_resource(source_tree, archive)
    source = _write(tmp_path / "unidic.tar.gz", archive)
    home = tmp_path / "files"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    monkeypatch.setattr(
        resources,
        "load_resource_catalog",
        lambda: ResourceCatalog(resources=(resource,), recommended=(resource.resource_id,)),
    )
    request = {
        "operationId": "install-initial",
        "resourceId": resource.resource_id,
        "archivePath": str(source),
    }
    resources.install_unidic(request)

    final = home / "resources" / "tokenizer" / resource.resource_id
    expected = (source_tree / "sys.dic").read_bytes()
    (final / "dicdir" / "sys.dic").write_bytes(b"corrupt")
    assert not resources._valid_unidic_install(final, resource)

    repaired = decode_envelope(
        resources.install_unidic(
            {
                **request,
                "operationId": "install-repair",
            }
        ),
        expected_type="resource.unidic.installed",
    )
    assert repaired.payload["alreadyInstalled"] is False
    assert (final / "dicdir" / "sys.dic").read_bytes() == expected
    assert resources._valid_unidic_install(final, resource)


def _unsafe_tar_case(tmp_path: Path, case: str) -> tuple[bytes, UniDicResource]:
    tree = _fixture_dicdir(tmp_path / f"source-{case}")
    additions: list[tarfile.TarInfo] = []
    duplicate = None
    if case == "traversal":
        additions.append(tarfile.TarInfo("fixture-1.0/unidic_lite/dicdir/../escape"))
    elif case == "unexpected-root":
        additions.append(tarfile.TarInfo("other-root/file"))
    elif case == "symlink":
        item = tarfile.TarInfo("fixture-1.0/link")
        item.type = tarfile.SYMTYPE
        item.linkname = "target"
        additions.append(item)
    elif case == "device":
        item = tarfile.TarInfo("fixture-1.0/device")
        item.type = tarfile.CHRTYPE
        additions.append(item)
    elif case == "duplicate":
        duplicate = "sys.dic"
    elif case == "count-excess":
        additions.append(tarfile.TarInfo("fixture-1.0/unidic_lite/dicdir/extra"))
    else:
        raise AssertionError(case)
    archive = _tar_bytes(tree, additions=additions, duplicate=duplicate)
    return archive, _fixture_unidic_resource(tree, archive)


@pytest.mark.parametrize(
    "case",
    ["traversal", "unexpected-root", "symlink", "device", "duplicate", "count-excess"],
)
def test_unidic_extractor_rejects_unsafe_or_excess_members(tmp_path: Path, case: str) -> None:
    archive, resource = _unsafe_tar_case(tmp_path, case)
    source = _write(tmp_path / f"{case}.tar.gz", archive)
    staging = tmp_path / f"staging-{case}"
    staging.mkdir()

    with pytest.raises(BridgeProtocolError) as error:
        resources._extract_unidic(source, staging, resource, resources._Operation(case))
    assert error.value.code in {"unsafe_resource_archive", "resource_archive_too_large"}


@pytest.mark.parametrize("storage_errno", [errno.ENOSPC, getattr(errno, "EDQUOT", 122)])
def test_unidic_extractor_reports_storage_exhaustion(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    storage_errno: int,
) -> None:
    tree = _fixture_dicdir(tmp_path / "source")
    archive = _tar_bytes(tree)
    resource = _fixture_unidic_resource(tree, archive)
    source = _write(tmp_path / "unidic.tar.gz", archive)
    staging = tmp_path / "staging"
    staging.mkdir()

    def storage_full(_stream: object, _content: bytes) -> None:
        raise OSError(storage_errno, "storage exhausted")

    monkeypatch.setattr(resources, "_write_all", storage_full)
    with pytest.raises(BridgeProtocolError) as failure:
        resources._extract_unidic(
            source,
            staging,
            resource,
            resources._Operation("unidic-storage"),
        )

    assert failure.value.code == "insufficient_storage"


def test_unidic_extractor_does_not_label_write_io_as_corrupt(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    tree = _fixture_dicdir(tmp_path / "source")
    archive = _tar_bytes(tree)
    resource = _fixture_unidic_resource(tree, archive)
    source = _write(tmp_path / "unidic.tar.gz", archive)
    staging = tmp_path / "staging"
    staging.mkdir()
    monkeypatch.setattr(
        resources,
        "_write_all",
        lambda *_args: (_ for _ in ()).throw(OSError(errno.EIO, "write failed")),
    )

    with pytest.raises(BridgeProtocolError) as failure:
        resources._extract_unidic(
            source,
            staging,
            resource,
            resources._Operation("unidic-io"),
        )

    assert failure.value.code == "resource_install_failed"


def test_unidic_copy_rejects_hash_mismatch_and_removes_partial(tmp_path: Path) -> None:
    tree = _fixture_dicdir(tmp_path / "source")
    archive = _tar_bytes(tree)
    source = _write(tmp_path / "source.tar.gz", archive)
    destination = tmp_path / "work" / "copy.tar.gz"

    with pytest.raises(BridgeProtocolError) as error:
        resources._copy_archive(
            source,
            destination,
            resources._Operation("hash-mismatch"),
            maximum_bytes=len(archive),
            expected_size=len(archive),
            expected_sha256="0" * 64,
        )
    assert error.value.code == "resource_archive_mismatch"
    assert not destination.exists()


def _yomitan_zip(
    path: Path,
    *,
    term: str,
    meaning: str,
    revision: str,
    title: str = "Fixture Dictionary",
    bank_count: int = 1,
    rows_per_bank: int = 1,
) -> Path:
    index = {
        "title": title,
        "revision": revision,
        "format": 3,
        "author": "Fixture Author",
        "attribution": "Fixture Attribution",
    }
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("index.json", json.dumps(index, ensure_ascii=False))
        for bank in range(1, bank_count + 1):
            rows = [
                [
                    term if bank == 1 and row == 1 else f"{term}{bank}-{row}",
                    "",
                    "",
                    "",
                    0,
                    [meaning],
                    1,
                    "",
                ]
                for row in range(1, rows_per_bank + 1)
            ]
            archive.writestr(f"term_bank_{bank}.json", json.dumps(rows, ensure_ascii=False))
    return path


def test_dictionary_preflight_derives_slot_from_archive_title_and_revision(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    source = _yomitan_zip(tmp_path / "fixture.zip", term="猫", meaning="cat", revision="2026.08")

    preflight = decode_envelope(
        boundary.dispatch(
            encode_message(
                "resource.dictionary.preflight",
                {
                    "operationId": "dict-preflight",
                    "sourcePath": str(source),
                },
            )
        ),
        expected_type="resource.dictionary.preflighted",
    )

    assert preflight.payload == {"slotId": "fixture-dictionary-2026-08"}


def _preflight_slot(source: Path, operation_id: str) -> str:
    preflight = decode_envelope(
        boundary.dispatch(
            encode_message(
                "resource.dictionary.preflight",
                {"operationId": operation_id, "sourcePath": str(source)},
            )
        ),
        expected_type="resource.dictionary.preflighted",
    )
    slot = preflight.payload["slotId"]
    assert isinstance(slot, str)
    return slot


def test_dictionary_preflight_bounds_long_nonascii_slot(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    # Issue #13: a commercial Japanese title slugs every char to "uXXXX", so
    # eleven title chars overflow the 64-char slot contract and the archive was
    # rejected as "not a supported Yomitan dictionary".
    source = _yomitan_zip(
        tmp_path / "fixture.zip",
        term="猫",
        meaning="cat",
        revision="1.0",
        title="三省堂国語辞典　第七版",
    )

    slot = _preflight_slot(source, "dict-preflight-long")

    # Pinned: the bounded derivation is a stable contract — replace-targeting
    # matches on this exact id across app versions.
    assert slot == "u4e09-u7701-u5802-u56fd-u8a9e-u8f9e-u5178-u3000-u7b2c-u-9c025921"
    assert len(slot) <= 64
    assert resources._SLOT_ID_RE.fullmatch(slot)
    assert _preflight_slot(source, "dict-preflight-long-again") == slot


def test_dictionary_preflight_bounded_slots_differ_past_truncation(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    # The digest covers the full unbounded slug, so two editions whose slugs
    # only diverge past the truncation point still get distinct slots.
    first = _yomitan_zip(
        tmp_path / "first.zip",
        term="猫",
        meaning="cat",
        revision="1.0",
        title="三省堂国語辞典　第七版",
    )
    second = _yomitan_zip(
        tmp_path / "second.zip",
        term="猫",
        meaning="cat",
        revision="2.0",
        title="三省堂国語辞典　第七版",
    )

    first_slot = _preflight_slot(first, "dict-preflight-first")
    second_slot = _preflight_slot(second, "dict-preflight-second")

    assert first_slot != second_slot
    assert first_slot.rsplit("-", 1)[0] == second_slot.rsplit("-", 1)[0]


@pytest.mark.parametrize(
    ("title", "revision"),
    [
        ("Fixture" + "!" * 4096, "1"),
        ("Fixture", "!" * 4097),
    ],
    ids=["title", "revision"],
)
def test_dictionary_preflight_rejects_metadata_beyond_bridge_text_limit(
    tmp_path: Path,
    title: str,
    revision: str,
) -> None:
    source = _yomitan_zip(
        tmp_path / "long-metadata.zip",
        term="猫",
        meaning="cat",
        revision=revision,
        title=title,
    )

    with pytest.raises(BridgeProtocolError, match="exceeds its size limit") as failure:
        resources.preflight_dictionary(
            {
                "operationId": "long-metadata-preflight",
                "sourcePath": str(source),
            }
        )

    assert failure.value.code == "dictionary_import_failed"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
@pytest.mark.parametrize(
    ("metadata_field", "title", "revision"),
    [
        ("title", "Fixture" + "!" * 4096, "1"),
        ("revision", "Fixture", "!" * 4097),
    ],
    ids=["title", "revision"],
)
def test_dictionary_import_rejects_oversized_metadata_before_publication(
    tmp_path: Path,
    initialized_bridge_home: Path,
    metadata_field: str,
    title: str,
    revision: str,
) -> None:
    source = _yomitan_zip(
        tmp_path / f"long-import-{len(title)}-{len(revision)}.zip",
        term="猫",
        meaning="cat",
        revision=revision,
        title=title,
    )

    with pytest.raises(BridgeProtocolError, match="exceeds its size limit") as failure:
        resources.import_dictionary(
            {
                "operationId": f"long-import-{len(title)}-{len(revision)}",
                "sourcePath": str(source),
                "slotId": f"long-metadata-{metadata_field}",
                "overwrite": False,
                "catalogResourceId": None,
            }
        )

    assert failure.value.code == "dictionary_import_failed"
    assert not (initialized_bridge_home / "dicts" / f"long-metadata-{metadata_field}").exists()


def _yomitan_zip_with_banks(
    path: Path,
    *,
    banks: dict[str, list[object]],
    title: str = "Fixture Dictionary",
    revision: str = "1",
) -> Path:
    index = {
        "title": title,
        "revision": revision,
        "format": 3,
        "author": "Fixture Author",
        "attribution": "Fixture Attribution",
    }
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("index.json", json.dumps(index, ensure_ascii=False))
        for name, rows in banks.items():
            archive.writestr(name, json.dumps(rows, ensure_ascii=False))
    return path


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
@pytest.mark.parametrize(
    "rows",
    [
        [],
        [["猫", "", ""], ["犬", ""]],
    ],
    ids=["empty-bank", "all-malformed"],
)
def test_dictionary_import_rejects_archive_with_no_usable_entries(
    tmp_path: Path,
    initialized_bridge_home: Path,
    rows: list[object],
) -> None:
    # The engine importer only rejects archives with no term_bank files; banks
    # whose rows are all skipped import "successfully" with entry_count 0, and a
    # published 0-entry slot passes Kotlin usability while failing the engine's
    # offline-provider gate at mining time.
    source = _yomitan_zip_with_banks(
        tmp_path / "no-usable-entries.zip",
        banks={"term_bank_1.json": rows},
    )

    with pytest.raises(BridgeProtocolError, match="no usable entries") as failure:
        resources.import_dictionary(
            {
                "operationId": "zero-entry-import",
                "sourcePath": str(source),
                "slotId": "zero-entry-dict",
                "overwrite": False,
                "catalogResourceId": None,
            }
        )

    assert failure.value.code == "dictionary_import_failed"
    assert not (initialized_bridge_home / "dicts" / "zero-entry-dict").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_zero_entry_replace_leaves_installed_dictionary_intact(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    good = _yomitan_zip(tmp_path / "good.zip", term="猫", meaning="cat", revision="1")
    resources.import_dictionary(
        {
            "operationId": "replace-target-install",
            "sourcePath": str(good),
            "slotId": "replace-target",
            "overwrite": False,
            "catalogResourceId": None,
        }
    )

    empty = _yomitan_zip_with_banks(tmp_path / "empty.zip", banks={"term_bank_1.json": []})
    with pytest.raises(BridgeProtocolError, match="no usable entries") as failure:
        resources.import_dictionary(
            {
                "operationId": "replace-target-empty",
                "sourcePath": str(empty),
                "slotId": "replace-target",
                "overwrite": True,
                "catalogResourceId": None,
            }
        )

    assert failure.value.code == "dictionary_import_failed"
    assert (initialized_bridge_home / "dicts" / "replace-target" / "index.sqlite").exists()


# > the retired 16 MiB per-file cap, so a term/meta bank of this size exercises
# the relaxed limits while providing enough entries for bounded bank splitting.
_OVERSIZED_MEMBER_BYTES = 17 * 1024 * 1024
_BANK_FIXTURE_ENTRY_BYTES = 64 * 1024
_STREAMED_BANK_BYTES = 4 * 1024 * 1024


def _yomitan_meta_bank_zip(
    path: Path,
    *,
    entry: list,
    frequency_mode: str | None = None,
    title: str = "Meta Fixture",
    revision: str = "1",
) -> Path:
    """Build a Yomitan meta-bank zip (pitch/frequency) whose sole
    term_meta_bank_*.json exceeds the retired 16 MiB per-file cap.

    ``entry`` is the one usable ``[term, mode, data]`` triple. Structurally-valid
    non-target padding entries push the bank past 16 MiB without making any
    single decoded entry large.
    """
    index: dict[str, object] = {"title": title, "revision": revision, "format": 3}
    if frequency_mode is not None:
        index["frequencyMode"] = frequency_mode
    padding_count = _OVERSIZED_MEMBER_BYTES // _BANK_FIXTURE_ENTRY_BYTES + 1
    rows = [
        entry,
        *[[f"pad-{index}", "x", "A" * _BANK_FIXTURE_ENTRY_BYTES] for index in range(padding_count)],
    ]
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("index.json", json.dumps(index, ensure_ascii=False))
        archive.writestr("term_meta_bank_1.json", json.dumps(rows, ensure_ascii=False))
    return path


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_yomitan_import_list_lookup_and_stable_overwrite(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    home = initialized_bridge_home
    first = _yomitan_zip(tmp_path / "first.zip", term="猫", meaning="cat", revision="1")

    imported = decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "dict-one",
                "sourcePath": str(first),
                "slotId": "fixture",
                "overwrite": False,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )
    assert imported.payload["slotId"] == "fixture"
    assert imported.payload["entryCount"] == 1
    assert (home / "dicts" / "fixture" / "android-resource.json").is_file()

    listed = decode_envelope(resources.list_dictionaries({}), expected_type="resource.dictionary.listed")
    listed_by_slot = {item["slotId"]: item for item in listed.payload["dictionaries"]}
    listed_dictionary = listed_by_slot["fixture"]
    assert listed_dictionary["occupied"] is True
    assert listed_dictionary["valid"] is True
    assert listed_dictionary["schemaOk"] is True
    assert listed_dictionary["format"] == "yomitan"
    assert listed_dictionary["embeddedAttribution"] == {
        "author": "Fixture Author",
        "attribution": "Fixture Attribution",
    }
    lookup = decode_envelope(
        resources.lookup_dictionary({"slotId": "fixture", "term": "猫"}),
        expected_type="resource.dictionary.lookup.result",
    )
    assert "cat" in lookup.payload["html"]
    assert lookup.payload["html"].endswith("</style>")

    second = _yomitan_zip(tmp_path / "second.zip", term="犬", meaning="dog", revision="2")
    replaced = decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "dict-two",
                "sourcePath": str(second),
                "slotId": "fixture",
                "overwrite": True,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )
    assert replaced.payload["sourceRevision"] == "2"
    dog = decode_envelope(
        resources.lookup_dictionary({"slotId": "fixture", "term": "犬"}),
        expected_type="resource.dictionary.lookup.result",
    )
    assert "dog" in dog.payload["html"]
    assert not any((home / "resource-work" / "dictionary-backups").iterdir())


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_dictionary_import_forwards_engine_progress_and_finalizes_before_publish(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    # Three term banks of two rows each: the bank denominator (3) and the entry
    # count (6) are distinguishable in the forwarded envelopes.
    source = _yomitan_zip(
        tmp_path / "progress.zip",
        term="猫",
        meaning="cat",
        revision="1",
        bank_count=3,
        rows_per_bank=2,
    )
    callbacks = FakeCallbacks()

    decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "dict-progress",
                "sourcePath": str(source),
                "slotId": "progress-fixture",
                "overwrite": False,
                "catalogResourceId": None,
            },
            callbacks=callbacks,
        ),
        expected_type="resource.dictionary.imported",
    )

    envelopes = [message["payload"] for message in callbacks.messages]
    assert envelopes
    assert all(e["operationId"] == "dict-progress" for e in envelopes)
    assert all(e["kind"] == "items" for e in envelopes)
    assert all("message" not in e for e in envelopes)
    # Stage markers -- the engine's (0, 0, "Validating archive"/"Inserting
    # entries"/"Finalizing import") calls -- are message-only and dropped by
    # items_fn; only the reporter's own set_phase("finalizing") may emit 0/0.
    assert not any(e["phase"] == "importing" and e["current"] == 0 and e["total"] == 0 for e in envelopes)

    importing = [(e["current"], e["total"]) for e in envelopes if e["phase"] == "importing"]
    assert importing, "expected at least one forwarded importing envelope"
    # The pinned engine reports insert progress determinately, in SCALED BANK
    # UNITS rather than raw bank counts: (files_done * 1000 + the within-bank
    # fraction), clamped to total_term_files * 1000. A bank this fixture's size
    # is consumed in a single bulk_insert chunk, so each fire lands on the
    # clamp. Asserted by shape, not by the scale constant, which is the
    # engine's to change.
    assert all(total > 0 for _current, total in importing)
    insert_stage = importing[:-1]
    assert insert_stage, "expected forwarded insert-stage envelopes"
    assert len({total for _current, total in insert_stage}) == 1
    assert all(current <= total for current, total in insert_stage)
    currents = [current for current, _total in insert_stage]
    assert currents == sorted(currents), "insert progress must be monotonic"
    # The importer's closing "Done" call counts entries, not bank units.
    assert importing[-1] == (6, 6)

    assert envelopes[-1] == {
        "operationId": "dict-progress",
        "phase": "finalizing",
        "kind": "items",
        "current": 0,
        "total": 0,
    }


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_dictionary_lookup_returns_empty_html_for_absent_term(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    source = _yomitan_zip(tmp_path / "lookup-miss.zip", term="猫", meaning="cat", revision="1")
    resources.import_dictionary(
        {
            "operationId": "dict-lookup-miss-import",
            "sourcePath": str(source),
            "slotId": "lookup-miss",
            "overwrite": False,
            "catalogResourceId": None,
        }
    )

    lookup = decode_envelope(
        resources.lookup_dictionary({"slotId": "lookup-miss", "term": "犬"}),
        expected_type="resource.dictionary.lookup.result",
    )

    assert lookup.payload == {"slotId": "lookup-miss", "term": "犬", "html": ""}


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_dictionary_lookup_normalizes_nfd_key_but_echoes_original_term(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    source = _yomitan_zip(
        tmp_path / "lookup-nfd.zip",
        term="がくせい",
        meaning="student",
        revision="1",
    )
    resources.import_dictionary(
        {
            "operationId": "dict-lookup-nfd-import",
            "sourcePath": str(source),
            "slotId": "lookup-nfd",
            "overwrite": False,
            "catalogResourceId": None,
        }
    )
    term = "か\u3099くせい"

    lookup = decode_envelope(
        resources.lookup_dictionary({"slotId": "lookup-nfd", "term": term}),
        expected_type="resource.dictionary.lookup.result",
    )

    assert lookup.payload["term"] == term
    assert "student" in lookup.payload["html"]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_revisionless_yomitan_import_returns_and_lists_empty_revision(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    source = _yomitan_zip(tmp_path / "revisionless.zip", term="猫", meaning="cat", revision="")

    imported = decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "dict-revisionless",
                "sourcePath": str(source),
                "slotId": "revisionless",
                "overwrite": False,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )
    listed = decode_envelope(
        resources.list_dictionaries({}),
        expected_type="resource.dictionary.listed",
    )

    assert imported.payload["sourceRevision"] == ""
    installed = next(item for item in listed.payload["dictionaries"] if item["slotId"] == "revisionless")
    assert installed["sourceRevision"] == ""


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_long_nonascii_title_imports_under_its_bounded_slot(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    source = _yomitan_zip(
        tmp_path / "long-title.zip",
        term="猫",
        meaning="cat",
        revision="1.0",
        title="三省堂国語辞典　第七版",
    )
    slot = _preflight_slot(source, "dict-long-title-preflight")

    imported = decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "dict-long-title-import",
                "sourcePath": str(source),
                "slotId": slot,
                "overwrite": False,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )
    listed = decode_envelope(
        resources.list_dictionaries({}),
        expected_type="resource.dictionary.listed",
    )

    assert imported.payload["slotId"] == slot
    installed = next(item for item in listed.payload["dictionaries"] if item["slotId"] == slot)
    assert installed["sourceName"] == "三省堂国語辞典　第七版"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_schema_stale_dictionary_lists_rebuild_source_and_rebuilds_in_place(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    source = _yomitan_zip(tmp_path / "stale.zip", term="猫", meaning="cat", revision="1")
    decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "dict-stale-import",
                "sourcePath": str(source),
                "slotId": "stale-fixture",
                "overwrite": False,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )
    home = Path(resources.require_initialized())
    index = home / "dicts" / "stale-fixture" / "index.sqlite"
    connection = sqlite3.connect(index)
    try:
        connection.execute("UPDATE meta SET value = '4' WHERE key = 'schema_version'")
        connection.commit()
    finally:
        connection.close()

    listed = decode_envelope(
        resources.list_dictionaries({}),
        expected_type="resource.dictionary.listed",
    ).payload["dictionaries"]
    stale = next(item for item in listed if item["slotId"] == "stale-fixture")
    assert stale["schemaOk"] is False
    rebuild_source = stale["rebuildSourcePath"]
    assert rebuild_source == str(home / "dicts" / "stale-fixture" / "source.zip")

    # The retained archive is sealed read-only; the rebuild re-imports it in
    # place with overwrite, exactly as startup recovery dispatches it.
    decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "dict-stale-rebuild",
                "sourcePath": rebuild_source,
                "slotId": "stale-fixture",
                "overwrite": True,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )

    relisted = decode_envelope(
        resources.list_dictionaries({}),
        expected_type="resource.dictionary.listed",
    ).payload["dictionaries"]
    rebuilt = next(item for item in relisted if item["slotId"] == "stale-fixture")
    assert rebuilt["schemaOk"] is True
    assert rebuilt["valid"] is True
    assert rebuilt["rebuildSourcePath"] == rebuild_source


def test_dictionary_inventory_surfaces_corrupt_occupied_catalog_slot(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = tmp_path / "corrupt-catalog-home"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    catalog_resource = load_resource_catalog().get("jitendex-2026.07.09.0")
    assert isinstance(catalog_resource, YomitanResource)
    slot = home / "dicts" / catalog_resource.slot_id
    slot.mkdir(parents=True)
    (slot / "index.sqlite").write_bytes(b"not sqlite")
    archive = resources._ArchiveCopy(
        slot / "unused.zip",
        catalog_resource.archive.sha256,
        catalog_resource.archive.size_bytes,
    )
    sidecar = resources._dictionary_sidecar(
        slot_id=catalog_resource.slot_id,
        archive=archive,
        catalog_resource=catalog_resource,
        source_name=catalog_resource.dictionary.title,
        source_revision=catalog_resource.dictionary.revision,
    )
    (slot / "android-resource.json").write_bytes(resources._canonical_json_bytes(sidecar))

    listed = decode_envelope(resources.list_dictionaries({}), expected_type="resource.dictionary.listed").payload[
        "dictionaries"
    ]

    assert len(listed) == 1
    installed = listed[0]
    assert installed["slotId"] == catalog_resource.slot_id
    assert installed["occupied"] is True
    assert installed["valid"] is False
    assert installed["schemaOk"] is False
    assert installed["catalogResourceId"] == catalog_resource.resource_id
    assert installed["attribution"] == [item.payload() for item in catalog_resource.attribution]
    # An unreadable slot is lost, not rebuildable stale: no retained archive is
    # advertised even if a source.zip happens to exist beside the broken index.
    assert installed["rebuildSourcePath"] is None


def test_dictionary_inventory_discards_forged_catalog_sidecar(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = tmp_path / "forged-sidecar-home"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    catalog_resource = load_resource_catalog().get("jitendex-2026.07.09.0")
    assert isinstance(catalog_resource, YomitanResource)
    slot = home / "dicts" / catalog_resource.slot_id
    slot.mkdir(parents=True)
    (slot / "index.sqlite").write_bytes(b"not sqlite")
    sidecar = resources._dictionary_sidecar(
        slot_id=catalog_resource.slot_id,
        archive=resources._ArchiveCopy(
            slot / "unused.zip",
            catalog_resource.archive.sha256,
            catalog_resource.archive.size_bytes,
        ),
        catalog_resource=catalog_resource,
        source_name=catalog_resource.dictionary.title,
        source_revision=catalog_resource.dictionary.revision,
    )
    sidecar["attribution"] = []
    (slot / "android-resource.json").write_bytes(resources._canonical_json_bytes(sidecar))

    installed = decode_envelope(resources.list_dictionaries({}), expected_type="resource.dictionary.listed").payload[
        "dictionaries"
    ][0]

    assert installed["catalogResourceId"] is None
    assert installed["attribution"] == []
    assert installed["sourceName"] == catalog_resource.slot_id


_UPDATED_JITENDEX_TITLE = "Jitendex.org [2026-10-03]"
_UPDATED_JITENDEX_REVISION = "2026.10.03.0"


def _publisher_updated_jitendex_slot(
    home: Path,
    *,
    language: str | None = None,
    mutate=None,  # type: ignore[no-untyped-def]
) -> YomitanResource:
    """An installed ``jitendex`` slot after its publisher's update, as the schema-2 sidecar records it.

    The index metadata is written directly (host lane): title, revision and the
    archive hash all differ from the frozen catalog pin, as every real update's do.
    """

    catalog_resource = load_resource_catalog().get("jitendex-2026.07.09.0")
    assert isinstance(catalog_resource, YomitanResource)
    slot = home / "dicts" / catalog_resource.slot_id
    slot.mkdir(parents=True)
    meta = {
        "source_name": _UPDATED_JITENDEX_TITLE,
        "source_revision": _UPDATED_JITENDEX_REVISION,
        "format": "yomitan",
        "entry_count": "1",
        "schema_version": str(resources._DICTIONARY_SCHEMA_VERSION),
    }
    if language is not None:
        meta["language"] = language
    connection = sqlite3.connect(slot / "index.sqlite")
    try:
        connection.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)")
        connection.executemany("INSERT INTO meta VALUES (?, ?)", meta.items())
        connection.commit()
    finally:
        connection.close()
    sidecar = resources._dictionary_sidecar(
        slot_id=catalog_resource.slot_id,
        archive=resources._ArchiveCopy(slot / "source.zip", "ab" * 32, catalog_resource.archive.size_bytes + 1),
        catalog_resource=catalog_resource,
        source_name=_UPDATED_JITENDEX_TITLE,
        source_revision=_UPDATED_JITENDEX_REVISION,
        publisher_update=True,
    )
    if mutate is not None:
        mutate(sidecar)
    (slot / "android-resource.json").write_bytes(resources._canonical_json_bytes(sidecar))
    return catalog_resource


def _only_listed_dictionary() -> dict[str, object]:
    listed = decode_envelope(resources.list_dictionaries({}), expected_type="resource.dictionary.listed").payload[
        "dictionaries"
    ]
    assert len(listed) == 1
    return listed[0]


def test_dictionary_inventory_keeps_a_publisher_updated_catalog_identity(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Review Focus 3: catalog titles embed the date, so every update changes title and revision."""
    home = tmp_path / "updated-home"
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    catalog_resource = _publisher_updated_jitendex_slot(home)
    sidecar = json.loads((home / "dicts" / "jitendex" / "android-resource.json").read_text(encoding="utf-8"))
    assert sidecar["schemaVersion"] == 2
    assert sidecar["publisherUpdate"] is True

    installed = _only_listed_dictionary()

    assert installed["valid"] is True
    assert installed["sourceName"] == _UPDATED_JITENDEX_TITLE
    assert installed["sourceRevision"] == _UPDATED_JITENDEX_REVISION
    assert installed["catalogResourceId"] == catalog_resource.resource_id
    assert installed["attribution"] == [item.payload() for item in catalog_resource.attribution]
    assert installed["publisherUpdate"] is True


def test_a_schema_one_sidecar_still_needs_the_frozen_catalog_identity(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    def frozen(sidecar: dict[str, object]) -> None:
        sidecar["schemaVersion"] = 1
        del sidecar["publisherUpdate"]

    home = tmp_path / "frozen-home"
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    _publisher_updated_jitendex_slot(home, mutate=frozen)

    installed = _only_listed_dictionary()

    assert installed["catalogResourceId"] is None
    assert installed["attribution"] == []
    assert installed["publisherUpdate"] is False


def test_a_dictionary_of_a_retired_catalog_pin_stays_usable(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """KRDICT 1.0.0 installed by v2.3.0, whose catalog id the 2.0.0 pin replaced.

    The slot is listed as an uncatalogued dictionary: Kotlin refuses an id its
    frozen catalog lacks, and one refused entry fails the whole list at startup.
    """
    home = tmp_path / "retired-home"
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    current = next(item for item in load_resource_catalog("ko").resources if isinstance(item, YomitanResource))
    assert (current.slot_id, current.resource_id) == ("krdict-en", "krdict-en-2.0.0")
    slot = home / "dicts" / current.slot_id
    slot.mkdir(parents=True)
    credit = "by 국립국어원 is licensed under CC BY-SA 2.0 KR"
    connection = sqlite3.connect(slot / "index.sqlite")
    try:
        connection.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)")
        connection.executemany(
            "INSERT INTO meta VALUES (?, ?)",
            {
                "source_name": "KRDICT EN",
                "source_revision": "krdict_ko-en_0924",
                "format": "yomitan",
                "entry_count": "53480",
                "schema_version": str(resources._DICTIONARY_SCHEMA_VERSION),
                "language": "ko",
                "attribution": credit,
            }.items(),
        )
        connection.commit()
    finally:
        connection.close()
    sidecar = {
        "schemaVersion": 1,
        "slotId": "krdict-en",
        "archiveSha256": "c7aeb60823781388e68e941ece27694e09b868aa1832a980a116874d4dad07cf",
        "archiveSizeBytes": 4475945,
        "catalogResourceId": "krdict-en-1.0.0",
        "sourceName": "KRDICT EN",
        "sourceRevision": "krdict_ko-en_0924",
        "attribution": [item.payload() for item in current.attribution],
    }
    (slot / "android-resource.json").write_bytes(resources._canonical_json_bytes(sidecar))

    installed = _only_listed_dictionary()

    assert (installed["valid"], installed["schemaOk"], installed["entryCount"]) == (True, True, 53480)
    assert (installed["slotId"], installed["language"]) == ("krdict-en", "ko")
    assert installed["catalogResourceId"] is None
    assert installed["attribution"] == []
    assert installed["embeddedAttribution"] == {"attribution": credit}


@pytest.mark.parametrize(
    "case",
    ["attribution", "slot", "flag-false", "flag-missing", "schema-one-flag"],
)
def test_a_publisher_updated_sidecar_still_cannot_forge_catalog_identity(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
    case: str,
) -> None:
    def forge(sidecar: dict[str, object]) -> None:
        if case == "attribution":
            sidecar["attribution"] = []
        elif case == "slot":
            sidecar["catalogResourceId"] = "jmdict-en-2026-07-17"
            sidecar["attribution"] = [
                item.payload() for item in load_resource_catalog().get("jmdict-en-2026-07-17").attribution
            ]
        elif case == "flag-false":
            sidecar["publisherUpdate"] = False
        elif case == "flag-missing":
            del sidecar["publisherUpdate"]
        else:
            sidecar["schemaVersion"] = 1

    home = tmp_path / f"forged-{case}-home"
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    _publisher_updated_jitendex_slot(home, mutate=forge)

    installed = _only_listed_dictionary()

    assert installed["catalogResourceId"] is None
    assert installed["attribution"] == []


def test_a_publisher_updated_catalog_identity_holds_only_in_its_catalog_language(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Kotlin checks a publisher-updated slot against its catalog's language; one rejected entry fails the list."""
    home = tmp_path / "language-home"
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    _publisher_updated_jitendex_slot(home, language="he")

    installed = _only_listed_dictionary()

    assert installed["language"] == "he"
    assert installed["catalogResourceId"] is None
    assert installed["attribution"] == []


def test_an_unreadable_publisher_updated_slot_keeps_only_a_catalog_identity_kotlin_accepts(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """The unreadable-slot fallback reports language "ja": a non-ja catalog identity must not ride on it."""
    home = tmp_path / "unreadable-home"
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    catalog_resource = _publisher_updated_jitendex_slot(home)
    (home / "dicts" / "jitendex" / "index.sqlite").write_bytes(b"not sqlite")

    installed = _only_listed_dictionary()

    assert installed["valid"] is False
    assert installed["language"] == "ja"
    assert installed["catalogResourceId"] == catalog_resource.resource_id
    assert installed["publisherUpdate"] is True

    hebrew = load_resource_catalog("he").resources
    hebrew_dictionary = next(item for item in hebrew if isinstance(item, YomitanResource))

    def hebrew_catalog(sidecar: dict[str, object]) -> None:
        sidecar["slotId"] = hebrew_dictionary.slot_id
        sidecar["catalogResourceId"] = hebrew_dictionary.resource_id
        sidecar["attribution"] = [item.payload() for item in hebrew_dictionary.attribution]

    other = tmp_path / "unreadable-he-home"
    monkeypatch.setattr(resources, "require_initialized", lambda: str(other))
    _publisher_updated_jitendex_slot(other, mutate=hebrew_catalog)
    (other / "dicts" / "jitendex").rename(other / "dicts" / hebrew_dictionary.slot_id)
    (other / "dicts" / hebrew_dictionary.slot_id / "index.sqlite").write_bytes(b"not sqlite")

    hebrew_installed = _only_listed_dictionary()

    assert hebrew_installed["language"] == "ja"
    assert hebrew_installed["catalogResourceId"] is None
    assert hebrew_installed["attribution"] == []


def test_dictionary_inventory_does_not_follow_slot_or_sidecar_symlinks(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = tmp_path / "symlink-home"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    outside = tmp_path / "outside"
    outside.mkdir()
    (outside / "index.sqlite").write_bytes(b"outside")
    (outside / "android-resource.json").write_text("{}", encoding="utf-8")
    original_read_text = Path.read_text

    def guarded_read_text(path: Path, *args: object, **kwargs: object) -> str:
        assert path.parent != outside, "inventory followed a dictionary-slot symlink"
        return original_read_text(path, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", guarded_read_text)
    root = home / "dicts"
    root.mkdir()
    (root / "linked").symlink_to(outside, target_is_directory=True)

    listed = decode_envelope(resources.list_dictionaries({}), expected_type="resource.dictionary.listed").payload[
        "dictionaries"
    ]

    assert listed == [
        {
            "slotId": "linked",
            "occupied": True,
            "valid": False,
            "sourceName": "linked",
            "sourceRevision": "",
            "format": "unknown",
            "entryCount": 0,
            "schemaOk": False,
            "embeddedAttribution": {},
            "catalogResourceId": None,
            "attribution": [],
            "rebuildSourcePath": None,
            "language": "ja",
            "publisherUpdate": False,
        }
    ]


def test_dictionary_inventory_rejects_unsafe_or_unbounded_slot_sets(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = tmp_path / "unsafe-home"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    root = home / "dicts"
    root.mkdir()
    (root / "unsafe slot").mkdir()
    with pytest.raises(BridgeProtocolError) as unsafe:
        resources.list_dictionaries({})
    assert unsafe.value.code == "resource_inventory_failed"

    (root / "unsafe slot").rmdir()
    for index in range(resources._MAX_DICTIONARY_SLOTS + 1):
        (root / f"slot{index:03d}").mkdir()
    with pytest.raises(BridgeProtocolError) as unbounded:
        resources.list_dictionaries({})
    assert unbounded.value.code == "resource_inventory_failed"


def test_non_overwrite_import_treats_broken_symlink_as_occupied(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = tmp_path / "occupied-home"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    root = home / "dicts"
    root.mkdir()
    (root / "occupied").symlink_to(tmp_path / "missing", target_is_directory=True)

    with pytest.raises(BridgeProtocolError) as failure:
        resources.import_dictionary(
            {
                "operationId": "occupied-slot",
                "sourcePath": str(tmp_path / "also-missing.zip"),
                "slotId": "occupied",
                "overwrite": False,
                "catalogResourceId": None,
            }
        )
    assert failure.value.code == "resource_already_installed"


def test_confirmed_publish_can_repair_a_non_directory_occupied_slot(
    tmp_path: Path,
) -> None:
    home = tmp_path / "repair-home"
    final = home / "dicts" / "repairable"
    final.parent.mkdir(parents=True)
    final.write_bytes(b"damaged slot")
    candidate = tmp_path / "candidate"
    candidate.mkdir()
    (candidate / "index.sqlite").write_bytes(b"replacement")

    resources._publish_dictionary(
        candidate,
        home=home,
        slot_id="repairable",
        operation_id="repair-slot",
        overwrite=True,
    )

    assert (final / "index.sqlite").read_bytes() == b"replacement"
    assert not any((home / "resource-work" / "dictionary-backups").iterdir())


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_yomitan_setup_error_and_cancellation_use_stable_bridge_codes(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    invalid = tmp_path / "invalid.zip"
    with zipfile.ZipFile(invalid, "w") as archive:
        archive.writestr(
            "index.json",
            json.dumps({"title": "Old fixture", "revision": "1", "format": 2}),
        )
        archive.writestr("term_bank_1.json", "[]")
    request = {
        "operationId": "invalid-import",
        "sourcePath": str(invalid),
        "slotId": "invalid",
        "overwrite": False,
        "catalogResourceId": None,
    }
    with pytest.raises(BridgeProtocolError) as failed:
        resources.import_dictionary(request)
    assert failed.value.code == "dictionary_import_failed"

    operation = resources._Operation("cancel-import")
    operation.cancelled.set()
    with pytest.raises(BridgeProtocolError) as cancelled:
        operation.check()
    assert cancelled.value.code == "resource_operation_cancelled"


def test_streamed_zip_validation_rejects_links_duplicates_and_cancel(
    tmp_path: Path,
) -> None:
    linked = tmp_path / "linked.zip"
    with zipfile.ZipFile(linked, "w") as archive:
        archive.writestr("index.json", "{}")
        info = zipfile.ZipInfo("link")
        info.create_system = 3
        info.external_attr = (stat.S_IFLNK | 0o777) << 16
        archive.writestr(info, "target")
    with pytest.raises(BridgeProtocolError, match="link or special"):
        resources._validate_zip_streamed(
            linked,
            resources._Operation("link"),
            member_limit=10,
            total_limit=1024,
            file_limit=1024,
            require_root_index=False,
        )

    duplicate = tmp_path / "duplicate.zip"
    with pytest.warns(UserWarning, match="Duplicate name"):
        with zipfile.ZipFile(duplicate, "w") as archive:
            archive.writestr("index.json", "{}")
            archive.writestr("index.json", "{}")
    with pytest.raises(BridgeProtocolError, match="duplicate"):
        resources._validate_zip_streamed(
            duplicate,
            resources._Operation("duplicate"),
            member_limit=10,
            total_limit=1024,
            file_limit=1024,
            require_root_index=False,
        )

    operation = resources._Operation("cancelled")
    operation.cancelled.set()
    with pytest.raises(BridgeProtocolError) as cancelled:
        resources._validate_zip_streamed(
            linked,
            operation,
            member_limit=10,
            total_limit=1024,
            file_limit=1024,
            require_root_index=False,
        )
    assert cancelled.value.code == "resource_operation_cancelled"


def test_lookup_html_limit_is_low_memory_safe() -> None:
    assert resources._MAX_LOOKUP_HTML_BYTES == 2 * 1024 * 1024
    resources._validate_lookup_html("x" * resources._MAX_LOOKUP_HTML_BYTES)
    with pytest.raises(BridgeProtocolError) as oversized:
        resources._validate_lookup_html("x" * (resources._MAX_LOOKUP_HTML_BYTES + 1))
    assert oversized.value.code == "dictionary_result_too_large"


# The engine's authoritative uncompressed cap, inlined so the direct
# _validate_zip_streamed tests below stay in the lean host lane (no engine
# import). test_engine_uncompressed_limit_is_single_source_of_truth proves the
# production helper actually resolves to this same value.
_ENGINE_TOTAL_LIMIT = 2 * 1024 * 1024 * 1024


def _zip_with_members(path: Path, members: list[tuple[str, bytes]]) -> Path:
    """Build a plain custom zip (stdlib only) from ``(name, content)`` members."""
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, content in members:
            archive.writestr(name, content)
    return path


def test_streamed_zip_accepts_oversized_member_but_keeps_total_cap(tmp_path: Path) -> None:
    big = _zip_with_members(tmp_path / "big.zip", [("term_bank_1.json", b"A" * _OVERSIZED_MEMBER_BYTES)])
    # The retired 16 MiB per-file cap is gone: a single >16 MiB bank is accepted.
    identity = resources._validate_zip_streamed(
        big,
        resources._Operation("big-accept"),
        member_limit=None,
        total_limit=_ENGINE_TOTAL_LIMIT,
        file_limit=None,
        require_root_index=False,
    )
    assert isinstance(identity, resources._ZipIdentity)
    assert identity.uncompressed_bytes == _OVERSIZED_MEMBER_BYTES
    # The total-uncompressed cap is retained and still rejects the same archive.
    with pytest.raises(BridgeProtocolError, match="expands beyond") as rejected:
        resources._validate_zip_streamed(
            big,
            resources._Operation("big-reject"),
            member_limit=None,
            total_limit=16 * 1024 * 1024,
            file_limit=None,
            require_root_index=False,
        )
    assert rejected.value.code == "resource_archive_too_large"


def test_streamed_zip_preflights_default_member_cap_before_zipfile_allocation(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Patch the backstop rather than build an archive sized to its real value:
    # the property under test is that an undeclared limit is enforced from the
    # central directory alone, not the specific number chosen for the backstop.
    monkeypatch.setattr(resources, "_MAX_CUSTOM_ZIP_MEMBERS", 4)
    members = [(f"term_bank_{i}.json", b"") for i in range(5)]
    many = _zip_with_members(tmp_path / "many.zip", members)

    class ZipFileMustNotBeConstructed:
        def __init__(self, *_args: object, **_kwargs: object) -> None:
            raise AssertionError("ZipFile allocated before EOCD count preflight")

    monkeypatch.setattr(zipfile, "ZipFile", ZipFileMustNotBeConstructed)
    with pytest.raises(BridgeProtocolError, match="member count") as rejected:
        resources._validate_zip_streamed(
            many,
            resources._Operation("many-reject"),
            member_limit=None,
            total_limit=_ENGINE_TOTAL_LIMIT,
            file_limit=None,
            require_root_index=False,
        )
    assert rejected.value.code == "resource_archive_too_large"


def test_streamed_zip_preflights_central_directory_size_before_zipfile_allocation(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    oversized = tmp_path / "oversized-central-directory.zip"
    info = zipfile.ZipInfo("index.json")
    info.comment = b"x" * 1024
    with zipfile.ZipFile(oversized, "w") as archive:
        archive.writestr(info, b"{}")

    monkeypatch.setattr(
        resources,
        "_MAX_CUSTOM_ZIP_CENTRAL_DIRECTORY_BYTES",
        512,
        raising=False,
    )

    class ZipFileMustNotBeConstructed:
        def __init__(self, *_args: object, **_kwargs: object) -> None:
            raise AssertionError("ZipFile allocated before central-directory size preflight")

    monkeypatch.setattr(zipfile, "ZipFile", ZipFileMustNotBeConstructed)
    with pytest.raises(BridgeProtocolError, match="central directory") as rejected:
        resources._validate_zip_streamed(
            oversized,
            resources._Operation("oversized-central-directory"),
            member_limit=None,
            total_limit=_ENGINE_TOTAL_LIMIT,
            file_limit=None,
            require_root_index=False,
        )

    assert rejected.value.code == "resource_archive_too_large"


def test_streamed_zip_rejects_empty_archive_even_without_member_cap(tmp_path: Path) -> None:
    empty = _zip_with_members(tmp_path / "empty.zip", [])
    with pytest.raises(BridgeProtocolError, match="member count") as rejected:
        resources._validate_zip_streamed(
            empty,
            resources._Operation("empty"),
            member_limit=None,
            total_limit=_ENGINE_TOTAL_LIMIT,
            file_limit=None,
            require_root_index=False,
        )
    assert rejected.value.code == "resource_archive_too_large"


@pytest.mark.parametrize("resource_kind", ["frequency", "pitch"])
def test_local_zip_import_checks_expanded_peak_before_rewrite(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    resource_kind: str,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _zip_with_members(
        tmp_path / f"{resource_kind}.zip",
        [
            ("index.json", b"{}"),
            ("term_meta_bank_1.json", b"[]"),
        ],
    )
    expanded_bytes = 1_500_000_000
    identity = resources._ZipIdentity(2, expanded_bytes)
    monkeypatch.setattr(
        resources,
        "_validate_zip_streamed",
        lambda *_args, **_kwargs: identity,
    )
    monkeypatch.setattr(resources, "_engine_uncompressed_limit", lambda: _ENGINE_TOTAL_LIMIT)
    checked: list[int] = []

    def check_space(_parent: Path, required_bytes: int) -> None:
        checked.append(required_bytes)
        if len(checked) == 2:
            raise BridgeProtocolError("insufficient_storage", "fixture storage exhausted")

    monkeypatch.setattr(resources, "_check_free_space", check_space)

    def must_not_rewrite(*_args: object, **_kwargs: object) -> Path:
        raise AssertionError("bank rewrite started before expanded peak preflight")

    monkeypatch.setattr(resources, "_rewrite_yomitan_banks", must_not_rewrite)
    request = {
        "operationId": f"{resource_kind}-space",
        "sourcePath": str(source),
        "sourceId": f"{resource_kind}-space",
        "sourceName": "Space Fixture",
        "sourceFormat": "zip",
        "overwrite": False,
    }

    with pytest.raises(BridgeProtocolError) as failure:
        if resource_kind == "frequency":
            local_resources.import_frequency(request)
        else:
            local_resources.import_pitch(request)

    assert failure.value.code == "insufficient_storage"
    assert checked == [
        source.stat().st_size,
        resources._yomitan_import_peak_bytes(
            identity,
            source.stat().st_size,
            intermediate_csv=True,
        ),
    ]


def test_streamed_zip_root_index_requirement_is_opt_in(tmp_path: Path) -> None:
    no_index = _zip_with_members(tmp_path / "no-index.zip", [("term_bank_1.json", b"[]")])
    # Custom imports let the engine importer own index.json validation.
    identity = resources._validate_zip_streamed(
        no_index,
        resources._Operation("no-index-accept"),
        member_limit=None,
        total_limit=_ENGINE_TOTAL_LIMIT,
        file_limit=None,
        require_root_index=False,
    )
    assert isinstance(identity, resources._ZipIdentity)
    # The catalog-pinned path still demands a root index.json.
    with pytest.raises(BridgeProtocolError, match="no root index") as rejected:
        resources._validate_zip_streamed(
            no_index,
            resources._Operation("no-index-reject"),
            member_limit=None,
            total_limit=_ENGINE_TOTAL_LIMIT,
            file_limit=None,
            require_root_index=True,
        )
    assert rejected.value.code == "invalid_resource_archive"


def test_streamed_zip_unsupported_compression_is_distinct_from_corrupt(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Build the fixture FIRST (writestr uses ZipFile.open), then patch open() so
    # only the validator's member read fails.
    fixture = _zip_with_members(tmp_path / "method.zip", [("term_bank_1.json", b"[]")])

    def _raise_not_implemented(*args: object, **kwargs: object) -> None:
        raise NotImplementedError("compression type 9 (deflate64)")

    monkeypatch.setattr(zipfile.ZipFile, "open", _raise_not_implemented)
    with pytest.raises(BridgeProtocolError) as deflate64:
        resources._validate_zip_streamed(
            fixture,
            resources._Operation("deflate64"),
            member_limit=None,
            total_limit=_ENGINE_TOTAL_LIMIT,
            file_limit=None,
            require_root_index=False,
        )
    assert deflate64.value.code == "resource_archive_unsupported_compression"

    # A missing bz2/lzma module (RuntimeError under Chaquopy) maps to the same code.
    def _raise_missing_module(*args: object, **kwargs: object) -> None:
        raise RuntimeError("Compression requires the (missing) bz2 module")

    monkeypatch.setattr(zipfile.ZipFile, "open", _raise_missing_module)
    with pytest.raises(BridgeProtocolError) as missing_bz2:
        resources._validate_zip_streamed(
            fixture,
            resources._Operation("missing-bz2"),
            member_limit=None,
            total_limit=_ENGINE_TOTAL_LIMIT,
            file_limit=None,
            require_root_index=False,
        )
    assert missing_bz2.value.code == "resource_archive_unsupported_compression"


@pytest.mark.parametrize(
    "compression_error",
    [
        NotImplementedError("compression type 9 (deflate64)"),
        RuntimeError("Compression requires the (missing) bz2 module"),
    ],
    ids=["deflate64", "missing-module"],
)
def test_dictionary_preflight_preserves_unsupported_compression_taxonomy(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    compression_error: Exception,
) -> None:
    source = _yomitan_zip(
        tmp_path / "preflight-method.zip",
        term="猫",
        meaning="cat",
        revision="1",
    )

    def raise_unsupported(*_args: object, **_kwargs: object) -> None:
        raise compression_error

    monkeypatch.setattr(zipfile.ZipFile, "open", raise_unsupported)
    with pytest.raises(BridgeProtocolError) as failure:
        resources.preflight_dictionary(
            {
                "operationId": f"preflight-{type(compression_error).__name__.lower()}",
                "sourcePath": str(source),
            }
        )

    assert failure.value.code == "resource_archive_unsupported_compression"


def test_streamed_zip_reports_genuine_corruption_with_exception_class(tmp_path: Path) -> None:
    garbage = tmp_path / "garbage.zip"
    garbage.write_bytes(b"this is definitely not a zip archive")
    with pytest.raises(BridgeProtocolError) as corrupt:
        resources._validate_zip_streamed(
            garbage,
            resources._Operation("garbage"),
            member_limit=None,
            total_limit=_ENGINE_TOTAL_LIMIT,
            file_limit=None,
            require_root_index=False,
        )
    assert corrupt.value.code == "invalid_resource_archive"
    # The residual corrupt message names the exception class for diagnosability.
    assert "BadZipFile" in str(corrupt.value)


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="importing the engine zip_safety module requires the runtime dependency set",
)
def test_engine_uncompressed_limit_is_single_source_of_truth() -> None:
    from anki_miner.services.dictionary.zip_safety import MAX_UNCOMPRESSED_BYTES

    assert resources._engine_uncompressed_limit() == 2 * 1024 * 1024 * 1024
    assert resources._engine_uncompressed_limit() == MAX_UNCOMPRESSED_BYTES


def test_cleanup_restores_crash_backup_and_removes_operation_leftovers(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = tmp_path / "files"
    home.mkdir()
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    backup = home / "resource-work" / "dictionary-backups" / "backup-recovered--crash"
    backup.mkdir(parents=True)
    (backup / "index.sqlite").write_bytes(b"sqlite fixture")
    leftover = home / "resource-work" / "operations" / "abandoned"
    leftover.mkdir(parents=True)
    (leftover / "partial").write_bytes(b"partial")

    decoded = decode_envelope(resources.cleanup_resources({}), expected_type="resource.cleanup.result")

    assert decoded.payload == {"clean": True}
    assert (home / "dicts" / "recovered" / "index.sqlite").read_bytes() == b"sqlite fixture"
    assert not leftover.exists()
    assert not backup.exists()


def test_cleanup_refuses_to_race_active_resource_work(
    initialized_bridge_home: Path,
) -> None:
    with resources._OPERATIONS.begin("still-running"):
        with pytest.raises(BridgeProtocolError) as failure:
            resources.cleanup_resources({})
        assert failure.value.code == "resource_operation_active"

    with resources._OPERATIONS.exclusive_cleanup():
        with pytest.raises(BridgeProtocolError) as failure:
            with resources._OPERATIONS.begin("started-too-late"):
                raise AssertionError("operation should not start during cleanup")
        assert failure.value.code == "resource_cleanup_active"


def test_boundary_routes_strict_resource_catalog_and_operation_cancel(
    initialized_bridge_home: Path,
) -> None:
    catalog = decode_envelope(
        boundary.dispatch(encode_message("resource.catalog.get", {})),
        expected_type="resource.catalog",
    )
    assert catalog.payload == resource_catalog.catalogs_payload()

    invalid = decode_envelope(
        boundary.dispatch(encode_message("resource.dictionary.list", {"extra": True})),
        expected_type="bridge.error",
    )
    assert invalid.payload["code"] == "invalid_resource_request"

    with resources._OPERATIONS.begin("active-resource") as operation:
        cancelled = decode_envelope(
            boundary.dispatch(
                encode_message(
                    "resource.operation.cancel",
                    {"operationId": "active-resource"},
                )
            ),
            expected_type="resource.operation.cancel.result",
        )
        assert cancelled.payload == {
            "operationId": "active-resource",
            "accepted": True,
        }
        assert operation.cancelled.is_set()


def test_resource_cancel_is_sticky_across_pre_registration_race() -> None:
    registry = resources._OperationRegistry()

    assert registry.cancel("future-operation") is True
    with registry.begin("future-operation") as operation:
        assert operation.cancelled.is_set()
        with pytest.raises(BridgeProtocolError) as cancelled:
            operation.check()
        assert cancelled.value.code == "resource_operation_cancelled"

    # Pending tombstones are bounded, and evicting an ancient never-started ID
    # cannot cancel an unrelated newly registered operation.
    for index in range(resources._MAX_PENDING_RESOURCE_CANCELLATIONS + 1):
        assert registry.cancel(f"pending-{index}") is True
    with registry.begin("pending-0") as evicted:
        assert not evicted.cancelled.is_set()
    with registry.begin(f"pending-{resources._MAX_PENDING_RESOURCE_CANCELLATIONS}") as newest:
        assert newest.cancelled.is_set()


def test_resource_bridge_has_no_eager_engine_imports() -> None:
    source = Path(resources.__file__).read_text(encoding="utf-8")
    prefix = source.split("def install_unidic", 1)[0]
    assert "from anki_miner" not in prefix
    assert "import anki_miner" not in prefix


def _local_home(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    home = tmp_path / "android-files"
    home.mkdir()
    monkeypatch.setattr(local_resources, "require_initialized", lambda: str(home))
    return home


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_frequency_import_is_indexed_inventory_visible_and_no_replace_by_default(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "frequency.csv"
    source.write_text("word,rank\n猫,10\n犬,20\n", encoding="utf-8")
    request = {
        "operationId": "frequency-one",
        "sourcePath": str(source),
        "sourceId": "fixture-freq",
        "sourceName": "Fixture Frequency",
        "sourceFormat": "csv",
        "overwrite": False,
    }

    imported = decode_envelope(
        local_resources.import_frequency(request),
        expected_type="resource.frequency.imported",
    )

    assert imported.payload["sourceId"] == "fixture-freq"
    assert imported.payload["sourceName"] == "Fixture Frequency"
    assert imported.payload["entryCount"] == 2
    final = home / "freqs" / "fixture-freq"
    assert (final / "index.sqlite").is_file()
    assert (final / "source.csv").read_text(encoding="utf-8") == source.read_text(encoding="utf-8")
    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert listed.payload["frequencies"] == [
        {
            "sourceId": "fixture-freq",
            "sourceName": "Fixture Frequency",
            "format": "csv",
            "entryCount": 2,
            "schemaOk": True,
            "schemaVersion": 3,
            "isCategorical": False,
            "rebuildSourcePath": str(home / "freqs" / "fixture-freq" / "source.csv"),
            "language": "ja",
        }
    ]

    with pytest.raises(BridgeProtocolError) as collision:
        local_resources.import_frequency({**request, "operationId": "frequency-two"})
    assert collision.value.code == "resource_already_installed"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_frequency_csv_import_with_callbacks_emits_no_progress(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # The CSV branch (_import_csv) never receives a progress callback --
    # attaching callbacks must not error and must produce no envelopes.
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "frequency.csv"
    source.write_text("word,rank\n猫,10\n犬,20\n", encoding="utf-8")
    callbacks = FakeCallbacks()

    decode_envelope(
        local_resources.import_frequency(
            {
                "operationId": "frequency-csv-progress",
                "sourcePath": str(source),
                "sourceId": "fixture-freq-csv",
                "sourceName": "Fixture Frequency",
                "sourceFormat": "csv",
                "overwrite": False,
            },
            callbacks=callbacks,
        ),
        expected_type="resource.frequency.imported",
    )

    assert callbacks.messages == []


# _rewrite_yomitan_banks (resources.py) unconditionally re-chunks every
# term_meta_bank_*.json into fresh ~4 MiB (_YOMITAN_BANK_CHUNK_BYTES) output
# banks before the frequency/pitch importers ever see the archive, so
# iter_banks' (file_idx, total) reflects post-rewrite bank *count*, not the
# number of banks in the source zip. Padding past one chunk is the only way
# to observe a real total > 1 from a small fixture.
_PROGRESS_PADDING_ENTRY_BYTES = 64 * 1024
_PROGRESS_PADDING_COUNT = 80  # ~5 MiB, past the 4 MiB rewrite chunk size


def _padded_frequency_zip(path: Path) -> Path:
    index = {"title": "Progress Frequency", "revision": "1", "format": 3, "frequencyMode": "rank"}
    rows = [
        ["猫", "freq", 10],
        ["犬", "freq", 20],
        *[[f"pad-{i}", "pad", "A" * _PROGRESS_PADDING_ENTRY_BYTES] for i in range(_PROGRESS_PADDING_COUNT)],
    ]
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("index.json", json.dumps(index, ensure_ascii=False))
        archive.writestr("term_meta_bank_1.json", json.dumps(rows, ensure_ascii=False))
    return path


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_frequency_zip_import_forwards_real_bank_progress_with_terminal_report(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _padded_frequency_zip(tmp_path / "progress-freq.zip")
    callbacks = FakeCallbacks()

    imported = decode_envelope(
        local_resources.import_frequency(
            {
                "operationId": "frequency-zip-progress",
                "sourcePath": str(source),
                "sourceId": "progress-freq",
                "sourceName": "Progress Frequency",
                "sourceFormat": "zip",
                "overwrite": False,
            },
            callbacks=callbacks,
        ),
        expected_type="resource.frequency.imported",
    )
    assert imported.payload["entryCount"] == 2

    envelopes = [message["payload"] for message in callbacks.messages]
    assert envelopes
    assert all(e["operationId"] == "frequency-zip-progress" for e in envelopes)
    assert all(e["phase"] == "importing" and e["kind"] == "items" for e in envelopes)
    pairs = [(e["current"], e["total"]) for e in envelopes]
    max_total = max(total for _, total in pairs)
    assert max_total > 1, "fixture padding should force iter_banks to emit more than one output bank"
    # A real, non-terminal (file_idx, total) from iter_banks -- not a
    # fabricated or stage-marker value.
    assert (1, max_total) in pairs
    # ... and the trailing terminal (total, total) "Done" report.
    assert pairs[-1] == (max_total, max_total)


def _pitch_bank_entry(term: str, reading: str) -> list:
    return [term, "pitch", {"reading": reading, "pitches": [{"position": 0}]}]


def _padded_pitch_zip(path: Path) -> Path:
    index = {"title": "Progress Pitch", "revision": "1", "format": 3}
    rows = [
        _pitch_bank_entry("猫", "ねこ"),
        _pitch_bank_entry("犬", "いぬ"),
        *[[f"pad-{i}", "pad", "A" * _PROGRESS_PADDING_ENTRY_BYTES] for i in range(_PROGRESS_PADDING_COUNT)],
    ]
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("index.json", json.dumps(index, ensure_ascii=False))
        archive.writestr("term_meta_bank_1.json", json.dumps(rows, ensure_ascii=False))
    return path


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_pitch_zip_import_forwards_real_bank_progress_with_terminal_report(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _padded_pitch_zip(tmp_path / "progress-pitch.zip")
    callbacks = FakeCallbacks()

    imported = decode_envelope(
        local_resources.import_pitch(
            {
                "operationId": "pitch-zip-progress",
                "sourcePath": str(source),
                "sourceId": "progress-pitch",
                "sourceName": "Progress Pitch",
                "sourceFormat": "zip",
                "overwrite": False,
            },
            callbacks=callbacks,
        ),
        expected_type="resource.pitch.imported",
    )
    assert imported.payload["entryCount"] == 2

    envelopes = [message["payload"] for message in callbacks.messages]
    assert envelopes
    assert all(e["operationId"] == "pitch-zip-progress" for e in envelopes)
    assert all(e["phase"] == "importing" and e["kind"] == "items" for e in envelopes)
    pairs = [(e["current"], e["total"]) for e in envelopes]
    max_total = max(total for _, total in pairs)
    assert max_total > 1, "fixture padding should force iter_banks to emit more than one output bank"
    assert (1, max_total) in pairs
    assert pairs[-1] == (max_total, max_total)


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
@pytest.mark.parametrize("oversized_field", ["title", "revision"])
def test_frequency_import_rejects_oversized_metadata_before_publication(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    oversized_field: str,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    oversized = "x" * 4097
    source = _yomitan_meta_bank_zip(
        tmp_path / f"oversized-{oversized_field}.zip",
        entry=["猫", "freq", 10],
        frequency_mode="rank",
        title=oversized if oversized_field == "title" else "Frequency Fixture",
        revision=oversized if oversized_field == "revision" else "1",
    )

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.import_frequency(
            {
                "operationId": f"frequency-oversized-{oversized_field}",
                "sourcePath": str(source),
                "sourceId": "oversized-frequency",
                "sourceName": "Picked frequency",
                "sourceFormat": "zip",
                "overwrite": False,
            }
        )

    assert failure.value.code == "frequency_import_failed"
    assert not (home / "freqs" / "oversized-frequency").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_v018_pitch_csv_is_migrated_without_removing_released_files(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    legacy = home / "pitch_accent.csv"
    legacy.write_text(
        "reading,kanji,pattern,nasal,devoice\nねこ,猫,1,,\n",
        encoding="utf-8",
    )
    sidecar = home / "pitch_accent.android-resource.json"
    sidecar.write_text(
        json.dumps(
            {
                "schemaVersion": 1,
                "sourceName": "Released v0.1.8 pitch",
                "sourceRevision": "",
                "sourceFormat": "csv",
                "entryCount": 1,
                "fileSizeBytes": legacy.stat().st_size,
                "fileSha256": hashlib.sha256(legacy.read_bytes()).hexdigest(),
            }
        ),
        encoding="utf-8",
    )
    released_csv = legacy.read_bytes()
    released_sidecar = sidecar.read_bytes()

    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )

    assert listed.payload["pitchSources"] == [
        {
            "sourceId": "legacy-pitch",
            "sourceName": "Pitch Accent",
            "sourceRevision": "",
            "format": "csv",
            "entryCount": 1,
            "schemaOk": True,
            "schemaVersion": 3,
            "rebuildSourcePath": str(home / "pitch" / "legacy-pitch" / "source.csv"),
            "language": "ja",
        }
    ]
    migrated = home / "pitch" / "legacy-pitch" / "index.sqlite"
    assert migrated.is_file()
    first_inode = migrated.stat().st_ino
    assert legacy.read_bytes() == released_csv
    assert sidecar.read_bytes() == released_sidecar

    local_resources.list_local_resources({})

    assert migrated.stat().st_ino == first_inode
    assert legacy.read_bytes() == released_csv
    assert sidecar.read_bytes() == released_sidecar


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_pitch_csv_import_publishes_its_own_slot_and_inventory(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "pitch.tsv"
    source.write_text(
        "reading\tkanji\tpattern\tnasal\tdevoice\nねこ\t猫\t1\t\t\n",
        encoding="utf-8",
    )

    imported = decode_envelope(
        local_resources.import_pitch(
            {
                "operationId": "pitch-one",
                "sourcePath": str(source),
                "sourceId": "fixture-pitch",
                "sourceName": "Fixture Pitch",
                "sourceFormat": "tsv",
                "overwrite": False,
            }
        ),
        expected_type="resource.pitch.imported",
    )

    assert imported.payload["sourceId"] == "fixture-pitch"
    assert imported.payload["entryCount"] == 1
    assert imported.payload["sourceName"] == "Fixture Pitch"
    # A pitch source is now a per-source index under the pitch root, exactly
    # like a frequency source; there is no canonical single CSV any more.
    assert (home / "pitch" / "fixture-pitch" / "index.sqlite").is_file()
    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert listed.payload["pitchSources"] == [
        {
            "sourceId": "fixture-pitch",
            "sourceName": "Fixture Pitch",
            "sourceRevision": "",
            "format": "csv",
            "entryCount": 1,
            "schemaOk": True,
            "schemaVersion": 3,
            # The persisted copy keeps the *input* suffix, which is not the
            # reported format: this fixture is imported from a .tsv.
            "rebuildSourcePath": str(home / "pitch" / "fixture-pitch" / "source.tsv"),
            "language": "ja",
        }
    ]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="pitch validation requires the runtime engine dependency set",
)
def test_malformed_pitch_slot_is_exposed_for_same_id_replacement(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    slot = home / "pitch" / "broken"
    slot.mkdir(parents=True)
    (slot / "index.sqlite").write_bytes(b"\xff")

    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )

    assert listed.payload["pitchSources"] == [
        {
            "sourceId": "broken",
            "sourceName": "broken",
            "sourceRevision": "",
            "format": "unknown",
            "entryCount": 0,
            "schemaOk": False,
            "schemaVersion": 0,
            "rebuildSourcePath": None,
            "language": "ja",
        }
    ]


def _ajt_audio_zip(
    path: Path,
    audio_bytes: bytes = b"fixture mp3",
    root: str = "fixture-pack",
) -> Path:
    index = {
        "headwords": {"猫": ["cat.mp3"]},
        "files": {"cat.mp3": {"kana_reading": "ねこ"}},
    }
    prefix = f"{root}/" if root else ""
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr(f"{prefix}index.json", json.dumps(index, ensure_ascii=False))
        archive.writestr(f"{prefix}media/cat.mp3", audio_bytes)
    return path


def _collection_members(root: str = "user_files") -> dict[str, bytes]:
    """Two upstream-shaped packs under *root*, as archive member -> bytes.

    Mirrors the local-audio-yomichan layout: an ajt pack (index.json + media/)
    beside an nhk16 pack (entries.json + audio/).
    """
    index = json.dumps(
        {"headwords": {"猫": ["cat.mp3"]}, "files": {"cat.mp3": {"kana_reading": "ねこ"}}},
        ensure_ascii=False,
    ).encode("utf-8")
    prefix = f"{root}/" if root else ""
    return {
        f"{prefix}jpod_files/index.json": index,
        f"{prefix}jpod_files/media/cat.mp3": b"jpod audio",
        f"{prefix}nhk16_files/entries.json": b"[]",
        f"{prefix}nhk16_files/audio/20170616125910.mp3": b"nhk audio",
    }


def _zip_of(path: Path, members: dict[str, bytes]) -> Path:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, data in members.items():
            archive.writestr(name, data)
    return path


def _tar_xz_of(path: Path, members: dict[str, bytes]) -> Path:
    with tarfile.open(path, "w:xz") as archive:
        for name, data in members.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
    return path


def _tar_of(path: Path, members: dict[str, bytes]) -> Path:
    """Uncompressed tar -- raw bytes on disk equal logical member bytes 1:1.

    Used where a test needs the extractor's raw-stream-position progress
    (``_extract_audio_tar``) to advance in predictable steps: xz/gzip
    compression ratios make the relationship between logical content size and
    on-disk (and therefore ``stream.tell()``) position unpredictable, and
    highly-repetitive filler content (the cheapest way to pad a fixture)
    compresses away to almost nothing.
    """
    with tarfile.open(path, "w:") as archive:
        for name, data in members.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
    return path


# tarfile's streaming reader (``_Stream``) pulls raw bytes from the underlying
# fileobj in fixed ``tarfile.RECORDSIZE`` (10240-byte) chunks regardless of
# compression, so a fixture must clear a few multiples of that before
# ``_extract_audio_tar``'s ``stream.tell()``-based progress shows more than
# one step. These files are never referenced by index.json/entries.json --
# the ajt/nhk16 pack parsers only follow what the index points at, so orphan
# media under a pack's own media/ directory is inert filler.
_TAR_PROGRESS_PAD_ENTRY_BYTES = 6 * 1024
_TAR_PROGRESS_PAD_COUNT = 6


def _padded_collection_members(root: str = "user_files") -> dict[str, bytes]:
    members = dict(_collection_members(root))
    prefix = f"{root}/" if root else ""
    for index in range(_TAR_PROGRESS_PAD_COUNT):
        members[f"{prefix}jpod_files/media/pad-{index}.mp3"] = bytes(_TAR_PROGRESS_PAD_ENTRY_BYTES)
    return members


def test_audio_archive_kind_reads_the_container_from_its_bytes(tmp_path: Path) -> None:
    members = {"index.json": b"{}"}
    zipped = _zip_of(tmp_path / "named-wrong.tar.xz", members)
    tarred_xz = _tar_xz_of(tmp_path / "named-wrong.zip", members)
    tarred_gzip = tmp_path / "collection.tar.gz"
    tarred_plain = tmp_path / "collection.tar"
    for path, mode in ((tarred_gzip, "w:gz"), (tarred_plain, "w:")):
        with tarfile.open(path, mode) as archive:
            info = tarfile.TarInfo("index.json")
            info.size = 2
            archive.addfile(info, io.BytesIO(b"{}"))
    plain = tmp_path / "notes.txt"
    plain.write_bytes(b"not an archive at all")

    assert local_resources._audio_archive_kind(zipped) == "zip"
    assert local_resources._audio_archive_kind(tarred_xz) == "tar"
    assert local_resources._audio_archive_kind(tarred_gzip) == "tar"
    assert local_resources._audio_archive_kind(tarred_plain) == "tar"
    with pytest.raises(BridgeProtocolError) as failure:
        local_resources._audio_archive_kind(plain)
    assert failure.value.code == "resource_archive_unrecognized"


@pytest.mark.parametrize(
    "contents",
    [
        b"PK\x03\x04not-a-zip",
        b"\xfd7zXZ\x00not-xz",
        b"\x1f\x8bnot-gzip",
        bytes(257) + b"ustar" + bytes(100),
    ],
)
def test_audio_archive_recognized_but_corrupt_keeps_invalid_code(
    tmp_path: Path,
    contents: bytes,
) -> None:
    source = tmp_path / "corrupt.archive"
    source.write_bytes(contents)

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources._extract_audio_archive(
            source,
            tmp_path / "extracted",
            resources._Operation("audio-corrupt"),
        )

    assert failure.value.code == "invalid_resource_archive"


def test_audio_pack_prefix_refuses_to_widen_the_extraction(tmp_path: Path) -> None:
    assert local_resources._audio_pack_prefix("") == ()
    assert local_resources._audio_pack_prefix("user_files/jpod_files") == (
        "user_files",
        "jpod_files",
    )
    for escape in ("../elsewhere", "/absolute", "user_files/../../etc", 7):
        with pytest.raises(BridgeProtocolError) as failure:
            local_resources._audio_pack_prefix(escape)
        assert failure.value.code == "invalid_resource_request"


def test_audio_member_guard_admits_the_real_collection_nhk16_index() -> None:
    # The 2023-06-11 upstream collection ships nhk16 entries.json at 43,944,140
    # bytes. The JSON ceiling must clear the file users actually download, or
    # every pack in the collection is rejected at preflight.
    parts = ("user_files", "nhk16_files", "entries.json")
    assert local_resources._accept_audio_member(parts, 43_944_140, set()) == local_resources._AUDIO_JSON_LIMIT


def test_audio_member_guard_names_an_oversized_member() -> None:
    parts = ("user_files", "nhk16_files", "entries.json")
    with pytest.raises(BridgeProtocolError, match="oversized") as failure:
        local_resources._accept_audio_member(parts, local_resources._AUDIO_JSON_LIMIT + 1, set())
    assert failure.value.code == "resource_archive_member_oversized"


@pytest.mark.parametrize("mode", ["extract", "project"])
def test_audio_zip_preflights_member_count_before_zipfile_allocation(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    mode: str,
) -> None:
    monkeypatch.setattr(local_resources, "_AUDIO_MEMBER_LIMIT", 2)
    members = {f"pack/{index}.mp3": b"a" for index in range(3)}
    source = _zip_of(tmp_path / "many.zip", members)

    class ZipFileMustNotBeConstructed:
        def __init__(self, *_args: object, **_kwargs: object) -> None:
            raise AssertionError("ZipFile allocated before EOCD count preflight")

    monkeypatch.setattr(local_resources.zipfile, "ZipFile", ZipFileMustNotBeConstructed)
    destination = tmp_path / mode
    with pytest.raises(BridgeProtocolError, match="member count") as failure:
        if mode == "extract":
            local_resources._extract_audio_zip(
                source,
                destination,
                resources._Operation("audio-many-extract"),
                (),
            )
        else:
            local_resources._project_audio_zip(
                source,
                destination,
                resources._Operation("audio-many-project"),
                {".mp3"},
            )
    assert failure.value.code == "resource_archive_member_count"


def test_audio_extract_zip_progress_total_is_stable_and_reaches_terminal(tmp_path: Path) -> None:
    source = _zip_of(tmp_path / "collection.zip", _collection_members())
    destination = tmp_path / "extracted"
    reports: list[tuple[int, int]] = []

    local_resources._extract_audio_zip(
        source,
        destination,
        resources._Operation("audio-zip-progress"),
        ("user_files", "jpod_files"),
        progress=lambda current, total: reports.append((current, total)),
    )

    assert reports
    totals = {total for _current, total in reports}
    assert len(totals) == 1, "ZIP's two-pass declared_total must not change across reports"
    (total,) = totals
    assert total > 0
    assert any(current < total for current, _total in reports)
    assert reports[-1] == (total, total)


def test_audio_extract_tar_progress_total_is_stable_and_reaches_terminal(tmp_path: Path) -> None:
    # Regression test for a Critical review finding on the original
    # implementation: _extract_audio_tar grew a running "declared_total" by
    # each member's own size immediately before copying that same member, so
    # current == total on literally every report -- a permanently full,
    # motionless progress bar for the whole extraction, and (since every
    # report looked terminal) the reporter's throttle-bypass fired on every
    # single call. The fix reports the archive's fixed stat size as total and
    # the underlying raw stream's consumed position as current.
    source = _tar_of(tmp_path / "collection.tar", _padded_collection_members())
    destination = tmp_path / "extracted"
    reports: list[tuple[int, int]] = []

    local_resources._extract_audio_tar(
        source,
        destination,
        resources._Operation("audio-tar-progress"),
        ("user_files", "jpod_files"),
        progress=lambda current, total: reports.append((current, total)),
    )

    assert reports
    totals = {total for _current, total in reports}
    assert len(totals) == 1, "tar's whole-archive total must not change across reports"
    (total,) = totals
    assert total == source.stat().st_size
    assert any(
        current < total for current, _total in reports
    ), "the old per-member-growing total made current == total on every single report"
    assert reports[-1] == (total, total)
    assert all(
        reports[index][0] <= reports[index + 1][0] for index in range(len(reports) - 1)
    ), "current must be monotonically non-decreasing"


def test_audio_extractor_names_a_total_size_rejection(tmp_path: Path) -> None:
    source = _zip_of(tmp_path / "empty-total.zip", {"pack/empty.mp3": b""})
    destination = tmp_path / "extracted"
    with pytest.raises(BridgeProtocolError, match="expands beyond") as failure:
        local_resources._extract_audio_zip(
            source,
            destination,
            resources._Operation("audio-total"),
            (),
        )
    assert failure.value.code == "resource_archive_expands_too_large"


@pytest.mark.parametrize("mode", ["extract", "project"])
def test_audio_tar_rejects_crossing_member_before_materialization(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    mode: str,
) -> None:
    monkeypatch.setattr(local_resources, "_AUDIO_TOTAL_LIMIT", 3)
    source = _tar_xz_of(
        tmp_path / "crossing.tar.xz",
        {
            "pack/first.mp3": b"aa",
            "pack/crossing.mp3": b"bb",
        },
    )
    destination = tmp_path / mode

    with pytest.raises(BridgeProtocolError, match="expands beyond") as failure:
        if mode == "extract":
            local_resources._extract_audio_tar(
                source,
                destination,
                resources._Operation("audio-tar-total-extract"),
                (),
            )
        else:
            local_resources._project_audio_tar(
                source,
                destination,
                resources._Operation("audio-tar-total-project"),
                {".mp3"},
            )

    assert failure.value.code == "resource_archive_expands_too_large"
    assert (destination / "pack" / "first.mp3").exists()
    assert not (destination / "pack" / "crossing.mp3").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_audio_pack_root_detection_rejects_indexless_candidates_while_streaming(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from anki_miner.services.audio_packs import formats

    projected = tmp_path / "projected"
    for index in range(4):
        (projected / f"pack-{index}").mkdir(parents=True)
    detected: list[Path] = []

    def detect(child: Path) -> str:
        detected.append(child)
        if len(detected) > 3:
            raise AssertionError("candidate roots were materialized past the rejection point")
        return "jpod_legacy"

    monkeypatch.setattr(local_resources, "_AUDIO_PACK_CANDIDATE_LIMIT", 2, raising=False)
    monkeypatch.setattr(formats, "detect_pack_format", detect)

    with pytest.raises(BridgeProtocolError, match="too many packs") as failure:
        local_resources._detect_audio_pack_roots(projected)

    assert failure.value.code == "resource_archive_member_count"
    assert len(detected) == 3


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
@pytest.mark.parametrize("build", [_zip_of, _tar_xz_of], ids=["zip", "tar.xz"])
def test_audio_pack_preflight_reports_every_pack_in_the_collection(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    build,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = build(tmp_path / "collection", _collection_members())

    preflight = decode_envelope(
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-collection",
                "sourcePath": str(source),
                "displayName": "local-yomichan-audio-collection",
            }
        ),
        expected_type="resource.audiopack.preflighted",
    )

    assert preflight.payload == {
        "packs": [
            {"packId": "jpod", "packPath": "user_files/jpod_files", "format": "ajt"},
            {"packId": "nhk16", "packPath": "user_files/nhk16_files", "format": "nhk16"},
        ]
    }


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_preflight_clears_the_real_collection_index_size(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Regression: the upstream collection's nhk16 entries.json is 43,944,140
    # bytes, which the former 32 MiB JSON ceiling rejected — every import of
    # the collection failed at preflight on a limit no user could see.
    _local_home(tmp_path, monkeypatch)
    members = _collection_members()
    members["user_files/nhk16_files/entries.json"] = bytes(43_944_140)
    source = _zip_of(tmp_path / "collection.zip", members)

    preflight = decode_envelope(
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-real-index",
                "sourcePath": str(source),
                "displayName": "local-yomichan-audio-collection",
            }
        ),
        expected_type="resource.audiopack.preflighted",
    )

    assert [pack["packId"] for pack in preflight.payload["packs"]] == ["jpod", "nhk16"]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_preflight_descends_a_wrapper_directory(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _zip_of(tmp_path / "wrapped.zip", _collection_members("release/user_files"))

    preflight = decode_envelope(
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-wrapped",
                "sourcePath": str(source),
                "displayName": "wrapped.zip",
            }
        ),
        expected_type="resource.audiopack.preflighted",
    )

    assert [pack["packId"] for pack in preflight.payload["packs"]] == ["jpod", "nhk16"]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_preflight_names_an_archive_that_holds_no_pack(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _zip_of(tmp_path / "wrong.zip", {"notes/readme.txt": b"nothing to import"})

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-empty",
                "sourcePath": str(source),
                "displayName": "wrong.zip",
            }
        )

    assert failure.value.code == "audio_pack_none_detected"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_import_extracts_only_the_chosen_pack(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = _tar_xz_of(tmp_path / "collection.tar.xz", _collection_members())

    imported = decode_envelope(
        local_resources.import_audio_pack(
            {
                "operationId": "audio-chosen",
                "sourcePath": str(source),
                "packId": "jpod",
                "packPath": "user_files/jpod_files",
                "overwrite": False,
            }
        ),
        expected_type="resource.audiopack.imported",
    )

    assert imported.payload["packId"] == "jpod"
    assert imported.payload["format"] == "ajt"
    content = home / "audio_packs" / "jpod" / "content"
    assert [path.name for path in sorted(content.rglob("*.mp3"))] == ["cat.mp3"]
    assert not (home / "audio_packs" / "nhk16").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_import_reports_hash_and_extract_byte_progress_then_finalizes(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Full-pipeline smoke coverage that progress is wired end to end. The
    # reporter's own 200ms throttle collapses most intermediate reports for a
    # fixture this small/fast -- current == total on nearly everything here is
    # expected throttle behavior, not a signal about the extractors'
    # total-computation correctness. That precise regression coverage lives
    # in the direct _extract_audio_zip/_extract_audio_tar tests below, which
    # bypass the reporter (and its throttle) entirely.
    _local_home(tmp_path, monkeypatch)
    source = _tar_xz_of(tmp_path / "collection.tar.xz", _collection_members())
    callbacks = FakeCallbacks()

    imported = decode_envelope(
        local_resources.import_audio_pack(
            {
                "operationId": "audio-progress",
                "sourcePath": str(source),
                "packId": "jpod",
                "packPath": "user_files/jpod_files",
                "overwrite": False,
            },
            callbacks=callbacks,
        ),
        expected_type="resource.audiopack.imported",
    )
    assert imported.payload["packId"] == "jpod"

    envelopes = [message["payload"] for message in callbacks.messages]
    assert envelopes
    assert all(e["operationId"] == "audio-progress" for e in envelopes)

    importing = [e for e in envelopes if e["phase"] == "importing"]
    assert importing
    assert all(e["kind"] == "bytes" for e in importing)
    assert all(e["current"] <= e["total"] for e in importing if e["total"] > 0)

    assert envelopes[-1] == {
        "operationId": "audio-progress",
        "phase": "finalizing",
        "kind": "items",
        "current": 0,
        "total": 0,
    }


class _CancelOnFirstProgress(FakeCallbacks):
    """Cancels the operation from inside the first onProgress callback.

    Exercises that a reporter wired to callbacks does not interfere with (or
    swallow) the operation's own cooperative cancellation check.
    """

    def __init__(self, operation_id: str) -> None:
        super().__init__()
        self._operation_id = operation_id
        self._cancelled = False

    def onProgress(self, message: str) -> None:
        super().onProgress(message)
        if not self._cancelled:
            self._cancelled = True
            resources._OPERATIONS.cancel(self._operation_id)


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_import_cancel_still_works_with_callbacks_attached(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = _tar_xz_of(tmp_path / "collection.tar.xz", _collection_members())
    operation_id = "audio-cancel-progress"
    callbacks = _CancelOnFirstProgress(operation_id)

    with pytest.raises(BridgeProtocolError) as cancelled:
        local_resources.import_audio_pack(
            {
                "operationId": operation_id,
                "sourcePath": str(source),
                "packId": "jpod",
                "packPath": "user_files/jpod_files",
                "overwrite": False,
            },
            callbacks=callbacks,
        )

    assert cancelled.value.code == "resource_operation_cancelled"
    assert callbacks.messages, "cancellation must fire after at least one progress report"
    assert not (home / "audio_packs" / "jpod").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_preflight_derives_id_without_copying_or_importing(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "picked-name.zip", root="nhk16_files")

    monkeypatch.setattr(
        resources,
        "_copy_archive",
        lambda *_args, **_kwargs: (_ for _ in ()).throw(
            AssertionError("preflight must read the staged archive in place")
        ),
    )

    preflight = decode_envelope(
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-preflight",
                "sourcePath": str(source),
                "displayName": "picked-name.zip",
            }
        ),
        expected_type="resource.audiopack.preflighted",
    )

    assert preflight.payload == {"packs": [{"packId": "nhk16", "packPath": "nhk16_files", "format": "ajt"}]}
    assert not (home / "audio_packs").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_preflight_uses_display_name_stem_for_flat_archive(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "staged.zip", root="")

    preflight = decode_envelope(
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-flat",
                "sourcePath": str(source),
                "displayName": "My Flat Audio.zip",
            }
        ),
        expected_type="resource.audiopack.preflighted",
    )

    assert preflight.payload == {"packs": [{"packId": "my-flat-audio", "packPath": "", "format": "ajt"}]}


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_preflight_keeps_detectable_legacy_root_name(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "renamed.zip"
    with zipfile.ZipFile(source, "w") as archive:
        archive.writestr("jpod_files/ねこ - 猫.mp3", b"fixture mp3")

    preflight = decode_envelope(
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-legacy-root",
                "sourcePath": str(source),
                "displayName": "renamed.zip",
            }
        ),
        expected_type="resource.audiopack.preflighted",
    )

    assert preflight.payload == {"packs": [{"packId": "jpod", "packPath": "jpod_files", "format": "jpod_legacy"}]}


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_preflight_rejects_reserved_derived_id(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "staged.zip", root="jpod101")

    with pytest.raises(BridgeProtocolError, match="reserved") as failure:
        local_resources.preflight_audio_pack(
            {
                "operationId": "audio-reserved",
                "sourcePath": str(source),
                "displayName": "ignored.zip",
            }
        )

    assert failure.value.code == "audio_pack_id_reserved"


@pytest.mark.parametrize("storage_errno", [errno.ENOSPC, getattr(errno, "EDQUOT", 122)])
def test_audio_extractor_reports_storage_exhaustion(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    storage_errno: int,
) -> None:
    source = _ajt_audio_zip(tmp_path / "audio-storage.zip")

    def storage_full(_stream: object, _content: bytes) -> None:
        raise OSError(storage_errno, "storage exhausted")

    monkeypatch.setattr(resources, "_write_all", storage_full)
    with pytest.raises(BridgeProtocolError) as failure:
        local_resources._extract_audio_archive(
            source,
            tmp_path / "extracted",
            resources._Operation("audio-storage"),
        )

    assert failure.value.code == "insufficient_storage"


@pytest.mark.parametrize(
    ("failure_site", "storage_errno"),
    [
        ("open", errno.ENOSPC),
        ("open", getattr(errno, "EDQUOT", 122)),
        ("fsync", errno.ENOSPC),
        ("fsync", getattr(errno, "EDQUOT", 122)),
    ],
)
def test_imported_file_fsync_reports_storage_exhaustion(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    failure_site: str,
    storage_errno: int,
) -> None:
    imported = tmp_path / "index.sqlite"
    imported.write_bytes(b"sqlite")

    def storage_full(*_args: object, **_kwargs: object) -> None:
        raise OSError(storage_errno, "storage exhausted")

    monkeypatch.setattr(local_resources.os, failure_site, storage_full)

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources._fsync_file(imported)

    assert failure.value.code == "insufficient_storage"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_sqlite_full_reports_insufficient_storage(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from anki_miner.services.audio_packs import importer

    _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "audio-sqlite-full.zip")

    def sqlite_full(*_args: object, **_kwargs: object) -> None:
        raise sqlite3.OperationalError("database or disk is full")

    monkeypatch.setattr(importer, "import_audio_pack", sqlite_full)

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.import_audio_pack(
            {
                "operationId": "audio-sqlite-full",
                "sourcePath": str(source),
                "packId": "fixture-pack",
                "packPath": "fixture-pack",
                "overwrite": False,
            }
        )

    assert failure.value.code == "insufficient_storage"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_metadata_commit_reports_sqlite_full_as_insufficient_storage(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from anki_miner.services.audio_packs import storage

    _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "audio-metadata-full.zip")

    def sqlite_full(*_args: object, **_kwargs: object) -> None:
        raise sqlite3.OperationalError("database or disk is full")

    monkeypatch.setattr(storage, "write_meta", sqlite_full)

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.import_audio_pack(
            {
                "operationId": "audio-metadata-full",
                "sourcePath": str(source),
                "packId": "fixture-pack",
                "packPath": "fixture-pack",
                "overwrite": False,
            }
        )

    assert failure.value.code == "insufficient_storage"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_audio_index_open_reports_sqlite_full_as_insufficient_storage(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    def sqlite_full(*_args: object, **_kwargs: object) -> None:
        raise sqlite3.OperationalError("database or disk is full")

    monkeypatch.setattr(local_resources.sqlite3, "connect", sqlite_full)

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources._validate_audio_index(
            tmp_path / "index.sqlite",
            tmp_path / "content",
            resources._Operation("audio-index-full"),
        )

    assert failure.value.code == "insufficient_storage"


def test_audio_extractor_does_not_label_write_io_as_corrupt(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    source = _ajt_audio_zip(tmp_path / "audio-io.zip")
    monkeypatch.setattr(
        resources,
        "_write_all",
        lambda *_args: (_ for _ in ()).throw(OSError(errno.EIO, "write failed")),
    )

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources._extract_audio_archive(
            source,
            tmp_path / "extracted",
            resources._Operation("audio-io"),
        )

    assert failure.value.code == "resource_install_failed"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_zip_is_private_self_contained_and_inventory_visible(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "audio.zip")

    imported = decode_envelope(
        local_resources.import_audio_pack(
            {
                "operationId": "audio-one",
                "sourcePath": str(source),
                "packId": "fixture-pack",
                "packPath": "fixture-pack",
                "overwrite": False,
            }
        ),
        expected_type="resource.audiopack.imported",
    )

    assert imported.payload["format"] == "ajt"
    assert imported.payload["entryCount"] == 1
    final = home / "audio_packs" / "fixture-pack"
    assert (final / "content" / "media" / "cat.mp3").read_bytes() == b"fixture mp3"
    source.unlink()

    from anki_miner.services.audio_packs import storage

    meta = storage.read_meta(final / "index.sqlite")
    assert meta["pack_dir"] == str(final / "content")
    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert listed.payload["audioPacks"] == [
        {
            "packId": "fixture-pack",
            "sourceName": "fixture-pack",
            "format": "ajt",
            "entryCount": 1,
            "contentAvailable": True,
            "language": "ja",
        }
    ]


@pytest.mark.parametrize("corruption", ["missing-index", "empty-index", "wrong-pack-id"])
def test_audio_inventory_surfaces_corrupt_slot_for_replace_and_delete(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    corruption: str,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    slot = home / "audio_packs" / "broken-pack"
    slot.mkdir(parents=True)
    if corruption == "empty-index":
        (slot / "index.sqlite").touch()
    elif corruption == "wrong-pack-id":
        (slot / "index.sqlite").write_bytes(b"not read because the sidecar is fresh")
        (slot / "meta.json").write_text(
            json.dumps(
                {
                    "pack_id": "other-pack",
                    "source": "Other pack",
                    "format": "ajt",
                    "entry_count": "1",
                    "schema_version": "1",
                    "pack_dir": str(slot / "content"),
                }
            ),
            encoding="utf-8",
        )

    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )

    assert listed.payload["audioPacks"] == [
        {
            "packId": "broken-pack",
            "sourceName": "broken-pack",
            "format": "unknown",
            "entryCount": 0,
            "contentAvailable": False,
            "language": "ja",
        }
    ]

    deleted = decode_envelope(
        local_resources.delete_local_resource(
            {
                "operationId": f"delete-{corruption}",
                "kind": "audio-pack",
                "slotId": "broken-pack",
            }
        ),
        expected_type="resource.local.deleted",
    )
    assert deleted.payload["removed"] is True
    assert not slot.exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_fsyncs_media_before_publication(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "audio-durable.zip")
    synced: set[tuple[int, int]] = set()
    real_fsync = local_resources.os.fsync
    real_publish = local_resources._publish_indexed_dir

    def record_fsync(descriptor: int) -> None:
        value = local_resources.os.fstat(descriptor)
        synced.add((value.st_dev, value.st_ino))
        real_fsync(descriptor)

    def publish_after_media_sync(candidate: Path, **kwargs: object) -> None:
        media = (candidate / "content" / "media" / "cat.mp3").stat()
        assert (media.st_dev, media.st_ino) in synced
        real_publish(candidate, **kwargs)

    monkeypatch.setattr(local_resources.os, "fsync", record_fsync)
    monkeypatch.setattr(local_resources, "_publish_indexed_dir", publish_after_media_sync)

    local_resources.import_audio_pack(
        {
            "operationId": "audio-durable",
            "sourcePath": str(source),
            "packId": "fixture-pack",
            "packPath": "fixture-pack",
            "overwrite": False,
        }
    )


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_replacing_audio_pack_does_not_reuse_previous_run_cache(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from android_bridge import mining
    from android_bridge.audio_cache import _RunAudioCache
    from anki_miner.services.audio_packs.fetcher import LocalAudioPackFetcher

    home = _local_home(tmp_path, monkeypatch)
    first_source = _ajt_audio_zip(tmp_path / "audio-first.zip", b"first recording")
    request = {
        "operationId": "audio-first",
        "sourcePath": str(first_source),
        "packId": "fixture-pack",
        "packPath": "fixture-pack",
        "overwrite": False,
    }
    local_resources.import_audio_pack(request)

    installed = home / "audio_packs" / "fixture-pack"
    cache_root = home / "audio_cache" / "local_packs"

    def fetch_for_one_run() -> bytes:
        lifetime = _RunAudioCache(cache_root)
        fetcher = LocalAudioPackFetcher(
            db_path=installed / "index.sqlite",
            pack_dir=installed / "content",
            pack_id="fixture-pack",
            cache_dir=cache_root,
        )
        chain = mining._ExpressionAudioSourceChain([fetcher], cache_lifetime=lifetime)
        try:
            cached = chain.fetch("猫", "ねこ")
            assert cached is not None
            return cached.read_bytes()
        finally:
            chain.close()

    assert fetch_for_one_run() == b"first recording"
    assert list(cache_root.rglob("*")) == []

    replacement = _ajt_audio_zip(tmp_path / "audio-replacement.zip", b"corrected recording")
    local_resources.import_audio_pack(
        {
            **request,
            "operationId": "audio-replacement",
            "sourcePath": str(replacement),
            "overwrite": True,
        }
    )

    assert fetch_for_one_run() == b"corrected recording"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_corrupt_installed_pack_index_mines_gracefully_and_reports_diagnostics(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A pack whose sqlite index is corrupted AFTER import mines to None and is named.

    Kotlin's usable-only filter cannot catch out-of-band corruption between
    imports; the run must degrade gracefully and the close() summary must name
    the pack (id only — no terms, no paths).
    """
    from types import SimpleNamespace

    import anki_miner.config.paths as engine_paths
    from android_bridge import mining

    home = _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "audio.zip")
    local_resources.import_audio_pack(
        {
            "operationId": "audio-corrupt",
            "sourcePath": str(source),
            "packId": "fixture-pack",
            "packPath": "fixture-pack",
            "overwrite": False,
        }
    )

    installed = home / "audio_packs" / "fixture-pack"
    (installed / "index.sqlite").write_bytes(b"garbage, not a sqlite database")

    monkeypatch.setattr(engine_paths, "ANKI_MINER_HOME", home)
    notices: list[str] = []
    config = SimpleNamespace(
        expression_audio_chain=(SimpleNamespace(kind="pack", pack_id="fixture-pack", url=None, enabled=True),),
        anki_fields={"expression_audio": "Audio"},
        audio_packs_root=home / "audio_packs",
    )
    chain = mining._build_expression_audio_source_chain(config, diagnostic_callback=notices.append)
    assert chain is not None
    try:
        assert chain.fetch("猫", "ねこ") is None  # graceful, never raises
    finally:
        chain.close()

    # Either diagnosis is correct: "index unreadable" when the registry still
    # resolved the pack (sidecar meta), "enabled packs unavailable" when the
    # scan skipped it. Both must name the pack privately.
    assert len(notices) == 1
    assert notices[0].startswith("Expression audio:")
    assert "fixture-pack" in notices[0]
    assert "猫" not in notices[0]
    assert str(home) not in notices[0]


def _android_audio_db(path: Path, audio_bytes: bytes = b"fixture opus") -> Path:
    """Fixture android.db in the local-audio-yomichan layout: metadata rows in
    ``entries`` plus audio blobs in ``android``, keyed by (file, source)."""
    conn = sqlite3.connect(path)
    try:
        conn.executescript("""
            CREATE TABLE entries (
                id integer PRIMARY KEY NOT NULL,
                expression text NOT NULL,
                reading text,
                source text NOT NULL,
                speaker text,
                display text,
                file text NOT NULL
            );
            CREATE TABLE android (
                id integer PRIMARY KEY NOT NULL,
                file text NOT NULL,
                source text NOT NULL,
                data blob NOT NULL
            );
            """)
        conn.execute(
            "INSERT INTO entries (expression, reading, source, file) VALUES (?, ?, ?, ?)",
            ("猫", "ねこ", "jpod", "media/cat.opus"),
        )
        conn.execute(
            "INSERT INTO android (file, source, data) VALUES (?, ?, ?)",
            ("media/cat.opus", "jpod", audio_bytes),
        )
        conn.commit()
    finally:
        conn.close()
    return path


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_preflight_android_audio_db_lists_single_candidate(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _android_audio_db(tmp_path / "android.db")

    preflighted = decode_envelope(
        local_resources.preflight_audio_pack(
            {
                "operationId": "adb-preflight",
                "sourcePath": str(source),
                "displayName": "android.db",
            }
        ),
        expected_type="resource.audiopack.preflighted",
    )

    assert preflighted.payload["packs"] == [{"packId": "android", "packPath": "", "format": "android_db"}]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_import_android_audio_db_registers_metadata_only_pack(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from anki_miner.services.audio_packs import storage

    home = _local_home(tmp_path, monkeypatch)
    source = _android_audio_db(tmp_path / "android.db")

    imported = decode_envelope(
        local_resources.import_audio_pack(
            {
                "operationId": "adb-import",
                "sourcePath": str(source),
                "packId": "android",
                "packPath": "",
                "overwrite": False,
            }
        ),
        expected_type="resource.audiopack.imported",
    )

    assert imported.payload["packId"] == "android"
    assert imported.payload["format"] == "android_db"
    assert imported.payload["entryCount"] == 1

    final = home / "audio_packs" / "android"
    assert (final / "index.sqlite").is_file()
    assert (final / "android.db").is_file()
    assert not (final / "content").exists()
    # The registry meta must point INSIDE the published slot, never at the
    # caller's staged copy (which Kotlin deletes right after the import).
    meta = storage.read_meta(final / "index.sqlite")
    assert meta["format"] == "android_db"
    assert meta["source_db"] == str(final / "android.db")
    assert meta["pack_dir"] == str(final)
    # The staged source stays the caller's to clean up.
    assert source.is_file()

    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert listed.payload["audioPacks"] == [
        {
            "packId": "android",
            "sourceName": "android",
            "format": "android_db",
            "entryCount": 1,
            "contentAvailable": True,
            "language": "ja",
        }
    ]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_android_db_pack_serves_audio_through_the_chain(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from types import SimpleNamespace

    import anki_miner.config.paths as engine_paths
    from android_bridge import mining

    home = _local_home(tmp_path, monkeypatch)
    source = _android_audio_db(tmp_path / "android.db")
    local_resources.import_audio_pack(
        {
            "operationId": "adb-serve",
            "sourcePath": str(source),
            "packId": "android",
            "packPath": "",
            "overwrite": False,
        }
    )

    monkeypatch.setattr(engine_paths, "ANKI_MINER_HOME", home)
    config = SimpleNamespace(
        expression_audio_chain=(SimpleNamespace(kind="pack", pack_id="android", url=None, enabled=True),),
        anki_fields={"expression_audio": "Audio"},
        audio_packs_root=home / "audio_packs",
    )
    chain = mining._build_expression_audio_source_chain(config)
    assert chain is not None
    try:
        cached = chain.fetch("猫", "ねこ")
        assert cached is not None
        assert cached.suffix == ".opus"
        assert cached.read_bytes() == b"fixture opus"
    finally:
        chain.close()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_android_db_pack_with_missing_database_reports_unusable(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = _android_audio_db(tmp_path / "android.db")
    local_resources.import_audio_pack(
        {
            "operationId": "adb-missing",
            "sourcePath": str(source),
            "packId": "android",
            "packPath": "",
            "overwrite": False,
        }
    )
    (home / "audio_packs" / "android" / "android.db").unlink()

    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    (pack,) = listed.payload["audioPacks"]
    assert pack["packId"] == "android"
    assert pack["contentAvailable"] is False


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_incompatible_sqlite_file_is_rejected_by_preflight_and_import(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "notes.db"
    conn = sqlite3.connect(source)
    try:
        conn.execute("CREATE TABLE notes (id integer PRIMARY KEY, body text)")
        conn.commit()
    finally:
        conn.close()

    with pytest.raises(BridgeProtocolError) as preflight_failure:
        local_resources.preflight_audio_pack(
            {
                "operationId": "adb-bad-preflight",
                "sourcePath": str(source),
                "displayName": "notes.db",
            }
        )
    assert preflight_failure.value.code == "audio_pack_index_malformed"

    with pytest.raises(BridgeProtocolError) as import_failure:
        local_resources.import_audio_pack(
            {
                "operationId": "adb-bad-import",
                "sourcePath": str(source),
                "packId": "notes",
                "packPath": "",
                "overwrite": False,
            }
        )
    assert import_failure.value.code == "audio_pack_index_malformed"


def test_audio_pack_streaming_extractor_rejects_links(
    tmp_path: Path,
) -> None:
    linked = tmp_path / "linked-audio.zip"
    with zipfile.ZipFile(linked, "w") as archive:
        archive.writestr("index.json", "{}")
        info = zipfile.ZipInfo("media/link.mp3")
        info.create_system = 3
        info.external_attr = (stat.S_IFLNK | 0o777) << 16
        archive.writestr(info, "target")

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources._extract_audio_archive(
            linked,
            tmp_path / "extracted",
            resources._Operation("audio-link"),
        )
    assert failure.value.code == "unsafe_resource_archive"
    assert not (tmp_path / "extracted" / "media" / "link.mp3").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
@pytest.mark.parametrize(
    ("source_format", "content"),
    [
        ("txt", "一\n二\n三\n四\n"),
        (
            "json",
            json.dumps(
                {"words": [{"word": word, "status": "KNOWN"} for word in ("一", "二", "三", "四")]},
                ensure_ascii=False,
            ),
        ),
    ],
)
def test_known_words_limit_is_enforced_before_result_materialization(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    source_format: str,
    content: str,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / f"too-many-known-words.{source_format}"
    source.write_text(content, encoding="utf-8")
    from anki_miner.services import known_words_import

    monkeypatch.setattr(local_resources, "_MAX_KNOWN_WORDS", 3)

    def materialized_too_late(_words: object) -> object:
        raise AssertionError("known-word result materialized before count rejection")

    monkeypatch.setattr(known_words_import, "frozenset", materialized_too_late, raising=False)

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.preview_known_words(
            {
                "operationId": "known-words-limit",
                "sourcePath": str(source),
                "sourceFormat": source_format,
            }
        )

    assert failure.value.code == "known_words_import_failed"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_import_is_transactional_and_wordsets_are_bundled(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known.txt"
    source.write_text("# known words\n猫\n犬\n猫\n", encoding="utf-8")

    imported = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-one",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.imported",
    )
    assert imported.payload == {
        "format": "generic",
        "importedCount": 2,
        "newRowCount": 2,
        "totalEntries": 3,
        "isGeneric": True,
    }

    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert listed.payload["knownWords"] == {
        "totalCount": 2,
        "userCount": 2,
        "ankiCount": 0,
        "minedCount": 0,
        "schemaOk": True,
    }
    assert [item["wordsetId"] for item in listed.payload["wordsets"]] == [
        "surnames",
        "given-names",
        "place-names",
        "org-product",
    ]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_import_reports_copy_byte_progress_with_no_finalizing_phase(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known.txt"
    source.write_text("# known words\n猫\n犬\n猫\n", encoding="utf-8")
    source_size = source.stat().st_size
    callbacks = FakeCallbacks()

    imported = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-progress",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            },
            callbacks=callbacks,
        ),
        expected_type="resource.knownwords.imported",
    )
    assert imported.payload["importedCount"] == 2

    envelopes = [message["payload"] for message in callbacks.messages]
    assert envelopes
    assert all(e["operationId"] == "known-progress" for e in envelopes)
    # The vendored parser has no progress hook, so every envelope comes from
    # the copy loop -- all "importing"/"bytes" against the source file size,
    # and no finalizing phase (5e never transitions the reporter).
    assert all(e["phase"] == "importing" and e["kind"] == "bytes" for e in envelopes)
    assert all(e["total"] == source_size for e in envelopes)
    assert envelopes[-1]["current"] == source_size


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_import_with_no_callbacks_emits_nothing_and_does_not_error(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known-no-callbacks.txt"
    source.write_text("# known words\n猫\n", encoding="utf-8")

    imported = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-no-callbacks",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.imported",
    )
    assert imported.payload["importedCount"] == 1


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_import_uses_mining_normalization_before_preview_and_insert(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known-halfwidth.txt"
    source.write_text("ﾊﾟｿｺﾝ\nパソコン\n", encoding="utf-8")

    preview = decode_envelope(
        local_resources.preview_known_words(
            {
                "operationId": "known-halfwidth-preview",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.previewed",
    )
    imported = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-halfwidth-import",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.imported",
    )

    from anki_miner.services.known_word_db import KnownWordDB
    from anki_miner.utils.ja_normalize import normalize_for_tokenization

    mining_identity = normalize_for_tokenization("ﾊﾟｿｺﾝ")
    assert preview.payload["importedCount"] == 1
    assert preview.payload["sampleWords"] == [mining_identity]
    assert imported.payload["importedCount"] == 1
    assert imported.payload["newRowCount"] == 1
    assert KnownWordDB(home / "known_words.db").get_words_by_source("user") == {mining_identity}


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
@pytest.mark.parametrize(
    ("payload", "expected_format"),
    (
        (
            {
                "cards_vocabulary_jp_en": [
                    {
                        "spelling": "  食べる  ",
                        "reviews": [{"grade": "easy", "timestamp": 1}],
                    }
                ]
            },
            "jpdb",
        ),
        (
            {"words": [{"word": "  食べる  ", "status": "KNOWN"}]},
            "migaku_json",
        ),
    ),
)
def test_known_words_json_import_strips_words_and_reports_non_generic(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    payload: dict[str, object],
    expected_format: str,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / f"{expected_format}.json"
    source.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")

    imported = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": f"known-{expected_format}",
                "sourcePath": str(source),
                "sourceFormat": "json",
            }
        ),
        expected_type="resource.knownwords.imported",
    )

    assert imported.payload == {
        "format": expected_format,
        "importedCount": 1,
        "newRowCount": 1,
        "totalEntries": 1,
        "isGeneric": False,
    }
    from anki_miner.services.known_word_db import KnownWordDB

    assert KnownWordDB(home / "known_words.db").get_known_words() == {"食べる"}


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_jpdb_import_tolerates_mixed_timestamp_types(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A hand-edited export mixing str and int timestamps must import, not raise.

    ``_review_timestamp`` coerces a non-numeric timestamp to 0.0 so ``max()``
    never compares str against int. Android reaches that sort only through the
    streamed importer, which desktop's own test does not cover.
    """

    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "jpdb.json"
    source.write_text(
        json.dumps(
            {
                "cards_vocabulary_jp_en": [
                    {
                        "spelling": "食べる",
                        "reviews": [
                            {"grade": "okay", "timestamp": 100},
                            {"grade": "nothing", "timestamp": "2026-01-01"},
                        ],
                    }
                ]
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    imported = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-jpdb-mixed-timestamps",
                "sourcePath": str(source),
                "sourceFormat": "json",
            }
        ),
        expected_type="resource.knownwords.imported",
    )

    assert imported.payload["format"] == "jpdb"
    assert imported.payload["importedCount"] == 1

    from anki_miner.services.known_word_db import KnownWordDB

    assert KnownWordDB(home / "known_words.db").get_known_words() == {"食べる"}


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
@pytest.mark.parametrize(
    "separator",
    ("\r", "\n", "\v", "\f", "\x1c", "\x1d", "\x1e", "\x85", "\u2028", "\u2029"),
)
def test_known_words_import_rejects_embedded_line_separators(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    separator: str,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "embedded-separator.json"
    source.write_text(
        json.dumps(
            {"words": [{"word": f"犬{separator}猫", "status": "KNOWN"}]},
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.import_known_words(
            {
                "operationId": "known-embedded-separator",
                "sourcePath": str(source),
                "sourceFormat": "json",
            }
        )

    assert failure.value.code == "known_words_import_failed"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
@pytest.mark.parametrize(
    ("suffix", "content", "expected_code"),
    (
        # Valid JSON matching no known signature never falls through to the line reader.
        (".json", '{"unrelated": [1, 2, 3]}', "known_words_unrecognized"),
        # A recognized Migaku export, but nothing in it qualifies as known.
        (
            ".json",
            '{"words": [{"word": "食べる", "status": "LEARNING"}]}',
            "known_words_none_known",
        ),
    ),
)
def test_known_words_import_reports_the_parser_failure_class(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    suffix: str,
    content: str,
    expected_code: str,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / f"classified{suffix}"
    source.write_text(content, encoding="utf-8")

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.preview_known_words(
            {
                "operationId": "known-words-classified",
                "sourcePath": str(source),
                "sourceFormat": "json",
            }
        )

    assert failure.value.code == expected_code


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_import_reports_undecodable_bytes_as_unreadable(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = tmp_path / "undecodable.txt"
    # Fails every leg of the Japanese decode ladder (utf-8-sig, cp932, euc_jp) and
    # carries no UTF-16 BOM, which the ladder would honour first.
    source.write_bytes(b"\x81\xff")

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.preview_known_words(
            {
                "operationId": "known-words-undecodable",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        )

    assert failure.value.code == "known_words_unreadable"


def _kindle_vocab_db(path: Path) -> Path:
    with sqlite3.connect(path) as connection:
        connection.execute(
            "CREATE TABLE WORDS (id TEXT PRIMARY KEY, word TEXT, stem TEXT, lang TEXT,"
            " category INTEGER, timestamp INTEGER, profileid TEXT)"
        )
        connection.executemany(
            "INSERT INTO WORDS VALUES (?, ?, ?, ?, ?, 0, '')",
            [
                ("ja:食べた", "食べた", "食べる", "ja", 100),
                ("ja:犬", "犬", "犬", "ja", 0),
                ("de:Haus", "Haus", "Haus", "de", 100),
            ],
        )
    connection.close()
    return path


_LUTE_TERMS = (
    "term,parent,translation,language,tags,added,status,link_status,pronunciation\n"
    "食べる,,eat,Japanese,,2024-01-01,5,,\n"
    "犬,,dog,Japanese,,2024-01-01,1,,\n"
    "Haus,,house,German,,2024-01-01,99,,\n"
)


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
@pytest.mark.parametrize("language", ("ja", "de"))
def test_known_words_import_never_reads_kindle_or_lute_exports(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    language: str,
) -> None:
    """Kindle and Lute/LWT import are desktop-only; Android reads both files as before.

    The bounded parse Android calls is dispatched before the engine's Kindle
    SQLite sniff and never reaches its Lute/LWT term-table reader, so a
    ``vocab.db`` stays undecodable bytes and a Lute export stays a generic list
    of first cells (header included), whatever the mining language.
    """

    _local_home(tmp_path, monkeypatch)
    kindle = _kindle_vocab_db(tmp_path / "vocab.db")
    lute = tmp_path / "lute.csv"
    lute.write_text(_LUTE_TERMS, encoding="utf-8")

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.preview_known_words(
            {
                "operationId": f"known-kindle-{language}",
                "sourcePath": str(kindle),
                "sourceFormat": "txt",
                "language": language,
            }
        )
    assert failure.value.code == "known_words_unreadable"

    preview = decode_envelope(
        local_resources.preview_known_words(
            {
                "operationId": f"known-lute-{language}",
                "sourcePath": str(lute),
                "sourceFormat": "csv",
                "language": language,
            }
        ),
        expected_type="resource.knownwords.previewed",
    )
    assert preview.payload == {
        "format": "generic",
        "importedCount": 4,
        "totalEntries": 4,
        "isGeneric": True,
        "sampleWords": sorted({"term", "食べる", "犬", "Haus"}),
    }


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_import_accepts_cp932_generic_lists(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known-cp932.txt"
    source.write_bytes("食べる\n犬\n".encode("cp932"))

    imported = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-cp932",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.imported",
    )

    assert imported.payload == {
        "format": "generic",
        "importedCount": 2,
        "newRowCount": 2,
        "totalEntries": 2,
        "isGeneric": True,
    }
    from anki_miner.services.known_word_db import KnownWordDB

    assert KnownWordDB(home / "known_words.db").get_known_words() == {"食べる", "犬"}


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_preview_detects_format_without_mutating_database(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known.txt"
    source.write_text("# known words\n犬\n猫\n犬\n", encoding="utf-8")

    preview = decode_envelope(
        local_resources.preview_known_words(
            {
                "operationId": "known-preview",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.previewed",
    )

    assert preview.payload == {
        "format": "generic",
        "importedCount": 2,
        "totalEntries": 3,
        "isGeneric": True,
        "sampleWords": ["犬", "猫"],
    }
    assert not (home / "known_words.db").exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
def test_known_words_list_search_remove_export_and_scoped_resets(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    from anki_miner.services.known_word_db import KnownWordDB

    db_path = home / "known_words.db"
    database = KnownWordDB(db_path)
    database.initialize()
    database.add_words({"犬", "猫", "食べる"}, source="user")
    database.add_words({"既知"}, source="anki")
    database.add_words({"掘る"}, source="mined")

    # Every read below opens its own handle. KnownWordDB memoizes get_known_words
    # /get_words_by_source for its own lifetime and only invalidates on its OWN
    # writes, so a handle held across a bridge call -- which mutates through a
    # handle of its own -- would answer from a stale memo.
    def stored() -> KnownWordDB:
        return KnownWordDB(db_path)

    first = decode_envelope(
        local_resources.list_known_words({"operationId": "known-list-one", "query": "", "offset": 0, "limit": 2}),
        expected_type="resource.knownwords.listed",
    )
    assert first.payload == {
        "query": "",
        "offset": 0,
        "totalCount": 3,
        "words": ["犬", "猫"],
        "hasMore": True,
    }

    searched = decode_envelope(
        local_resources.list_known_words({"operationId": "known-list-search", "query": "食", "offset": 0, "limit": 50}),
        expected_type="resource.knownwords.listed",
    )
    assert searched.payload["words"] == ["食べる"]
    assert searched.payload["totalCount"] == 1

    removed = decode_envelope(
        local_resources.remove_known_words({"operationId": "known-remove", "words": ["猫", "既知"]}),
        expected_type="resource.knownwords.removed",
    )
    assert removed.payload == {"removedCount": 1}
    assert stored().get_words_by_source("user") == {"犬", "食べる"}
    assert stored().get_words_by_source("anki") == {"既知"}

    exported = decode_envelope(
        local_resources.export_known_words({"operationId": "known-export"}),
        expected_type="resource.knownwords.exported",
    )
    export_path = Path(exported.payload["exportPath"])
    assert export_path.read_text(encoding="utf-8") == "犬\n食べる\n"
    assert exported.payload["exportedCount"] == 2
    assert exported.payload["sizeBytes"] == export_path.stat().st_size

    rebuilt = decode_envelope(
        local_resources.reset_known_words({"operationId": "known-rebuild", "scope": "cache"}),
        expected_type="resource.knownwords.reset",
    )
    assert rebuilt.payload == {"scope": "cache", "removedCount": 2}
    assert stored().get_known_words() == {"犬", "食べる"}

    reset = decode_envelope(
        local_resources.reset_known_words({"operationId": "known-reset-user", "scope": "user"}),
        expected_type="resource.knownwords.reset",
    )
    assert reset.payload == {"scope": "user", "removedCount": 2}
    assert stored().get_known_words() == set()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
def test_remove_mined_words_only_removes_the_mined_row_for_a_shared_lemma(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    from anki_miner.services.known_word_db import KnownWordDB

    database = KnownWordDB(home / "known_words.db")
    database.initialize()
    database.add_words({"掘る"}, source="user")
    # ``lemma`` is the known_words PRIMARY KEY, so this is a no-op: the row already
    # exists as source='user' and add_words() never downgrades it to 'mined'.
    database.add_words({"掘る"}, source="mined")
    database.add_words({"食べる"}, source="mined")

    removed = decode_envelope(
        local_resources.remove_mined_words({"operationId": "mined-remove", "words": ["掘る", "食べる"]}),
        expected_type="resource.minedwords.removed",
    )
    # Only 食べる was ever stored with source='mined'; 掘る has no mined row to
    # remove, so remove_words(source="mined") deletes one row, not two.
    assert removed.payload == {"removedCount": 1}
    assert database.get_words_by_source("user") == {"掘る"}
    assert database.get_words_by_source("mined") == set()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
def test_remove_mined_words_reports_zero_for_an_absent_word(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    from anki_miner.services.known_word_db import KnownWordDB

    database = KnownWordDB(home / "known_words.db")
    database.initialize()

    removed = decode_envelope(
        local_resources.remove_mined_words({"operationId": "mined-remove-absent", "words": ["不存在"]}),
        expected_type="resource.minedwords.removed",
    )
    assert removed.payload == {"removedCount": 0}


def test_remove_mined_words_rejects_an_extra_payload_key() -> None:
    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.remove_mined_words({"operationId": "mined-remove-extra", "words": ["掘る"], "unexpected": True})

    assert failure.value.code == "invalid_resource_request"


def test_remove_mined_words_rejects_more_than_256_words() -> None:
    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.remove_mined_words(
            {"operationId": "mined-remove-too-many", "words": [f"word-{index}" for index in range(257)]}
        )

    assert failure.value.code == "invalid_resource_request"


def test_dispatch_routes_mined_words_remove_after_bootstrap(
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    seen: list[dict[str, object]] = []
    monkeypatch.setattr(
        local_resources,
        "remove_mined_words",
        lambda payload: seen.append(dict(payload))
        or encode_message("resource.minedwords.removed", {"removedCount": 0}),
    )

    raw = boundary.dispatch(
        encode_message("resource.minedwords.remove", {"operationId": "mined-remove-route", "words": ["掘る"]})
    )

    assert decode_envelope(raw, expected_type="resource.minedwords.removed").payload == {"removedCount": 0}
    assert seen == [{"operationId": "mined-remove-route", "words": ["掘る"]}]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
def test_known_words_export_streams_an_ordered_cursor_without_materializing_source(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    from anki_miner.services.known_word_db import KnownWordDB

    database = KnownWordDB(home / "known_words.db")
    database.initialize()
    database.add_words({f"word-{index:04d}" for index in range(1025)}, source="user")

    def forbid_materialization(*_args: object, **_kwargs: object) -> None:
        raise AssertionError("known-word export materialized the full source")

    monkeypatch.setattr(KnownWordDB, "get_words_by_source", forbid_materialization)
    monkeypatch.setattr(local_resources, "sorted", forbid_materialization, raising=False)

    exported = decode_envelope(
        local_resources.export_known_words({"operationId": "known-streaming-export"}),
        expected_type="resource.knownwords.exported",
    )
    export_path = Path(exported.payload["exportPath"])

    assert exported.payload["exportedCount"] == 1025
    assert export_path.read_text(encoding="utf-8").splitlines() == [f"word-{index:04d}" for index in range(1025)]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
def test_known_words_search_normalizes_nfd_needle_but_echoes_original_query(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    from anki_miner.services.known_word_db import KnownWordDB

    database = KnownWordDB(home / "known_words.db")
    database.initialize()
    database.add_words({"がくせい"}, source="user")
    query = "か\u3099くせい"

    searched = decode_envelope(
        local_resources.list_known_words(
            {
                "operationId": "known-list-nfd",
                "query": query,
                "offset": 0,
                "limit": 50,
            }
        ),
        expected_type="resource.knownwords.listed",
    )

    assert searched.payload["query"] == query
    assert searched.payload["words"] == ["がくせい"]
    assert searched.payload["totalCount"] == 1


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
def test_known_words_export_reimport_round_trips_rows_and_counts(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known-round-trip.txt"
    source.write_text("犬\n猫\n食べる\n", encoding="utf-8")

    first_import = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-round-trip-import-one",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.imported",
    )
    exported = decode_envelope(
        local_resources.export_known_words({"operationId": "known-round-trip-export"}),
        expected_type="resource.knownwords.exported",
    )
    export_path = Path(exported.payload["exportPath"])

    assert first_import.payload["importedCount"] == 3
    assert exported.payload["exportedCount"] == 3
    assert export_path.read_text(encoding="utf-8").splitlines() == ["犬", "猫", "食べる"]

    reset = decode_envelope(
        local_resources.reset_known_words({"operationId": "known-round-trip-reset", "scope": "user"}),
        expected_type="resource.knownwords.reset",
    )
    second_import = decode_envelope(
        local_resources.import_known_words(
            {
                "operationId": "known-round-trip-import-two",
                "sourcePath": str(export_path),
                "sourceFormat": "txt",
            }
        ),
        expected_type="resource.knownwords.imported",
    )
    inventory = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    ).payload["knownWords"]

    assert reset.payload["removedCount"] == 3
    assert second_import.payload["importedCount"] == exported.payload["exportedCount"]
    assert second_import.payload["newRowCount"] == exported.payload["exportedCount"]
    assert second_import.payload["totalEntries"] == exported.payload["exportedCount"]
    assert inventory["totalCount"] == exported.payload["exportedCount"]
    assert inventory["userCount"] == exported.payload["exportedCount"]

    from anki_miner.services.known_word_db import KnownWordDB

    assert KnownWordDB(home / "known_words.db").get_words_by_source("user") == {
        "犬",
        "猫",
        "食べる",
    }


def _known_words_inventory_payload() -> dict[str, object]:
    return decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    ).payload["knownWords"]


def test_known_words_inventory_rolls_back_a_hot_journal(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    live = tmp_path / "live.db"
    db_path = home / "known_words.db"
    writer = sqlite3.connect(live)
    try:
        writer.execute("CREATE TABLE known_words (lemma TEXT PRIMARY KEY, source TEXT, added_at TIMESTAMP)")
        writer.executemany(
            "INSERT INTO known_words (lemma, source) VALUES (?, 'user')",
            [(f"committed-{index:05d}",) for index in range(2000)],
        )
        writer.commit()
        # A tiny cache spills the open transaction to disk, so the copies below are what a kill leaves.
        writer.execute("PRAGMA cache_size = 1")
        writer.execute("UPDATE known_words SET source = 'mined'")
        shutil.copyfile(live, db_path)
        shutil.copyfile(f"{live}-journal", f"{db_path}-journal")
    finally:
        writer.close()
    read_only = sqlite3.connect(f"file:{db_path.as_posix()}?mode=ro", uri=True)
    try:
        with pytest.raises(sqlite3.OperationalError):
            read_only.execute("SELECT COUNT(*) FROM known_words").fetchone()
    finally:
        read_only.close()

    assert _known_words_inventory_payload() == {
        "totalCount": 2000,
        "userCount": 2000,
        "ankiCount": 0,
        "minedCount": 0,
        "schemaOk": True,
    }


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
def test_known_words_inventory_creates_the_schema_a_kill_left_out(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    (home / "known_words.db").touch()

    inventory = _known_words_inventory_payload()

    assert (inventory["totalCount"], inventory["schemaOk"]) == (0, True)


def test_known_words_inventory_still_refuses_a_file_that_is_not_a_database(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    db_path = home / "known_words.db"
    db_path.write_bytes(b"not a database" * 64)

    assert _known_words_inventory_payload()["schemaOk"] is False
    assert db_path.read_bytes() == b"not a database" * 64


def test_cleanup_restores_frequency_and_audio_pack_backups(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    monkeypatch.setattr(resources, "require_initialized", lambda: str(home))
    for kind, _final_root, require_content in (
        ("frequency", home / "freqs", False),
        ("audio-pack", home / "audio_packs", True),
    ):
        backup = home / "resource-work" / f"{kind}-backups" / "backup-fixture--crash"
        backup.mkdir(parents=True)
        (backup / "index.sqlite").write_bytes(b"sqlite")
        if require_content:
            (backup / "content").mkdir()

    decoded = decode_envelope(resources.cleanup_resources({}), expected_type="resource.cleanup.result")

    assert decoded.payload == {"clean": True}
    assert (home / "freqs" / "fixture" / "index.sqlite").is_file()
    assert (home / "audio_packs" / "fixture" / "content").is_dir()


def test_boundary_routes_local_resource_inventory(
    initialized_bridge_home: Path,
) -> None:
    decoded = decode_envelope(
        boundary.dispatch(encode_message("resource.local.list", {})),
        expected_type="resource.local.listed",
    )
    assert decoded.payload["frequencies"] == []
    assert decoded.payload["audioPacks"] == []

    if importlib.util.find_spec("requests") is not None:
        known = decode_envelope(
            boundary.dispatch(
                encode_message(
                    "resource.knownwords.list",
                    {"operationId": "known-boundary", "query": "", "offset": 0, "limit": 20},
                )
            ),
            expected_type="resource.knownwords.listed",
        )
        assert known.payload["words"] == []


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_custom_dictionary_import_accepts_oversized_term_bank(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # 大辞泉-shaped: a legitimate term_bank_*.json larger than the retired 16 MiB
    # per-file cap must import now that the bridge defers to the engine's limits.
    index = {"title": "Big Fixture", "revision": "1", "format": 3}
    row_count = _OVERSIZED_MEMBER_BYTES // _BANK_FIXTURE_ENTRY_BYTES + 1
    rows = [
        [f"fixture-{index}", "", "", "", 0, ["x" * _BANK_FIXTURE_ENTRY_BYTES], index, ""] for index in range(row_count)
    ]
    source = tmp_path / "big-dict.zip"
    with zipfile.ZipFile(source, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("index.json", json.dumps(index, ensure_ascii=False))
        archive.writestr("term_bank_1.json", json.dumps(rows, ensure_ascii=False))
    original_read_text = Path.read_text

    def reject_materialized_bank(path: Path, *args: object, **kwargs: object) -> str:
        if (
            path.name.startswith(("term_bank_", "term_meta_bank_", "tag_bank_"))
            and path.stat().st_size > _STREAMED_BANK_BYTES
        ):
            raise AssertionError("Yomitan bank exceeds streamed chunk size")
        return original_read_text(path, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", reject_materialized_bank)

    imported = decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "big-dict",
                "sourcePath": str(source),
                "slotId": "bigdict",
                "overwrite": False,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )
    assert imported.payload["slotId"] == "bigdict"
    assert imported.payload["entryCount"] >= 1


def test_streamed_zip_identity_reports_the_largest_bank(tmp_path: Path) -> None:
    source = _zip_with_members(
        tmp_path / "banks.zip",
        [
            ("index.json", b"{}"),
            ("term_bank_1.json", b"[" + b" " * 4096 + b"]"),
            ("term_meta_bank_1.json", b"[" + b" " * 64 + b"]"),
            # Not a bank: its size must not reach max_bank_bytes.
            ("styles.css", b"/*" + b" " * 8192 + b"*/"),
        ],
    )

    identity = resources._validate_zip_streamed(
        source,
        resources._Operation("bank-sizes"),
        member_limit=None,
        total_limit=_ENGINE_TOTAL_LIMIT,
        file_limit=None,
        require_root_index=False,
    )

    assert identity.max_bank_bytes == 4098


def test_streamed_zip_identity_reports_no_banks_as_zero(tmp_path: Path) -> None:
    source = _zip_with_members(tmp_path / "bankless.zip", [("index.json", b"{}")])

    identity = resources._validate_zip_streamed(
        source,
        resources._Operation("bankless"),
        member_limit=None,
        total_limit=_ENGINE_TOTAL_LIMIT,
        file_limit=None,
        require_root_index=False,
    )

    assert identity.max_bank_bytes == 0


def test_import_peak_drops_the_streamed_zip_when_no_rewrite_runs() -> None:
    identity = resources._ZipIdentity(4, 540_000_000, 2_000_000)
    archive_bytes = 260_000_000

    rewriting = resources._yomitan_import_peak_bytes(
        identity,
        archive_bytes,
        intermediate_csv=False,
        streamed_rewrite=True,
    )
    skipping = resources._yomitan_import_peak_bytes(
        identity,
        archive_bytes,
        intermediate_csv=False,
        streamed_rewrite=False,
    )

    # Only the doubled streamed-ZIP term goes; the extracted tree and the SQLite
    # index bound are still reserved.
    assert rewriting - skipping == 2 * (identity.uncompressed_bytes + archive_bytes)
    assert skipping == identity.uncompressed_bytes * 3
    # Reserving for a ZIP that is never written is what refused imports that fit.
    assert skipping < rewriting


def test_import_peak_still_reserves_the_streamed_zip_by_default() -> None:
    identity = resources._ZipIdentity(4, 1_000, 500)

    assert resources._yomitan_import_peak_bytes(
        identity,
        100,
        intermediate_csv=False,
    ) == resources._yomitan_import_peak_bytes(
        identity,
        100,
        intermediate_csv=False,
        streamed_rewrite=True,
    )


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_custom_dictionary_import_skips_the_bank_rewrite_for_ordinary_banks(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    source = _yomitan_zip(tmp_path / "ordinary.zip", term="猫", meaning="cat", revision="1")

    def must_not_rewrite(*_args: object, **_kwargs: object) -> Path:
        raise AssertionError("bank rewrite ran for an archive with no oversized bank")

    monkeypatch.setattr(resources, "_rewrite_yomitan_banks", must_not_rewrite)

    imported = decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "ordinary-banks",
                "sourcePath": str(source),
                "slotId": "ordinary",
                "overwrite": False,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )

    assert imported.payload["slotId"] == "ordinary"
    assert imported.payload["entryCount"] == 1


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_custom_dictionary_import_rewrites_a_bank_past_the_inline_limit(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    index = {"title": "Rewrite Fixture", "revision": "1", "format": 3}
    row_count = resources._YOMITAN_BANK_INLINE_LIMIT_BYTES // _BANK_FIXTURE_ENTRY_BYTES + 2
    rows = [
        [f"fixture-{position}", "", "", "", 0, ["x" * _BANK_FIXTURE_ENTRY_BYTES], position, ""]
        for position in range(row_count)
    ]
    source = tmp_path / "rewrite-me.zip"
    with zipfile.ZipFile(source, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("index.json", json.dumps(index, ensure_ascii=False))
        archive.writestr("term_bank_1.json", json.dumps(rows, ensure_ascii=False))
    original_rewrite = resources._rewrite_yomitan_banks
    rewritten: list[Path] = []

    def record_rewrite(*args: object, **kwargs: object) -> Path:
        result = original_rewrite(*args, **kwargs)  # type: ignore[arg-type]
        rewritten.append(result)
        return result

    monkeypatch.setattr(resources, "_rewrite_yomitan_banks", record_rewrite)

    imported = decode_envelope(
        resources.import_dictionary(
            {
                "operationId": "rewrite-me",
                "sourcePath": str(source),
                "slotId": "rewritten",
                "overwrite": False,
                "catalogResourceId": None,
            }
        ),
        expected_type="resource.dictionary.imported",
    )

    assert rewritten, "an oversized bank must still be split before the engine import"
    assert imported.payload["entryCount"] == row_count


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_custom_dictionary_import_retains_the_original_without_copying_it(
    tmp_path: Path,
    initialized_bridge_home: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Kotlin already staged the archive into app-private storage, so a second
    # bridge-side copy only doubled the peak footprint.
    source = _yomitan_zip(tmp_path / "no-copy.zip", term="猫", meaning="cat", revision="1")
    original_bytes = source.read_bytes()

    def must_not_copy(*_args: object, **_kwargs: object) -> object:
        raise AssertionError("import copied an archive it was handed privately")

    monkeypatch.setattr(resources, "_copy_archive", must_not_copy)

    resources.import_dictionary(
        {
            "operationId": "no-copy",
            "sourcePath": str(source),
            "slotId": "nocopy",
            "overwrite": False,
            "catalogResourceId": None,
        }
    )

    retained = initialized_bridge_home / "dicts" / "nocopy" / "source.zip"
    assert retained.read_bytes() == original_bytes
    assert stat.S_IMODE(retained.stat().st_mode) == 0o400
    # The source it was handed is left where Kotlin put it, for Kotlin to delete.
    assert source.read_bytes() == original_bytes


def test_hash_archive_rejects_a_catalog_size_mismatch(tmp_path: Path) -> None:
    source = tmp_path / "sized.zip"
    source.write_bytes(b"payload")

    with pytest.raises(BridgeProtocolError, match="size does not match the catalog") as failure:
        resources._hash_archive(
            source,
            resources._Operation("size-mismatch"),
            maximum_bytes=8192,
            expected_size=len(b"payload") + 1,
        )

    assert failure.value.code == "resource_archive_mismatch"


def test_hash_archive_rejects_a_catalog_digest_mismatch(tmp_path: Path) -> None:
    source = tmp_path / "digest.zip"
    source.write_bytes(b"payload")

    with pytest.raises(BridgeProtocolError, match="hash does not match the catalog") as failure:
        resources._hash_archive(
            source,
            resources._Operation("digest-mismatch"),
            maximum_bytes=8192,
            expected_size=len(b"payload"),
            expected_sha256="0" * 64,
        )

    assert failure.value.code == "resource_archive_mismatch"


def test_hash_archive_accepts_a_matching_catalog_pin(tmp_path: Path) -> None:
    source = tmp_path / "pinned.zip"
    source.write_bytes(b"payload")
    digest = hashlib.sha256(b"payload").hexdigest()

    measured = resources._hash_archive(
        source,
        resources._Operation("digest-match"),
        maximum_bytes=8192,
        expected_size=len(b"payload"),
        expected_sha256=digest,
    )

    assert measured.sha256 == digest
    assert measured.size_bytes == len(b"payload")


def test_rewritten_yomitan_banks_are_stored_not_deflated(tmp_path: Path) -> None:
    rows = [["fixture", "", "", "", 0, ["meaning"], 1, ""]]
    source = _zip_with_members(
        tmp_path / "compression.zip",
        [
            ("index.json", b"{}"),
            ("term_bank_1.json", json.dumps(rows).encode("utf-8")),
        ],
    )
    rewritten = tmp_path / "compression-rewritten.zip"

    resources._rewrite_yomitan_banks(
        source,
        rewritten,
        resources._Operation("compression"),
    )

    with zipfile.ZipFile(rewritten, "r") as archive:
        methods = {info.filename: info.compress_type for info in archive.infolist()}
    # Re-compressing a staging archive the importer reads back immediately and
    # never retains is pure CPU cost.
    assert set(methods.values()) == {zipfile.ZIP_STORED}


@pytest.mark.parametrize("bank_prefix", ["term_bank", "term_meta_bank", "tag_bank"])
def test_yomitan_bank_rewrite_covers_empty_suffix_names(
    tmp_path: Path,
    bank_prefix: str,
) -> None:
    rows = [["fixture", "mode", {"value": 1}]]
    source = _zip_with_members(
        tmp_path / f"{bank_prefix}.zip",
        [
            ("index.json", b"{}"),
            (f"{bank_prefix}_.json", json.dumps(rows).encode("utf-8")),
        ],
    )
    rewritten = tmp_path / f"{bank_prefix}-rewritten.zip"

    resources._rewrite_yomitan_banks(
        source,
        rewritten,
        resources._Operation(f"rewrite-{bank_prefix}"),
    )

    with zipfile.ZipFile(rewritten) as archive:
        names = archive.namelist()
        generated = [name for name in names if name.startswith(f"{bank_prefix}_")]
        assert f"{bank_prefix}_.json" not in names
        assert generated == [f"{bank_prefix}_000001.json"]
        assert json.loads(archive.read(generated[0])) == rows


def test_yomitan_bank_rewrite_rejects_one_item_larger_than_chunk_before_decode(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    oversized_glossary = "x" * resources._YOMITAN_BANK_CHUNK_BYTES
    rows = [["fixture", "", "", "", 0, [oversized_glossary], 1, ""]]
    source = _zip_with_members(
        tmp_path / "oversized-item.zip",
        [
            ("index.json", b"{}"),
            ("term_bank_1.json", json.dumps(rows).encode("utf-8")),
        ],
    )
    rewritten = tmp_path / "oversized-item-rewritten.zip"
    real_decoder = resources.json.JSONDecoder

    class BoundedDecoder:
        def __init__(self) -> None:
            self.delegate = real_decoder()

        def raw_decode(self, value: str, idx: int = 0) -> tuple[object, int]:
            # The reader decodes from an index instead of slicing the buffer,
            # so the bound belongs on the undecoded region: everything before
            # ``idx`` is already-yielded text awaiting compaction.
            assert len(value[idx:].encode("utf-8")) <= resources._YOMITAN_BANK_CHUNK_BYTES
            return self.delegate.raw_decode(value, idx)

    monkeypatch.setattr(resources.json, "JSONDecoder", BoundedDecoder)

    with pytest.raises(BridgeProtocolError, match="oversized item") as failure:
        resources._rewrite_yomitan_banks(
            source,
            rewritten,
            resources._Operation("oversized-item"),
        )

    assert failure.value.code == "resource_archive_too_large"
    assert not rewritten.exists()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_pitch_zip_import_accepts_oversized_meta_bank(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # NHK2016-shaped pitch route through import_pitch(zip) -> import_yomitan_pitch_zip.
    _local_home(tmp_path, monkeypatch)
    source = _yomitan_meta_bank_zip(
        tmp_path / "pitch.zip",
        entry=["猫", "pitch", {"reading": "ねこ", "pitches": [{"position": 0}]}],
    )
    original_read_text = Path.read_text

    def reject_materialized_bank(path: Path, *args: object, **kwargs: object) -> str:
        if path.name.startswith("term_meta_bank_") and path.stat().st_size > _STREAMED_BANK_BYTES:
            raise AssertionError("Yomitan meta bank exceeds streamed chunk size")
        return original_read_text(path, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", reject_materialized_bank)
    imported = decode_envelope(
        local_resources.import_pitch(
            {
                "operationId": "pitch-zip",
                "sourcePath": str(source),
                "sourceId": "pitch-zip",
                "sourceName": "Fixture NHK",
                "sourceFormat": "zip",
                "overwrite": False,
            }
        ),
        expected_type="resource.pitch.imported",
    )
    assert imported.payload["entryCount"] >= 1
    assert imported.payload["sourceFormat"] == "yomitan-pitch"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_frequency_zip_import_accepts_oversized_meta_bank(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Frequency route through import_frequency(zip) -> import_frequency_source.
    _local_home(tmp_path, monkeypatch)
    source = _yomitan_meta_bank_zip(
        tmp_path / "freq.zip",
        entry=["猫", "freq", 10],
        frequency_mode="rank",
    )
    original_read_text = Path.read_text

    def reject_materialized_bank(path: Path, *args: object, **kwargs: object) -> str:
        if path.name.startswith("term_meta_bank_") and path.stat().st_size > _STREAMED_BANK_BYTES:
            raise AssertionError("Yomitan meta bank exceeds streamed chunk size")
        return original_read_text(path, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", reject_materialized_bank)
    imported = decode_envelope(
        local_resources.import_frequency(
            {
                "operationId": "freq-zip",
                "sourcePath": str(source),
                "sourceId": "fixture-freq-zip",
                "sourceName": "Fixture Freq",
                "sourceFormat": "zip",
                "overwrite": False,
            }
        ),
        expected_type="resource.frequency.imported",
    )
    assert imported.payload["entryCount"] >= 1


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_pitch_zip_unsupported_compression_propagates_verbatim(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # The bridge validator raises before import_yomitan_pitch_zip runs; the code
    # must propagate verbatim, uncaught by the pitch (SetupError, UnicodeError,
    # csv.Error, OSError) except -> would otherwise be relabeled pitch_import_failed.
    _local_home(tmp_path, monkeypatch)
    source = _yomitan_meta_bank_zip(
        tmp_path / "pitch-method.zip",
        entry=["猫", "pitch", {"reading": "ねこ", "pitches": [{"position": 0}]}],
    )

    def _raise_not_implemented(*args: object, **kwargs: object) -> None:
        raise NotImplementedError("compression type 9 (deflate64)")

    monkeypatch.setattr(zipfile.ZipFile, "open", _raise_not_implemented)
    with pytest.raises(BridgeProtocolError) as failed:
        local_resources.import_pitch(
            {
                "operationId": "pitch-method",
                "sourcePath": str(source),
                "sourceId": "pitch-method",
                "sourceName": "Fixture NHK",
                "sourceFormat": "zip",
                "overwrite": False,
            }
        )
    assert failed.value.code == "resource_archive_unsupported_compression"


def test_hash_archive_matches_a_copy_without_writing_one(tmp_path: Path) -> None:
    source = tmp_path / "pack.zip"
    payload = b"local audio pack bytes" * 4096
    source.write_bytes(payload)
    destination = tmp_path / "copied.zip"

    copied = resources._copy_archive(
        source,
        destination,
        resources._Operation("copy"),
        maximum_bytes=len(payload),
    )
    measured = resources._hash_archive(
        source,
        resources._Operation("hash"),
        maximum_bytes=len(payload),
    )

    assert measured.sha256 == copied.sha256 == hashlib.sha256(payload).hexdigest()
    assert measured.size_bytes == copied.size_bytes == len(payload)
    # The point of the whole change: no second multi-gigabyte tree on disk.
    assert measured.path == source
    assert sorted(child.name for child in tmp_path.iterdir()) == ["copied.zip", "pack.zip"]


def test_hash_archive_rejects_an_oversized_source(tmp_path: Path) -> None:
    source = tmp_path / "pack.zip"
    source.write_bytes(b"x" * 4096)

    with pytest.raises(BridgeProtocolError, match="outside its limit") as rejected:
        resources._hash_archive(
            source,
            resources._Operation("too-big"),
            maximum_bytes=1024,
        )
    assert rejected.value.code == "resource_archive_too_large"


def test_hash_archive_rejects_a_symlinked_source(tmp_path: Path) -> None:
    real = tmp_path / "real.zip"
    real.write_bytes(b"y" * 64)
    link = tmp_path / "link.zip"
    link.symlink_to(real)

    with pytest.raises(BridgeProtocolError) as rejected:
        resources._hash_archive(
            link,
            resources._Operation("symlink"),
            maximum_bytes=1024,
        )
    assert rejected.value.code == "invalid_resource_path"


def test_hash_archive_honours_cancellation(tmp_path: Path) -> None:
    source = tmp_path / "pack.zip"
    source.write_bytes(b"z" * 4096)
    operation = resources._Operation("cancelled")
    operation.cancelled.set()

    with pytest.raises(BridgeProtocolError) as rejected:
        resources._hash_archive(source, operation, maximum_bytes=8192)
    assert rejected.value.code == "resource_operation_cancelled"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_audio_pack_import_reads_the_staged_zip_without_copying_it(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _local_home(tmp_path, monkeypatch)
    source = _ajt_audio_zip(tmp_path / "audio.zip")

    def refuse(*args: object, **kwargs: object) -> None:
        raise AssertionError("import_audio_pack must not copy the staged archive")

    monkeypatch.setattr(resources, "_copy_archive", refuse)

    imported = decode_envelope(
        local_resources.import_audio_pack(
            {
                "operationId": "audio-no-copy",
                "sourcePath": str(source),
                "packId": "fixture-pack",
                "packPath": "fixture-pack",
                "overwrite": False,
            }
        ),
        expected_type="resource.audiopack.imported",
    )

    assert imported.payload["archiveSha256"] == hashlib.sha256(source.read_bytes()).hexdigest()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_known_words_import_cancelled_before_commit_writes_nothing(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """A Cancel delivered after parsing must not still commit the import."""
    home = _local_home(tmp_path, monkeypatch)
    source = tmp_path / "known.txt"
    source.write_text("猫\n犬\n", encoding="utf-8")

    from anki_miner.services.known_word_db import KnownWordDB

    real_initialize = KnownWordDB.initialize

    def cancel_during_initialize(self: KnownWordDB) -> None:
        # Schema setup is the last step before the durable write; cancelling here
        # lands in the window the final check has to cover.
        real_initialize(self)
        resources._OPERATIONS.cancel("known-cancel")

    monkeypatch.setattr(KnownWordDB, "initialize", cancel_during_initialize)

    with pytest.raises(BridgeProtocolError) as cancelled:
        local_resources.import_known_words(
            {
                "operationId": "known-cancel",
                "sourcePath": str(source),
                "sourceFormat": "txt",
            }
        )

    assert cancelled.value.code == "resource_operation_cancelled"
    database = KnownWordDB(home / "known_words.db")
    monkeypatch.setattr(KnownWordDB, "initialize", real_initialize)
    assert database.get_known_words() == set()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="known-word management uses the runtime engine database",
)
@pytest.mark.parametrize("action", ["remove", "reset-user", "reset-cache"])
def test_known_words_destructive_mutation_rechecks_cancellation_after_database_init(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    action: str,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    from anki_miner.services.known_word_db import KnownWordDB

    database = KnownWordDB(home / "known_words.db")
    database.initialize()
    database.add_words({"猫"}, source="user")
    database.add_words({"犬"}, source="anki")
    operation_id = f"known-cancel-{action}"
    real_initialize = KnownWordDB.initialize

    def cancel_during_initialize(self: KnownWordDB) -> None:
        real_initialize(self)
        resources._OPERATIONS.cancel(operation_id)

    monkeypatch.setattr(KnownWordDB, "initialize", cancel_during_initialize)

    with pytest.raises(BridgeProtocolError) as cancelled:
        if action == "remove":
            local_resources.remove_known_words({"operationId": operation_id, "words": ["猫"]})
        else:
            local_resources.reset_known_words(
                {
                    "operationId": operation_id,
                    "scope": action.removeprefix("reset-"),
                }
            )

    assert cancelled.value.code == "resource_operation_cancelled"
    monkeypatch.setattr(KnownWordDB, "initialize", real_initialize)
    assert database.get_words_by_source("user") == {"猫"}
    assert database.get_words_by_source("anki") == {"犬"}


def _installed_frequency(tmp_path: Path, home: Path, source_id: str) -> Path:
    source = tmp_path / f"{source_id}.csv"
    source.write_text("word,rank\n猫,10\n犬,20\n", encoding="utf-8")
    local_resources.import_frequency(
        {
            "operationId": f"import-{source_id}",
            "sourcePath": str(source),
            "sourceId": source_id,
            "sourceName": source_id.title(),
            "sourceFormat": "csv",
            "overwrite": False,
        }
    )
    return home / "freqs" / source_id


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_local_delete_purges_backups_so_inventory_cannot_resurrect_the_slot(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    slot = _installed_frequency(tmp_path, home, "fixture-freq")
    # A replace import leaves exactly this behind, and _recover_indexed_backups
    # promotes it back onto a missing final slot -- the state a delete creates.
    stale = home / "resource-work" / "frequency-backups" / "backup-fixture-freq--stale"
    stale.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(slot, stale)

    deleted = decode_envelope(
        local_resources.delete_local_resource(
            {"operationId": "delete-one", "kind": "frequency", "slotId": "fixture-freq"}
        ),
        expected_type="resource.local.deleted",
    )

    assert deleted.payload == {"kind": "frequency", "slotId": "fixture-freq", "removed": True}
    assert not slot.exists()
    assert list(stale.parent.glob("backup-fixture-freq--*")) == []
    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert listed.payload["frequencies"] == []


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_pitch_delete_removes_the_legacy_csv_so_migration_cannot_republish_it(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    (home / "pitch_accent.csv").write_text(
        "reading\tkanji\tpattern\tnasal\tdevoice\nねこ\t猫\t1\t\t\n",
        encoding="utf-8",
    )
    first = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert [item["sourceId"] for item in first.payload["pitchSources"]] == ["legacy-pitch"]

    local_resources.delete_local_resource({"operationId": "delete-legacy", "kind": "pitch", "slotId": "legacy-pitch"})

    assert not (home / "pitch_accent.csv").exists()
    after = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert after.payload["pitchSources"] == []


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_local_delete_is_idempotent_and_reports_removed_false_the_second_time(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    _installed_frequency(tmp_path, home, "fixture-freq")
    local_resources.delete_local_resource(
        {"operationId": "delete-first", "kind": "frequency", "slotId": "fixture-freq"}
    )

    again = decode_envelope(
        local_resources.delete_local_resource(
            {"operationId": "delete-second", "kind": "frequency", "slotId": "fixture-freq"}
        ),
        expected_type="resource.local.deleted",
    )

    assert again.payload["removed"] is False


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="local-resource importers require the runtime engine dependency set",
)
def test_local_delete_leaves_every_other_slot_installed(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    home = _local_home(tmp_path, monkeypatch)
    _installed_frequency(tmp_path, home, "kept")
    _installed_frequency(tmp_path, home, "doomed")

    local_resources.delete_local_resource({"operationId": "delete-doomed", "kind": "frequency", "slotId": "doomed"})

    listed = decode_envelope(
        local_resources.list_local_resources({}),
        expected_type="resource.local.listed",
    )
    assert [item["sourceId"] for item in listed.payload["frequencies"]] == ["kept"]


@pytest.mark.parametrize(
    "payload",
    [
        {"operationId": "delete-bad", "kind": "frequency"},
        {"operationId": "delete-bad", "kind": "frequency", "slotId": "fixture", "extra": 1},
        {"operationId": "delete-bad", "kind": "unidic", "slotId": "fixture"},
        {"operationId": "delete-bad", "kind": "frequency", "slotId": "../escape"},
        {"operationId": "delete-bad", "kind": "frequency", "slotId": ""},
    ],
)
def test_local_delete_rejects_payloads_outside_the_contract(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    payload: dict[str, object],
) -> None:
    _local_home(tmp_path, monkeypatch)

    with pytest.raises(BridgeProtocolError) as failure:
        local_resources.delete_local_resource(payload)

    assert failure.value.code == "invalid_resource_request"


def _installed_dictionary(tmp_path: Path, home: Path, slot_id: str) -> Path:
    archive = _yomitan_zip(tmp_path / f"{slot_id}.zip", term="猫", meaning="cat", revision="1")
    resources.import_dictionary(
        {
            "operationId": f"import-{slot_id}",
            "sourcePath": str(archive),
            "slotId": slot_id,
            "overwrite": False,
            "catalogResourceId": None,
        }
    )
    return home / "dicts" / slot_id


def _listed_dictionary_slots() -> list[str]:
    listed = decode_envelope(resources.list_dictionaries({}), expected_type="resource.dictionary.listed")
    return [item["slotId"] for item in listed.payload["dictionaries"]]


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_dictionary_delete_purges_backups_and_removes_the_sidecar(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    home = initialized_bridge_home
    slot = _installed_dictionary(tmp_path, home, "delete-sidecar")
    assert (slot / "android-resource.json").is_file()
    # _recover_dictionary_backups promotes a surviving backup back onto a missing
    # slot, which is precisely the state a delete leaves behind.
    stale = home / "resource-work" / "dictionary-backups" / "backup-delete-sidecar--stale"
    stale.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(slot, stale)

    deleted = decode_envelope(
        resources.delete_dictionary({"operationId": "delete-sidecar-op", "slotId": "delete-sidecar"}),
        expected_type="resource.dictionary.deleted",
    )

    assert deleted.payload == {"slotId": "delete-sidecar", "removed": True}
    assert not slot.exists()
    assert list(stale.parent.glob("backup-delete-sidecar--*")) == []
    assert "delete-sidecar" not in _listed_dictionary_slots()


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_dictionary_delete_is_idempotent_and_leaves_the_tokenizer_root_alone(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    home = initialized_bridge_home
    tokenizer = home / "resources" / "tokenizer"
    tokenizer.mkdir(parents=True, exist_ok=True)
    (tokenizer / "marker").write_text("installed", encoding="utf-8")
    _installed_dictionary(tmp_path, home, "delete-twice")

    resources.delete_dictionary({"operationId": "delete-twice-first", "slotId": "delete-twice"})
    again = decode_envelope(
        resources.delete_dictionary({"operationId": "delete-twice-second", "slotId": "delete-twice"}),
        expected_type="resource.dictionary.deleted",
    )

    assert again.payload["removed"] is False
    assert (tokenizer / "marker").read_text(encoding="utf-8") == "installed"


@pytest.mark.skipif(
    importlib.util.find_spec("requests") is None,
    reason="the lean host lane intentionally excludes runtime engine dependencies",
)
def test_dictionary_delete_leaves_every_other_slot_installed(
    tmp_path: Path,
    initialized_bridge_home: Path,
) -> None:
    home = initialized_bridge_home
    kept = _installed_dictionary(tmp_path, home, "delete-kept")
    _installed_dictionary(tmp_path, home, "delete-doomed")

    resources.delete_dictionary({"operationId": "delete-doomed-op", "slotId": "delete-doomed"})

    slots = _listed_dictionary_slots()
    assert "delete-kept" in slots
    assert "delete-doomed" not in slots
    assert (kept / "index.sqlite").is_file()


@pytest.mark.parametrize(
    "payload",
    [
        {"operationId": "delete-bad"},
        {"operationId": "delete-bad", "slotId": "fixture", "extra": 1},
        {"operationId": "delete-bad", "slotId": "../escape"},
        {"operationId": "delete-bad", "slotId": ""},
    ],
)
def test_dictionary_delete_rejects_payloads_outside_the_contract(
    initialized_bridge_home: Path,
    payload: dict[str, object],
) -> None:
    with pytest.raises(BridgeProtocolError) as failure:
        resources.delete_dictionary(payload)

    assert failure.value.code == "invalid_resource_request"


def _drain_json_array(
    payload: bytes,
    *,
    item_byte_limit: int = 4096,
    label: str = "json-array-stream",
) -> list[object]:
    return list(
        resources._iter_json_array_stream(
            io.BytesIO(payload),
            resources._Operation(label),
            item_byte_limit=item_byte_limit,
        )
    )


def test_json_array_stream_compacts_amortised_not_per_item(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # The reader used to drop the consumed prefix on every item, so each yield
    # copied the whole remaining buffer. With 1 MiB refills and kilobyte entries
    # that is quadratic in bank size, and it is why a 540 MiB dictionary sat on
    # "Importing..." indefinitely. Compaction restarts decoding at index 0, so
    # counting index-0 calls counts compactions.
    items: list[object] = [[f"entry-{index}", index, {"reading": "ねこ"}] for index in range(2000)]
    payload = json.dumps(items).encode("utf-8")
    real_decoder = resources.json.JSONDecoder
    restarts = 0

    class CountingDecoder:
        def __init__(self) -> None:
            self.delegate = real_decoder()

        def raw_decode(self, value: str, idx: int = 0) -> tuple[object, int]:
            nonlocal restarts
            if idx == 0:
                restarts += 1
            return self.delegate.raw_decode(value, idx)

    monkeypatch.setattr(resources.json, "JSONDecoder", CountingDecoder)

    assert _drain_json_array(payload) == items
    assert restarts < len(items) // 10


@pytest.mark.parametrize("chunk_bytes", [1, 2, 7, 64, 1024])
def test_json_array_stream_yields_same_items_at_every_chunk_boundary(
    monkeypatch: pytest.MonkeyPatch,
    chunk_bytes: int,
) -> None:
    # Index-based decoding has to survive an item, a delimiter, a multi-byte
    # character or a run of whitespace landing exactly on a refill boundary.
    items: list[object] = [
        "猫",
        ["term", "たん", 0],
        {"nested": {"deep": [1, 2, 3]}},
        12345,
        -0.5,
        True,
        None,
        "trailing",
    ]
    payload = json.dumps(items, ensure_ascii=False, indent=2).encode("utf-8")
    monkeypatch.setattr(resources, "_COPY_CHUNK_BYTES", chunk_bytes)

    assert _drain_json_array(payload) == items


@pytest.mark.parametrize("chunk_bytes", [1, 3, 64])
def test_json_array_stream_reads_empty_array(
    monkeypatch: pytest.MonkeyPatch,
    chunk_bytes: int,
) -> None:
    monkeypatch.setattr(resources, "_COPY_CHUNK_BYTES", chunk_bytes)

    assert _drain_json_array(b"  [ \n ]  ") == []


@pytest.mark.parametrize(
    ("payload", "code", "match"),
    [
        (b"{}", "invalid_resource_archive", "must be a JSON array"),
        (b"[1,]", "invalid_resource_archive", "trailing comma"),
        (b"[1] 2", "invalid_resource_archive", "trailing content"),
        (b"[1 2]", "invalid_resource_archive", "invalid JSON"),
        (b'["unterminated"', "invalid_resource_archive", "invalid JSON"),
        (b'[1, "\xff\xfe"]', "invalid_resource_archive", "not valid UTF-8"),
    ],
)
def test_json_array_stream_rejects_malformed_banks(
    monkeypatch: pytest.MonkeyPatch,
    payload: bytes,
    code: str,
    match: str,
) -> None:
    monkeypatch.setattr(resources, "_COPY_CHUNK_BYTES", 4)

    with pytest.raises(BridgeProtocolError, match=match) as failure:
        _drain_json_array(payload)

    assert failure.value.code == code


@pytest.mark.parametrize("chunk_bytes", [1, 8, 64])
def test_json_array_stream_rejects_an_oversized_item(
    monkeypatch: pytest.MonkeyPatch,
    chunk_bytes: int,
) -> None:
    # The cap is in bytes, so a multi-byte item must be measured as encoded
    # rather than as characters - the reader no longer re-encodes the whole
    # buffer to find out.
    monkeypatch.setattr(resources, "_COPY_CHUNK_BYTES", chunk_bytes)
    payload = json.dumps(["猫" * 64], ensure_ascii=False).encode("utf-8")

    with pytest.raises(BridgeProtocolError, match="oversized item") as failure:
        _drain_json_array(payload, item_byte_limit=32)

    assert failure.value.code == "resource_archive_too_large"


def test_json_array_stream_admits_an_item_that_fits_its_byte_budget(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setattr(resources, "_COPY_CHUNK_BYTES", 8)
    entry = "猫" * 8  # 24 UTF-8 bytes, 8 characters.
    payload = json.dumps([entry], ensure_ascii=False).encode("utf-8")

    assert _drain_json_array(payload, item_byte_limit=32) == [entry]


def test_json_array_stream_cancels_mid_bank() -> None:
    payload = json.dumps([[index] for index in range(64)]).encode("utf-8")
    operation = resources._Operation("cancelled-bank")
    stream = resources._iter_json_array_stream(
        io.BytesIO(payload),
        operation,
        item_byte_limit=4096,
    )

    assert next(stream) == [0]
    operation.cancelled.set()

    with pytest.raises(BridgeProtocolError) as failure:
        next(stream)

    assert failure.value.code == "resource_operation_cancelled"


@pytest.mark.parametrize("chunk_bytes", [1, 2, 3, 5, 16])
def test_json_array_stream_reads_numbers_split_across_a_refill(
    monkeypatch: pytest.MonkeyPatch,
    chunk_bytes: int,
) -> None:
    # ``raw_decode("1.")`` returns ``(1, 1)``: JSON's number grammar stops
    # before a trailing "." or "e", so a literal cut by a refill boundary used
    # to surface as "invalid JSON" and fail the whole bank. Frequency banks
    # carry non-integer values, so this reached real dictionaries.
    items: list[object] = [-0.5, 1.5, 2.0e3, -1.25e-3, 0, -1, 12345, 6.0]
    payload = json.dumps(items).encode("utf-8")
    monkeypatch.setattr(resources, "_COPY_CHUNK_BYTES", chunk_bytes)

    assert _drain_json_array(payload) == items
