import copy
import base64
import json
import cloud
from cloud import current_channel
import unittest
import tempfile
from pathlib import Path
from unittest.mock import patch
import hashlib
from cloud import fetch_tool
from cloud import asset, next_code, variants, validate_source, validate_patch_result, GOOGLE_CERTS, ABIS


class ReleaseResolutionTest(unittest.TestCase):
    def release(self, tag, name, repo=cloud.PATCH_REPO):
        url = f'https://github.com/{repo}/releases/download/{tag}/{name}'
        return {'tag_name': tag, 'draft': False, 'prerelease': False,
                'assets': [{'name': name, 'browser_download_url': url, 'digest': 'sha256:' + 'a' * 64}]}

    def metadata(self, version, name):
        target = {'version': '21.23.492', 'isExperimental': False, 'minSdk': 28}
        package = {'packageName': 'com.google.android.youtube', 'targets': [target]}
        return {'version': version, 'patches': [
            {'name': name, 'default': True, 'compatiblePackages': [package]}]}

    def setUp(self):
        # v2.8.0 tagged the dev list, then published both JSON files in a child commit.
        self.latest = self.release('v2.8.0', 'patches-2.8.0.mpp')
        self.base = '1' * 40
        self.child = '2' * 40
        self.raw = f'https://raw.githubusercontent.com/{cloud.PATCH_REPO}'
        self.api = f'https://api.github.com/repos/{cloud.PATCH_REPO}'
        self.source = 'patches/src/main/kotlin/app/morphe/patches/shared/misc/gms'
        self.comparison = {'status': 'ahead', 'base_commit': {'sha': self.base},
                           'commits': [{'sha': self.child, 'parents': [{'sha': self.base}]}]}
        self.bundle = {'version': '2.8.0', 'download_url': self.latest['assets'][0]['browser_download_url']}
        self.published = self.metadata('2.8.0', 'MicroG support')
        self.files = {
            f'{self.api}/releases/latest': self.latest,
            f'{self.raw}/v2.8.0/patches-list.json': self.metadata('2.8.0-dev.7', 'MicroG support'),
            f'{self.api}/compare/v2.8.0...main?per_page=1': self.comparison,
            f'{self.raw}/{self.child}/patches-bundle.json': self.bundle,
            f'{self.raw}/{self.child}/patches-list.json': self.published,
            f'{self.raw}/v2.8.0/{self.source}/MicroGSupportPatch.kt':
                b'internal const val GMS_CORE_VENDOR_GROUP_ID = "app.morphe"',
        }
        def fetch(url):
            response = self.files[url]
            return response if isinstance(response, bytes) else json.dumps(response).encode()
        self.enterContext(patch('cloud.fetch', side_effect=fetch))
        self.log = self.enterContext(patch('cloud.print'))

    def test_release_commit_pins_both_documents_and_keeps_exact_version(self):
        metadata = cloud.patch_metadata(self.latest, self.latest['assets'][0])
        self.assertEqual(metadata, self.published)
        self.assertEqual(cloud.recommended(self.latest, metadata)['patches_version'], '2.8.0')
        self.published['version'] = '2.8.0-dev.7'
        with self.assertRaisesRegex(ValueError, 'match the verified release tag'):
            cloud.resolve_patches('2.7.0')

    def test_unrelated_commit_and_different_bundle_cannot_resolve_a_mismatch(self):
        for change in ({'status': 'diverged'}, {'commits': []},
                       {'commits': [{'sha': self.child, 'parents': [{'sha': '3' * 40}]}]},
                       {'commits': [{'sha': 'main', 'parents': [{'sha': self.base}]}]}):
            with patch.dict(self.comparison, change), self.assertRaises(ValueError):
                cloud.resolve_patches('2.7.0')
        for change in ({'version': '2.7.0'}, {'download_url': 'https://example.com/other.mpp'}):
            with patch.dict(self.bundle, change), self.assertRaises(ValueError):
                cloud.resolve_patches('2.7.0')

    def test_package_migration_selects_latest_compatible_stable_release_above_floor(self):
        compatible = self.release('v2.7.1', 'patches-2.7.1.mpp')
        self.files[f'{self.api}/releases?per_page=30&page=1'] = (
            [self.latest, dict(compatible, draft=True)] + [dict(compatible, prerelease=True)] * 28)
        self.files[f'{self.api}/releases?per_page=30&page=2'] = [compatible]
        self.files[f'{self.raw}/v2.7.1/patches-list.json'] = self.metadata('2.7.1', 'GmsCore support')
        self.files[f'{self.raw}/v2.7.1/{self.source}/GmsCoreSupportPatch.kt'] = (
            b'internal const val GMS_CORE_VENDOR_GROUP_ID = "app.revanced"')
        release, bundle, metadata, selection = cloud.resolve_patches('2.7.0')
        self.assertIn('v2.8.0 targets app.morphe.android.gms', self.log.call_args.args[0])
        self.assertEqual(release, compatible)
        self.assertEqual(bundle, compatible['assets'][0])
        self.assertEqual(metadata['version'], selection['patches_version'])
        self.assertEqual(selection['patches_version'], '2.7.1')
        with self.assertRaisesRegex(ValueError, 'No compatible'):
            cloud.resolve_patches('2.7.2')

    def test_missing_digest_or_ambiguous_support_never_searches_older_releases(self):
        with patch.dict(self.latest['assets'][0], digest=None), self.assertRaisesRegex(ValueError, 'digest'):
            cloud.resolve_patches('2.7.0')
        self.published['patches'] *= 2
        with self.assertRaisesRegex(ValueError, 'one default YouTube'):
            cloud.resolve_patches('2.7.0')
        self.log.assert_not_called()

    def test_microg_migration_checks_digest_and_keeps_detecting_updates(self):
        api = f'https://api.github.com/repos/{cloud.MICROG_REPO}'
        raw = f'https://raw.githubusercontent.com/{cloud.MICROG_REPO}'
        latest = self.release('8.0.0', 'microg-8.0.0.apk', cloud.MICROG_REPO)
        previous = self.release('7.6.2', 'microg-7.6.2.apk', cloud.MICROG_REPO)
        published = {'version_name': '7.6.2', 'sha256': 'a' * 64}
        self.files.update({
            f'{api}/releases/latest': latest,
            f'{raw}/8.0.0/build.gradle': b'    ext.basePackageName = "app.morphe"',
            f'{api}/releases?per_page=30&page=1': [latest, previous],
            f'{raw}/7.6.2/build.gradle': b'    ext.basePackageName = "app.revanced"',
        })
        self.assertEqual(cloud.resolve_microg(published)[0], previous)
        self.assertEqual(cloud.resolve_microg(published, 'app.morphe')[0], latest)
        with self.assertRaisesRegex(ValueError, 'digest changed'):
            cloud.resolve_microg(dict(published, sha256='b' * 64))
        self.files[f'{raw}/8.0.0/build.gradle'] = b'ext.basePackageName = "unknown"'
        with self.assertRaisesRegex(ValueError, 'Unknown MicroG'):
            cloud.resolve_microg(published)
        self.files[f'{raw}/8.0.0/build.gradle'] = b'ext.basePackageName = "app.revanced"'
        self.assertEqual(cloud.resolve_microg(published)[0], latest)
        with self.assertRaisesRegex(ValueError, 'predates'):
            cloud.resolve_microg(dict(published, version_name='8.0.1'))


class CloudPolicyTest(unittest.TestCase):
    def test_probe_reads_published_main_even_when_raw_cdn_is_stale(self):
        path = 'channels/blue-m-current.json' if (cloud.ROOT.parent/'channels/blue-m-current.json').is_file() else 'channels/blue-m-stable.json'
        def response(code):
            channel = {'channel':'blue-m-stable', 'schema':1, 'sequence':2026100945,
                       'packages':[{'package':'app.morphe.android.youtube','version_code':code}]}
            return json.dumps({'path':path, 'encoding':'base64',
                               'content':base64.encodebytes(json.dumps(channel).encode()).decode()})
        with patch('cloud.fetch', return_value=response(2026100945)) as fetch:
            self.assertEqual(next_code(current_channel()), 2026100946)
            fetch.assert_called_once_with('https://api.github.com/repos/SYLONG7708/Morphe/contents/'+path+'?ref=main')
        with patch('cloud.fetch', return_value=response(2026100944)), self.assertRaises(ValueError):
            current_channel()

    def test_tool_mirror_after_http_rate_limit(self):
        from urllib.error import HTTPError
        config = {'url':'https://primary.invalid/tool', 'mirrors':['https://mirror.invalid/tool'],
                  'sha256':hashlib.sha256(b'verified').hexdigest()}
        def download(url, path):
            if url == config['url']:
                raise HTTPError(url, 429, 'Too Many Requests', {}, None)
            path.write_bytes(b'verified')
        with tempfile.TemporaryDirectory() as root, patch('cloud.fetch', side_effect=download) as fetch:
            path = Path(root)/'tool'
            fetch_tool(path, config)
            fetch_tool(path, config)
            self.assertEqual(fetch.call_count, 2)
            self.assertEqual(path.read_bytes(), b'verified')

    def test_tool_checksum_failure_never_retries(self):
        config = {'url':'https://primary.invalid/tool', 'mirrors':['https://mirror.invalid/tool'],
                  'sha256':hashlib.sha256(b'verified').hexdigest()}
        with tempfile.TemporaryDirectory() as root, patch('cloud.fetch', side_effect=lambda url,p:p.write_bytes(b'bad')) as fetch:
            with self.assertRaises(ValueError):
                fetch_tool(Path(root)/'tool', config)
            self.assertEqual(fetch.call_count, 1)

    def test_playback_manifest_keeps_revision4_update_path_open(self):
        from publish import PLAYBACK_POLICY
        # The deployed 2026100905 parser rejects unknown/duplicate names or >3
        # clients before evaluating either YouTube or MicroG updates.
        self.assertEqual(PLAYBACK_POLICY['schema'], 1)
        self.assertTrue(4000 <= PLAYBACK_POLICY['buffering_ms'] <= 30000)
        clients = PLAYBACK_POLICY['clients']
        self.assertTrue(2 <= len(clients) <= 3)
        self.assertEqual(len(set(clients)), len(clients))
        self.assertTrue(set(clients) <= {'TV_SABR','ANDROID_CREATOR','TV_SIMPLY'})
    def test_old_channel_migrates_monotonically(self):
        self.assertEqual(next_code({'sequence':2026092404}),2026100920)
    def test_cloud_release_upgrades_locally_delivered_recovery(self):
        current = {'sequence':2026100905, 'packages':[
            {'package':'app.morphe.android.youtube','version_code':2026100905},
            {'package':'app.revanced.android.gms','version_code':255070225}]}
        self.assertGreater(next_code(current), 2026100916)
    def test_future_channel_never_downgrades(self):
        self.assertEqual(next_code({'sequence':2026100999}),2026101000)
    def test_installed_release_code_also_counted(self):
        self.assertEqual(next_code({'packages':[{'package':'app.morphe.android.youtube','version_code':2026100999}]}),2026101000)
    def test_exhaustion_is_safe(self):
        with self.assertRaises(ValueError):next_code({'sequence':2147483647})
    def test_ambiguous_assets_rejected(self):
        with self.assertRaises(ValueError):asset({'assets':[{'name':'a.mpp'},{'name':'b.mpp'}]},r'.+\.mpp')
    def test_missing_digest_rejected(self):
        with self.assertRaises(ValueError):asset({'assets':[{'name':'a.mpp'}]},r'.+\.mpp')
    def test_selects_monolithic_universal_only(self):
        page=''.join('<div class="table-row headerFont"><a href="/'+name+'-android-apk-download/"></a>'+kind+'>universal</div>'
            for name,kind in [('bundle','BUNDLE</span>'),('plain','>APK</span>')])
        self.assertEqual(variants(page,'https://www.apkmirror.com'),['https://www.apkmirror.com/plain-android-apk-download/'])
    def source(self):
        return dict(package='com.google.android.youtube',version_name='21.16.256',signature_verified=True,
                    signer_sha256=[next(iter(GOOGLE_CERTS))],abis=list(ABIS),min_sdk=28)
    def test_valid_source(self):validate_source(self.source(),'21.16.256')
    def test_invalid_source_identity(self):
        for field,value in [('package','evil'),('version_name','9.9.9'),('signature_verified',False),
                            ('signer_sha256',['0'*64]),('abis',['arm64-v8a']),('min_sdk',29)]:
            with self.subTest(field=field):
                item=self.source();item[field]=value
                with self.assertRaises(ValueError):validate_source(item,'21.16.256')

class PatchResultTest(unittest.TestCase):
    def setUp(self):
        self.selection = {'youtube_version': '21.20.405', 'default_patch_support_count': 2}
        # Desktop 1.19.0 report shape from the failed Blue M run 39828820427.
        self.current = {
            'success': True,
            'packageName': 'com.google.android.youtube',
            'packageVersion': '21.20.405',
            'appliedPatches': ['GmsCore support', 'Spoof video streams'],
            'failedPatches': [],
            'stepResults': [{'step': 'PATCHING', 'success': True},
                            {'step': 'REBUILDING', 'success': True}],
        }
        self.legacy = copy.deepcopy(self.current)
        self.legacy['patchingSteps'] = self.legacy.pop('stepResults')
        self.legacy.pop('success')  # Legacy Kotlin serialization omits default True.
        self.legacy['appliedPatches'] = [{'name': name} for name in self.current['appliedPatches']]

    def reports(self):
        return [('stepResults', copy.deepcopy(self.current)),
                ('patchingSteps', copy.deepcopy(self.legacy))]

    def test_current_engine_report_and_legacy_cli_report(self):
        for key, report in self.reports():
            with self.subTest(schema=key):
                validate_patch_result(report, self.selection)
                report['success'] = True
                validate_patch_result(report, self.selection)

    def test_current_report_requires_explicit_success(self):
        self.current.pop('success')
        with self.assertRaises(ValueError):
            validate_patch_result(self.current, self.selection)

    def test_overall_failure_and_non_boolean_success_rejected(self):
        for key, report in self.reports():
            for success in (False, None, 'true', 'false', 1, 0):
                with self.subTest(schema=key, success=success):
                    report['success'] = success
                    with self.assertRaises(ValueError):
                        validate_patch_result(report, self.selection)

    def test_failed_patches_and_malformed_failure_list_rejected(self):
        for key, report in self.reports():
            for failed in ([{'name': 'GmsCore support', 'error': 'failed'}], None, {}, '', False):
                with self.subTest(schema=key, failed=failed):
                    report['failedPatches'] = failed
                    with self.assertRaises(ValueError):
                        validate_patch_result(report, self.selection)

    def test_missing_required_report_fields_rejected(self):
        for key, report in self.reports():
            for field in (key, 'failedPatches', 'packageVersion', 'appliedPatches'):
                with self.subTest(schema=key, field=field):
                    incomplete = copy.deepcopy(report)
                    incomplete.pop(field)
                    with self.assertRaises(ValueError):
                        validate_patch_result(incomplete, self.selection)

    def test_empty_and_malformed_step_results_rejected(self):
        for key, report in self.reports():
            for steps in ([], None, {}, 'success', [None], [{}],
                          [{'step': 'PATCHING'}], [{'step': [], 'success': True}]):
                with self.subTest(schema=key, steps=steps):
                    report[key] = steps
                    with self.assertRaises(ValueError):
                        validate_patch_result(report, self.selection)

    def test_each_step_must_explicitly_succeed(self):
        for key, report in self.reports():
            for index in range(2):
                for success in (False, None, 'true', 'false', 1, 0):
                    with self.subTest(schema=key, index=index, success=success):
                        failed = copy.deepcopy(report)
                        failed[key][index]['success'] = success
                        with self.assertRaises(ValueError):
                            validate_patch_result(failed, self.selection)

    def test_both_unsigned_build_steps_required(self):
        for key, report in self.reports():
            for step in report[key]:
                with self.subTest(schema=key, remaining=step['step']):
                    incomplete = copy.deepcopy(report)
                    incomplete[key] = [step]
                    with self.assertRaises(ValueError):
                        validate_patch_result(incomplete, self.selection)

    def test_extra_failed_step_is_not_ignored(self):
        for key, report in self.reports():
            with self.subTest(schema=key):
                report[key].append({'step': 'SIGNING', 'success': False})
                with self.assertRaises(ValueError):
                    validate_patch_result(report, self.selection)

    def test_one_schema_cannot_mask_failure_in_the_other(self):
        report = dict(self.current, patchingSteps=self.legacy['patchingSteps'])
        validate_patch_result(report, self.selection)
        for key in ('stepResults', 'patchingSteps'):
            for steps in (None, [], [{'step': 'PATCHING', 'success': False}]):
                with self.subTest(schema=key, steps=steps):
                    failed = copy.deepcopy(report)
                    failed[key] = steps
                    with self.assertRaises(ValueError):
                        validate_patch_result(failed, self.selection)

    def test_wrong_target_and_incomplete_patch_selection_rejected(self):
        for key, report in self.reports():
            for field, value in (('packageVersion', '21.16.256'),
                                 ('appliedPatches', ['GmsCore support']),
                                 ('appliedPatches', []), ('appliedPatches', None),
                                 ('appliedPatches', 'not a patch list'),
                                 ('appliedPatches', {'one': True, 'two': True})):
                with self.subTest(schema=key, field=field, value=value):
                    incomplete = copy.deepcopy(report)
                    incomplete[field] = value
                    with self.assertRaises(ValueError):
                        validate_patch_result(incomplete, self.selection)

    def test_non_object_reports_rejected(self):
        for report in (None, [], 'success', True):
            with self.subTest(report=report), self.assertRaises(ValueError):
                validate_patch_result(report, self.selection)


if __name__=='__main__':unittest.main()
