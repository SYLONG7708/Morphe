"""Build-only automation. This process never receives production signing credentials."""
import argparse
import base64
import hashlib
import html
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

import build
from recommended_policy import recommended, version

ROOT = Path(__file__).resolve().parent
REPO = 'SYLONG7708/Morphe'
PATCH_REPO = 'MorpheApp/morphe-patches'
MICROG_REPO = 'MorpheApp/MicroG-RE'
MICROG_CERT = '0b6c9515afb195fac59601696ba0a7907a0b217ccf720b43148427ccf64343e7'
GOOGLE_CERTS = {
    '5aad2bee6db95d17e05a08d7d1e64c10a1511879154483916b6ae6c7fd9cb0c6',
    '3d7a1223019aa39d9ea0e3436ab7c0896bfb4fb679f4de5fe7c23f326c8f994a',
    '3257d599a49d2c961a471ca9843f59d341a405884583fc087df4237b733bbd6d',
}
ABIS = {'arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'}
# Local repair 2026100919 preserves TLS and exact-artifact update recovery (revision 10).
# Reserve its code so a future public release upgrades these installations.
MIN_RELEASE_CODE = 2026100920
KNOWN_GOOGLE = {'21.16.256': '724d2bf15d31dac98db00d82914db3876edf66e62fe2845001f204209ecf4c00'}


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def fetch(url, destination=None):
    if urllib.parse.urlparse(url).scheme != 'https':
        raise ValueError('HTTPS is required')
    request = urllib.request.Request(url, headers={'User-Agent': 'SyMorphe/1.1.104-local (Android 33)'})
    for attempt in range(3):
        try:
            with urllib.request.urlopen(request, timeout=90) as response:
                if destination is None:
                    return response.read(4 * 1024 * 1024)
                destination.parent.mkdir(parents=True, exist_ok=True)
                temporary = destination.with_suffix(destination.suffix + '.part')
                with temporary.open('wb') as out:
                    shutil.copyfileobj(response, out, 1024 * 1024)
                temporary.replace(destination)
                return destination
        except Exception:
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)


def stable_release(repo):
    result = json.loads(fetch('https://api.github.com/repos/' + repo + '/releases/latest'))
    if result.get('draft') is not False or result.get('prerelease') is not False:
        raise ValueError('Stable published releases only')
    version(result['tag_name'].removeprefix('v'))
    return result


def stable_candidates(repo, published_version):
    """Check latest first. Search release history only for a different package line."""
    floor = version(published_version)
    latest = stable_release(repo)
    ceiling = version(latest['tag_name'].removeprefix('v'))
    if ceiling < floor:
        raise ValueError('Latest stable release predates the published channel')
    yield latest
    if ceiling == floor:
        return
    page = 1
    while True:
        releases = json.loads(fetch(
            f'https://api.github.com/repos/{repo}/releases?per_page=30&page={page}'))
        for release in releases:
            if release.get('draft') is not False or release.get('prerelease') is not False:
                continue
            candidate = version(release['tag_name'].removeprefix('v'))
            if floor <= candidate < ceiling:
                yield release
            if candidate == floor:
                return
        if len(releases) < 30:
            return
        page += 1


def asset(release, pattern):
    matches = [a for a in release['assets'] if re.fullmatch(pattern, a['name'])]
    if len(matches) != 1:
        raise ValueError('Ambiguous official release asset: ' + pattern)
    result = matches[0]
    if not re.fullmatch('sha256:[0-9a-f]{64}', result.get('digest') or ''):
        raise ValueError('Official release asset has no SHA-256 digest')
    return result


def patch_metadata(release, bundle):
    tag = release['tag_name']
    expected = tag.removeprefix('v')
    raw = f'https://raw.githubusercontent.com/{PATCH_REPO}'
    metadata = json.loads(fetch(f'{raw}/{tag}/patches-list.json'))
    if metadata.get('version') == expected:
        return metadata

    # Since v2.8.0 upstream publishes both JSON files after tagging the release.
    # Pin the first commit after the tag, even if main advances between reads.
    comparison = json.loads(fetch(
        f'https://api.github.com/repos/{PATCH_REPO}/compare/{tag}...main?per_page=1'))
    base = comparison['base_commit']['sha']
    commits = comparison['commits']
    if (comparison['status'] != 'ahead' or len(commits) != 1
            or not re.fullmatch('[0-9a-f]{40}', base)
            or [p['sha'] for p in commits[0]['parents']] != [base]
            or not re.fullmatch('[0-9a-f]{40}', commits[0]['sha'])):
        raise ValueError('No metadata publication directly after the patch tag')
    origin = f"{raw}/{commits[0]['sha']}"
    published = json.loads(fetch(f'{origin}/patches-bundle.json'))
    url = f"https://github.com/{PATCH_REPO}/releases/download/{tag}/{bundle['name']}"
    if (published.get('version') != expected or published.get('download_url') != url
            or bundle['browser_download_url'] != url):
        raise ValueError('Published metadata does not identify the official patch asset')
    return json.loads(fetch(f'{origin}/patches-list.json'))


def supports_channel(repo, tag, path, declaration, target='app.revanced'):
    # Both projects changed the MicroG package. Inspect tagged declarations as
    # data only. Assembly and signing still verify the actual APK independently.
    source = fetch(f'https://raw.githubusercontent.com/{repo}/{tag}/{path}').decode()
    vendors = re.findall(rf'^\s*{re.escape(declaration)}\s*=\s*"([^"]+)"\s*$', source, re.MULTILINE)
    if target not in ('app.revanced','app.morphe') or vendors not in (['app.revanced'], ['app.morphe']):
        raise ValueError(f'Unknown MicroG package declaration in {repo} {tag}')
    if vendors == [target]:
        return True
    print(f'::warning::{repo} {tag} targets {vendors[0]}.android.gms. Expected {target}.android.gms. Checking compatible stable releases.')
    return False


def resolve_patches(published_version, target='app.revanced'):
    # The support patch and its Kotlin source were renamed together.
    names = {'GmsCore support': 'GmsCoreSupportPatch', 'MicroG support': 'MicroGSupportPatch'}
    for release in stable_candidates(PATCH_REPO, published_version):
        bundle = asset(release, r'.+\.mpp')
        metadata = patch_metadata(release, bundle)
        selection = recommended(release, metadata)
        matches = [names[p['name']] for p in metadata['patches']
                   if p.get('default') is True and p.get('name') in names
                   and any(pkg.get('packageName') == 'com.google.android.youtube'
                           for pkg in p.get('compatiblePackages') or [])]
        if len(matches) != 1:
            raise ValueError('Expected one default YouTube MicroG support patch')
        path = f'patches/src/main/kotlin/app/morphe/patches/shared/misc/gms/{matches[0]}.kt'
        if supports_channel(PATCH_REPO, release['tag_name'], path,
                            'internal const val GMS_CORE_VENDOR_GROUP_ID', target):
            return release, bundle, metadata, selection
    raise ValueError('No compatible stable patches at or above the published version')


def resolve_microg(published, target='app.revanced'):
    for release in stable_candidates(MICROG_REPO, published['version_name']):
        apk = asset(release, r'microg-[0-9.]+\.apk')
        tag = release['tag_name']
        if supports_channel(MICROG_REPO, tag, 'build.gradle', 'ext.basePackageName', target):
            if (tag.removeprefix('v') == published['version_name']
                    and apk['digest'] != 'sha256:' + published['sha256']):
                raise ValueError('Published MicroG digest changed')
            return release, apk
    raise ValueError('No compatible stable MicroG at or above the published version')


def download_asset(value):
    path = ROOT/'inputs'/value['name']
    expected = value['digest'].removeprefix('sha256:')
    if not path.exists() or build.digest(path) != expected:
        fetch(value['browser_download_url'], path)
    if build.digest(path) != expected or path.stat().st_size != value['size']:
        raise ValueError('Official asset digest/size mismatch')
    return path


def fingerprint(selection, assets):
    source = hashlib.sha256()
    files = list((ROOT/'src').rglob('*.java')) + [ROOT/name for name in
        ['build.py', 'cloud.py', 'publish.py', 'verify_apk.py', 'profile_contract.py', 'recommended_policy.py', 'tool-lock.json', 'rollout.json']]
    for path in sorted(files):
        source.update(path.relative_to(ROOT).as_posix().encode())
        source.update(path.read_bytes().replace(b'\r\n', b'\n'))
    data = {'source': source.hexdigest(), 'selection': selection,
            'assets': {key: value['digest'] for key, value in assets.items()}}
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


def next_code(current):
    previous = max((p['version_code'] for p in current.get('packages', [])
                    if p['package'] == 'app.morphe.android.youtube'), default=0)
    result = max(MIN_RELEASE_CODE, previous + 1, current.get('sequence', 0) + 1)
    if result > 2147483647:
        raise ValueError('Android versionCode exhausted')
    return result


def current_channel():
    # The raw CDN can lag a completed publish. Use the same main-branch
    # contents API as the final compare-and-swap instead of guessing a code.
    path = 'channels/blue-m-current.json' if (ROOT.parent/'channels/blue-m-current.json').is_file() else 'channels/blue-m-stable.json'
    entry = json.loads(fetch(f'https://api.github.com/repos/{REPO}/contents/{path}?ref=main'))
    if entry.get('path') != path or entry.get('encoding') != 'base64':
        raise ValueError('Invalid stable channel response')
    data = base64.b64decode(''.join(entry['content'].split()), validate=True)
    manifest = json.loads(data)
    codes = [x['version_code'] for x in manifest.get('packages', [])
             if x.get('package') == 'app.morphe.android.youtube']
    if (manifest.get('channel') != 'blue-m-stable' or manifest.get('schema') != 1 or
            type(manifest.get('sequence')) is not int or codes != [manifest['sequence']]):
        raise ValueError('Stable channel sequence differs from published APK')
    return manifest


def probe(force=False):
    current = current_channel()
    microg, = [p for p in current['packages'] if p['package'] in ('app.revanced.android.gms','app.morphe.android.gms')]
    releases = {'desktop': stable_release('MorpheApp/morphe-desktop')}
    assets = {'desktop': asset(releases['desktop'], r'morphe-desktop-.+-all\.jar')}
    releases['patches'], assets['patches'], metadata, selection = resolve_patches(
        current['upstream']['patches_version'], 'app.morphe')
    releases['microg'], assets['microg'] = resolve_microg(microg, 'app.morphe')
    if version(selection['patches_version']) < version('2.8.0') or version(releases['microg']['tag_name'].removeprefix('v')) < version('8.0.0'):
        raise ValueError('New service and updated support patch required together')
    digest = fingerprint(selection, assets)
    changed = force or current.get('client', {}).get('fingerprint') != digest
    plan = {'changed': changed, 'fingerprint': digest, 'selection': selection, 'assets': assets,
            'previous_sequence': current['sequence'], 'code': next_code(current),
            'source_commit': os.environ.get('GITHUB_SHA', 'local-verified'),
            'microg_version': releases['microg']['tag_name'].removeprefix('v')}
    plan['tag'] = 'blue-m-' + str(plan['code'])
    write(ROOT/'build/plan.json', plan)
    write(ROOT/'selection.json', selection)
    write(ROOT/'inputs/patches-list.json', metadata)
    for key, release in releases.items(): write(ROOT/'evidence'/(key+'-release.json'), release)
    if os.environ.get('GITHUB_OUTPUT'):
        with open(os.environ['GITHUB_OUTPUT'], 'a') as out:
            out.write('changed=' + str(changed).lower() + '\n')
    print(json.dumps({'changed': changed, 'code': plan['code'], 'selection': selection,
                      'microg_version': plan['microg_version']}))
    return plan


def fetch_tool(path, item):
    if path.exists() and build.digest(path) == item['sha256']:
        return
    sources = [item['url'], *item.get('mirrors', [])]
    for index, url in enumerate(sources):
        try:
            fetch(url, path)
        except OSError as error:
            if index + 1 == len(sources):
                raise
            print(f'{path.name}: {urllib.parse.urlparse(url).hostname} unavailable ({error}), trying pinned mirror')
            continue
        # A mirror may only supply byte-identical content. Never retry a hash failure.
        if build.digest(path) != item['sha256']:
            raise ValueError('Build dependency digest mismatch: ' + path.name)
        return


def tools():
    for name, item in json.loads((ROOT/'tool-lock.json').read_text()).items():
        fetch_tool(ROOT/'tools'/name, item)


def variants(page, base):
    result = []
    for row in page.split('<div class="table-row headerFont">')[1:]:
        # Only monolithic universal APKs; bundles/splits are intentionally rejected.
        if 'BUNDLE</span>' in row or '>APK</span>' not in row or '>universal</div>' not in row:
            continue
        match = re.search(r'href="([^"]*android-apk-download/)"', row)
        if match: result.append(urllib.parse.urljoin(base, html.unescape(match[1])))
    return list(dict.fromkeys(result))


def google_apk(selected):
    path = ROOT/'inputs/youtube-google.apk'
    expected = KNOWN_GOOGLE.get(selected)
    # Cached inputs are still verified by apksigner below, including unknown new versions.
    if path.exists() and expected and build.digest(path) == expected:
        return path
    base = 'https://www.apkmirror.com/apk/google-inc/youtube/youtube-' + selected.replace('.', '-') + '-release/'
    candidates = variants(fetch(base).decode(), base)
    if len(candidates) != 1:
        raise ValueError('No unambiguous universal APK for official recommended version; keep current release')
    variant = candidates[0]
    page = fetch(variant).decode()
    match = re.search(r'<a[^>]*class="[^"]*\bdownloadButton\b[^"]*"[^>]*href="([^"]+)"', page)
    if not match: raise ValueError('APK source unavailable; keep current release')
    page = fetch(urllib.parse.urljoin(variant, html.unescape(match[1]))).decode()
    links = re.findall(r'href="([^"]*download\.php[^\"]*)"', page)
    if not links: raise ValueError('APK source unavailable; keep current release')
    fetch(urllib.parse.urljoin(variant, html.unescape(links[0])), path)
    if expected and build.digest(path) != expected: raise ValueError('Audited Google APK digest changed')
    write(ROOT/'evidence/google-source.json', {'url': variant, 'sha256': build.digest(path)})
    return path


def identity(apk, log):
    folder = ROOT/'evidence/identity'
    build.run([sys.executable, ROOT/'verify_apk.py', apk, folder], log)
    return json.loads((folder/(apk.stem+'-identity.json')).read_text())


def validate_source(info, selected):
    if info['package'] != 'com.google.android.youtube' or info['version_name'] != selected:
        raise ValueError('Incorrect Google APK identity')
    if not info['signature_verified'] or not info['signer_sha256'] or not set(info['signer_sha256']).issubset(GOOGLE_CERTS):
        raise ValueError('Untrusted Google APK signer')
    if set(info['abis']) != ABIS or int(info['min_sdk']) > 28:
        raise ValueError('APK excludes supported head units')


def validate_patch_result(result, selection):
    if not isinstance(result, dict):
        raise ValueError('Invalid official patching report')
    # Desktop 1.19 uses stepResults and always emits success. Older CLI
    # reports use patchingSteps and omit success when it has its default True.
    step_keys = [key for key in ('patchingSteps', 'stepResults') if key in result]
    if (not step_keys or result.get('success', 'stepResults' not in result) is not True
            or result.get('failedPatches') != []):
        raise ValueError('Official patching failed; preserve published release')
    for key in step_keys:
        steps = result[key]
        if (not isinstance(steps, list) or not steps
                or any(not isinstance(step, dict) or step.get('success') is not True
                       or not isinstance(step.get('step'), str) for step in steps)
                or not {'PATCHING', 'REBUILDING'}.issubset(step['step'] for step in steps)):
            raise ValueError('Official patching incomplete or failed; preserve published release')
    applied = result.get('appliedPatches')
    if (result.get('packageVersion') != selection['youtube_version']
            or not isinstance(applied, list)
            or len(applied) < selection['default_patch_support_count']):
        raise ValueError('Incomplete patch selection')


def assemble():
    plan = json.loads((ROOT/'build/plan.json').read_text())
    if not plan['changed']: return
    tools()
    paths = {key: download_asset(value) for key, value in plan['assets'].items()}
    source = google_apk(plan['selection']['youtube_version'])
    clean_env = os.environ.copy()
    # No credentials/tokens inherited by upstream patch tooling.
    for key in list(clean_env):
        if any(word in key.upper() for word in ['TOKEN', 'SECRET', 'PASSWORD', 'KEYSTORE', 'SIGNING']):
            clean_env.pop(key)
    clean_env['MORPHE_DATA_DIR'] = str(ROOT/'desktop-data')
    with (ROOT/'build/assembly.log').open('wb') as log:
        validate_source(identity(source, log), plan['selection']['youtube_version'])
        microg = identity(paths['microg'], log)
        if microg['package'] != 'app.morphe.android.gms' or microg['signer_sha256'] != [MICROG_CERT] or microg['version_name'] != plan['microg_version']:
            raise ValueError('Official MicroG identity changed')
        patched = ROOT/'inputs/youtube-recommended-patched.apk'
        try:
            build.run([build.jtool('java'), '-Xmx4g', '-jar', paths['desktop'], 'patch', source,
                       '-p', paths['patches'], '--unsigned', '-o', patched,
                       '-r', ROOT/'evidence/patch-result.json'], log, clean_env)
            result = json.loads((ROOT/'evidence/patch-result.json').read_text())
            validate_patch_result(result, plan['selection'])
            (ROOT/'inputs/recommended-base-sha256.txt').write_text(build.digest(patched))
            build.run([sys.executable, ROOT/'run_tests.py'], log)
            build.run([sys.executable, '-m', 'unittest', 'test_cloud', 'test_recommended_policy', 'test_build', 'test_profile_contract'], log)
            build.run([sys.executable, ROOT/'build.py', 'release', '--unsigned', '--code', plan['code']], log, clean_env)
        except (RuntimeError, ValueError):
            log.flush()
            for diagnostic in (ROOT/'build/assembly.log', ROOT/'build/release/build.log'):
                if diagnostic.is_file():
                    lines = diagnostic.read_text(encoding='utf-8', errors='replace')[-10000:].splitlines()
                    for line in lines[-45:]:
                        print(f'[Unsigned {diagnostic.name}] {line}', file=sys.stderr)
            raise
    out = ROOT/'dist'; out.mkdir(exist_ok=True)
    shutil.copyfile(ROOT/'build/release/aligned.apk', out/'BlueM-unsigned.apk')
    shutil.copyfile(paths['microg'], out/'MicroG.apk')
    write(out/'plan.json', plan)
    write(out/'checksums.json', {name: build.digest(out/name) for name in ['BlueM-unsigned.apk', 'MicroG.apk']})
    for path in [ROOT/'build/assembly.log', ROOT/'build/release/build.log', ROOT/'evidence/patch-result.json']:
        shutil.copyfile(path, out/path.name)
    print('Verified unsigned release is ready for the separate signing job.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('action', choices=['probe', 'tools', 'assemble'])
    parser.add_argument('--force', action='store_true')
    args = parser.parse_args()
    if args.action == 'probe': probe(args.force)
    elif args.action == 'tools': tools()
    else: assemble()
