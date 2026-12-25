import tempfile
import unittest
from pathlib import Path

from prepare_uis7870_sources import (
    MICROG_SERVICE, STREAM_EXTENSION, load_profile, prepare_sources, replace_patch_name,
)


class PrepareUis7870SourcesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.profile_path = self.root / "safe.properties"
        self.profile_path.write_text(
            "\n".join(
                (
                    "managerPackage=com.sylong.autopatchhub",
                    "vendorGroup=com.sylong.autopatch",
                    "patchedYouTubePackage=com.sylong.autopatch.android.youtube",
                    "microgPackage=com.sylong.autopatch.android.gms",
                    "profileRevision=1",
                    "microgSignerSha256=7cee829c140e3ba32767e541e98d99a87214b80c7b3095692549131a2d6ebf02",
                )
            ),
            encoding="utf-8",
        )
        self.patches = self.root / "patches"
        self.microg = self.root / "microg"
        gms = (
            self.patches
            / "patches/src/main/kotlin/app/morphe/patches/shared/misc/gms"
        )
        gms.mkdir(parents=True)
        (gms / "GmsCoreSupportPatch.kt").write_text(
            '\n'.join(
                (
                    'internal const val GMS_CORE_VENDOR_GROUP_ID = "app.revanced"',
                    'setAttribute("android:name", "app.revanced.MICROG_PACKAGE_NAME")',
                )
            ),
            encoding="utf-8",
        )
        youtube_gms = (
            self.patches
            / "patches/src/main/kotlin/app/morphe/patches/youtube/misc/gms"
        )
        youtube_gms.mkdir(parents=True)
        (youtube_gms / "Constants.kt").write_text(
            'const val MORPHE_YOUTUBE_PACKAGE_NAME = "app.morphe.android.youtube"\n',
            encoding="utf-8",
        )
        (self.patches / "gradle.properties").write_text(
            "version = 1.37.0\n", encoding="utf-8"
        )
        (self.patches / "patches/build.gradle.kts").parent.mkdir(exist_ok=True)
        (self.patches / "patches/build.gradle.kts").write_text(
            "\n".join(
                (
                    'name = "Morphe Patches"',
                    'description = "Patches for Morphe"',
                    'source = "git@github.com:MorpheApp/morphe-patches.git"',
                )
            ),
            encoding="utf-8",
        )
        self.microg.mkdir(parents=True)
        (self.microg / "build.gradle").write_text(
            '\n'.join(
                (
                    'ext.basePackageName = "app.revanced"',
                    "ext.appVersionName = '6.1.4'",
                    "ext.appVersionCode = 255034004",
                )
            ),
            encoding="utf-8",
        )

    def tearDown(self) -> None:
        self.temp.cleanup()

    def prepare_current_fixture(self):
        legacy = next(self.patches.rglob("GmsCoreSupportPatch.kt"))
        current = legacy.with_name("MicroGSupportPatch.kt")
        legacy.unlink()
        current.write_text(
            'internal const val GMS_CORE_VENDOR_GROUP_ID = "app.morphe"\n'
            'private const val MORPHE_PACKAGE_NAME_PREFIX = "$GMS_CORE_VENDOR_GROUP_ID."\n'
            '    name = "MicroG support",\n', encoding="utf-8",
        )
        stream = self.patches / STREAM_EXTENSION
        stream.parent.mkdir(parents=True)
        stream.write_text('private static final String MORPHE_PACKAGE_NAME_PREFIX = "app.morphe.";\n')
        (self.patches / "gradle.properties").write_text("version = 2.8.0\n")
        (self.microg / "build.gradle").write_text(
            '    ext.basePackageName = "app.morphe"\n'
            'def ourGmsVersionCode = 255070352\n'
            'def ourGmsVersionName = "8.0.0"\n'
            '    ext.appVersionCode = ourGmsVersionCode\n',
        )
        service = self.microg / MICROG_SERVICE
        service.parent.mkdir(parents=True)
        service.write_text(
            'private const val MORPHE_PACKAGE_NAME_PREFIX = "app.morphe."\n'
            'private const val API_STATEMENT_KEY = "app.morphe.microg.api.statement"\n',
        )
        return current

    def test_prepares_morphe_2_8_with_microg_8(self):
        current = self.prepare_current_fixture()
        versions = prepare_sources(
            self.patches, self.microg, load_profile(self.profile_path), "2.8.0", "8.0.0", 261225411,
            vendor_override="com.sylong.autopatch.test",
        )
        self.assertEqual(("2.8.0.7870.1", "8.0.0-7870.1"), versions)
        self.assertIn('GMS_CORE_VENDOR_GROUP_ID = "com.sylong.autopatch.test"', current.read_text())
        self.assertIn('name = "GmsCore support"', current.read_text())
        self.assertIn('"$GMS_CORE_VENDOR_GROUP_ID."', current.read_text())
        self.assertIn('"com.sylong.autopatch.test."', (self.patches / STREAM_EXTENSION).read_text())
        service = (self.microg / MICROG_SERVICE).read_text()
        self.assertIn('"com.sylong.autopatch.test."', service)
        self.assertIn('"app.morphe.microg.api.statement"', service)
        gradle = (self.microg / "build.gradle").read_text()
        self.assertIn('ext.basePackageName = "com.sylong.autopatch.test"', gradle)
        self.assertIn('def ourGmsVersionName = "8.0.0-7870.1"', gradle)
        self.assertIn("def ourGmsVersionCode = 261225411", gradle)
        self.assertIn("ext.appVersionCode = ourGmsVersionCode", gradle)

    def test_rejects_ambiguous_sources_and_unexpected_vendor(self):
        current = self.prepare_current_fixture()
        legacy = current.with_name("GmsCoreSupportPatch.kt")
        legacy.touch()
        args = (self.patches, self.microg, load_profile(self.profile_path), "2.8.0", "8.0.0", 261225411)
        with self.assertRaisesRegex(ValueError, "exactly one supported"):
            prepare_sources(*args)
        legacy.unlink()
        original = current.read_text()
        for invalid in (original.replace("app.morphe", "app.unknown"),
                        original + 'internal const val GMS_CORE_VENDOR_GROUP_ID = "app.revanced"\n'):
            current.write_text(invalid)
            with self.assertRaisesRegex(ValueError, "GMS_CORE_VENDOR_GROUP_ID"):
                prepare_sources(*args)

    def test_prepares_matching_vendor_group_and_versions(self) -> None:
        profile = load_profile(self.profile_path)
        patch_version, microg_version = prepare_sources(
            self.patches,
            self.microg,
            profile,
            "1.37.0",
            "6.1.4",
            260727001,
            vendor_override="com.sylong.autopatch.test",
        )

        self.assertEqual("1.37.0.7870.1", patch_version)
        self.assertEqual("6.1.4-7870.1", microg_version)
        self.assertIn(
            'name = "SyMorphe UIS7870 Patches"',
            (self.patches / "patches/build.gradle.kts").read_text(encoding="utf-8"),
        )
        gms_text = next(self.patches.rglob("GmsCoreSupportPatch.kt")).read_text()
        self.assertIn('"com.sylong.autopatch.test"', gms_text)
        self.assertNotIn('"app.revanced.MICROG_PACKAGE_NAME"', gms_text)
        youtube_constants = (
            self.patches
            / "patches/src/main/kotlin/app/morphe/patches/youtube/misc/gms/Constants.kt"
        ).read_text()
        self.assertIn(
            '"com.sylong.autopatch.test.android.youtube"',
            youtube_constants,
        )
        self.assertNotIn('"app.morphe.android.youtube"', youtube_constants)
        microg_text = (self.microg / "build.gradle").read_text()
        self.assertIn('ext.basePackageName = "com.sylong.autopatch.test"', microg_text)
        self.assertIn("ext.appVersionName = '6.1.4-7870.1'", microg_text)
        self.assertIn("ext.appVersionCode = 260727001", microg_text)

    def test_prepares_patch_name_default_for_morphe_2_5(self) -> None:
        build = self.patches / "patches/build.gradle.kts"
        build.write_text(
            'patches {\n    about {\n'
            '        name = providers.gradleProperty("patchesName").getOrElse("Morphe Patches")\n'
            '        description = "Patches for Morphe"\n'
            '        source = "git@github.com:MorpheApp/morphe-patches.git"\n'
            '    }\n}\n'
            'val other = "Morphe Patches"\n',
            encoding="utf-8",
        )
        (self.patches / "gradle.properties").write_text("version = 2.5.0\n", encoding="utf-8")

        prepare_sources(
            self.patches, self.microg, load_profile(self.profile_path), "2.5.0", "6.1.4", 261213001
        )

        self.assertEqual(
            build.read_text(encoding="utf-8"),
            'patches {\n    about {\n'
            '        name = providers.gradleProperty("patchesName").getOrElse("SyMorphe UIS7870 Patches")\n'
            '        description = "Morphe patches derived for safe UIS7870 package coexistence"\n'
            '        source = "https://github.com/SYLONG7708/Morphe"\n'
            '    }\n}\n'
            'val other = "Morphe Patches"\n',
        )

    def test_rejects_missing_unknown_or_duplicate_patch_names(self) -> None:
        build = self.patches / "patches/build.gradle.kts"
        legacy = 'name = "Morphe Patches"'
        current = 'name = providers.gradleProperty("patchesName").getOrElse("Morphe Patches")'
        for declaration in (
            f"// {legacy}",
            current.replace("patchesName", "otherName"),
            current.replace("Morphe Patches", "Different Patches"),
            f"{legacy} + suffix",
            f"{legacy}\n{current}",
            f"{current}\n{current}",
            f'{legacy}\nname = "Different Patches"',
        ):
            with self.subTest(declaration=declaration):
                build.write_text(declaration, encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "patch name"):
                    replace_patch_name(build)
                self.assertEqual(build.read_text(encoding="utf-8"), declaration)

    def test_prepares_microg_7_version_declarations(self) -> None:
        (self.microg / "build.gradle").write_text(
            "\n".join(
                (
                    'ext.basePackageName = "app.revanced"',
                    'def ourGmsVersionCode = 255070000',
                    'def ourGmsVersionName = "7.0.0"',
                    'def ourVendingVersionCode = ourGmsVersionCode',
                    'def ourVendingVersionName = ourGmsVersionName',
                    'ext.appVersionCode = ourGmsVersionCode',
                )
            ),
            encoding="utf-8",
        )
        profile = load_profile(self.profile_path)

        _, microg_version = prepare_sources(
            self.patches,
            self.microg,
            profile,
            "1.37.0",
            "7.0.0",
            260903001,
        )

        self.assertEqual("7.0.0-7870.1", microg_version)
        microg_text = (self.microg / "build.gradle").read_text()
        self.assertIn('def ourGmsVersionName = "7.0.0-7870.1"', microg_text)
        self.assertIn("def ourGmsVersionCode = 260903001", microg_text)
        self.assertIn("ext.appVersionCode = ourGmsVersionCode", microg_text)

    def test_rejects_mismatched_profile_packages(self) -> None:
        self.profile_path.write_text(
            self.profile_path.read_text().replace(
                "microgPackage=com.sylong.autopatch.android.gms",
                "microgPackage=app.revanced.android.gms",
            ),
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ValueError, "microgPackage"):
            load_profile(self.profile_path)


if __name__ == "__main__":
    unittest.main()
