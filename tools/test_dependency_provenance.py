import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import prepare_morphe_dependencies as dependencies


class DependencyProvenanceTest(unittest.TestCase):
    def test_restore_keeps_patcher_coordinate_across_publication_rename(self):
        for version, publication in (("2.3.0", "morphe-patcher-publication"), ("2.9.0", "gitHubPackages")):
            with self.subTest(version=version), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / "gradle").mkdir()
                (root / "config").mkdir()
                (root / "gradle/libs.versions.toml").write_text(
                    f'morphe-patcher = "{version}"\nmorphe-library = "1.4.0"\n')
                vendor = root / "vendor/m2/app/morphe"
                library = vendor / "morphe-library/1.4.0"
                library.mkdir(parents=True)
                for ext in ("jar", "pom"):
                    (library / f"morphe-library-1.4.0.{ext}").touch()

                def build(args, *, check, cwd=None):
                    self.assertTrue(check)
                    if args[0] == "git":
                        self.assertEqual(args[1], "clone")
                        self.assertIn(f"v{version}", args)
                        source = Path(args[-1])
                        source.mkdir()
                        (source / "gradlew").touch()
                        return
                    suffix = "GitHubPackages" if version == "2.9.0" else "Morphe-patcher-publication"
                    self.assertEqual(args[1:6], [
                        "test", "jar", "sourcesJar", f"generatePomFileFor{suffix}Publication",
                        f"generateMetadataFileFor{suffix}Publication",
                    ])
                    libs = cwd / "build/libs"
                    libs.mkdir(parents=True)
                    for ext in (".jar", "-sources.jar"):
                        (libs / f"morphe-patcher-{version}{ext}").write_bytes(b"fixture")
                    metadata = cwd / "build/publications" / publication
                    metadata.mkdir(parents=True)
                    for filename in ("pom-default.xml", "module.json"):
                        (metadata / filename).write_bytes(b"app.morphe\r\n")

                with patch.object(dependencies.subprocess, "run", side_effect=build), \
                     patch.object(dependencies.subprocess, "check_output", return_value="a" * 40):
                    dependencies.restore(root)
                records = json.loads((root / "config/dependency-provenance.json").read_text())
                record = records[f"morphe-patcher:{version}"]
                self.assertEqual(record["tag"], f"v{version}")
                self.assertEqual(len(record["sha256"]), 4)
                module = f"morphe-patcher-{version}.module"
                self.assertEqual(record["sha256"][module], hashlib.sha256(b"app.morphe\n").hexdigest())
                (vendor / "morphe-patcher" / version / module).write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "hash mismatch"):
                    dependencies.restore(root)

    def test_checkout_bytes_match_pinned_public_artifacts(self):
        root = Path(__file__).resolve().parents[1]
        records = json.loads((root / 'config/dependency-provenance.json').read_text(encoding='utf-8'))
        for coordinate, record in records.items():
            name, version = coordinate.split(':')
            directory = root / 'vendor/m2/app/morphe' / name / version
            for filename, expected in record['sha256'].items():
                with self.subTest(artifact=filename):
                    data = (directory / filename).read_bytes()
                    self.assertEqual(expected, hashlib.sha256(data).hexdigest())
                    if filename.endswith(('.pom', '.module')):
                        self.assertNotIn(b'\r', data)
