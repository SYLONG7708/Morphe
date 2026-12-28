"""Sign verified artifacts and atomically publish an immutable Blue M channel."""
import argparse
import base64
import datetime
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
from pathlib import Path
import build
from cloud import ROOT, REPO, MICROG_CERT, ABIS, write, fingerprint

DIST = ROOT/'dist'
READY = ROOT/'build/publish-ready'
# Revision 4 validates these names before checking APK updates. Keep the wire
# policy compatible; revision 6 adds VisionOS locally according to JS capability.
PLAYBACK_POLICY = {'schema': 1, 'buffering_ms': 6000,
                   'clients': ['TV_SABR', 'ANDROID_CREATOR', 'TV_SIMPLY']}


def gh(*args, data=None, missing=False):
    command = ['gh', *map(str, args)]
    if data is not None: command += ['--input', '-']
    result = subprocess.run(command, input=json.dumps(data).encode() if data is not None else None,
        capture_output=True, timeout=600, creationflags=0x08000000 if os.name == 'nt' else 0)
    if result.returncode:
        if missing and b'404' in result.stderr: return None
        raise RuntimeError(result.stderr.decode(errors='replace'))
    return result.stdout


def api(path, data=None, method=None, missing=False):
    args = ['api', path]
    if method: args += ['--method', method]
    raw = gh(*args, data=data, missing=missing)
    return json.loads(raw) if raw else None


def identity(apk, log):
    build.run([sys.executable, ROOT/'verify_apk.py', apk, READY/'verification'], log)
    return json.loads((READY/'verification'/(apk.stem+'-identity.json')).read_text())




def rollout():
    config = json.loads((ROOT/'rollout.json').read_text(encoding='utf-8'))
    if config.get('schema') != 1 or set(config) != {'schema','general','gt6'}:
        raise ValueError('Expected the general and gt6 groups')
    for group in ('general','gt6'):
        rule = config[group]
        if set(rule) != {'paused','hold_models','delay_minutes'} or type(rule['paused']) is not bool:
            raise ValueError('Invalid group rule')
        supported = {'gt6'} if group=='gt6' else {'7862','7870','7865','9863','825','ums512','unknown'}
        if type(rule['hold_models']) is not list or not set(rule['hold_models']).issubset(supported):
            raise ValueError('Invalid model hold')
        if type(rule['delay_minutes']) is not int or not 0 <= rule['delay_minutes'] <= 1440:
            raise ValueError('Invalid rollout delay')
    return config


def generate_routes(manifest, log):
    config = rollout()
    published = datetime.datetime.fromisoformat(manifest['published_at'])
    for group in ('general','gt6'):
        rule = config[group]
        gate = published + datetime.timedelta(minutes=rule['delay_minutes'])
        target = READY/('blue-m-'+group+'.json')
        write(target, manifest | {'delivery':{'schema':1, 'group':group, 'paused':rule['paused'],
            'hold_models':rule['hold_models'], 'not_before_ms':int(gate.timestamp()*1000)}})
        build.sign_manifest(target, READY/(target.name+'.sig'), log)


def files_for_release(bootstrap):
    # All feeds refer to the same immutable APKs. Older clients must see the
    # transition build and its original companion first, even after migration.
    files=[]
    for key in ('current','general','gt6') + (('stable',) if bootstrap else ()):
        name='blue-m-'+key+'.json'
        if key=='current':
            for suffix in ('','.sig'):
                shutil.copyfile(READY/('blue-m-stable.json'+suffix), READY/(name+suffix))
        raw=(READY/name).read_bytes()
        sig=(READY/(name+'.sig')).read_bytes().strip()
        if not 0 < len(sig) <= 8192 or not 0 < len(raw) <= 131072:
            raise ValueError('Invalid signed release length')
        base64.b64decode(sig, validate=True)
        if key in ('general','gt6') and json.loads(raw)['delivery']['group']!=key:
            raise ValueError('Channel route differs from its signed audience')
        (READY/(name+'.bundle')).write_bytes(sig+b'\n'+raw)
        files.extend([name,name+'.sig',name+'.bundle'])
    return files


def prepare(local=False):
    READY.mkdir(parents=True, exist_ok=True)
    plan = json.loads((ROOT/'build/plan.json' if local else DIST/'plan.json').read_text())
    if fingerprint(plan['selection'], plan['assets']) != plan['fingerprint']:
        raise ValueError('Signing checkout differs from tested source')
    youtube = READY/('BlueM-' + plan['selection']['youtube_version'] + '-' + str(plan['code']) + '.apk')
    microg = READY/('MicroG-' + plan['microg_version'] + '.apk')
    with (READY/'signing.log').open('wb') as log:
        if local:
            shutil.copyfile(ROOT/'build/release/BlueM.apk', youtube)
            shutil.copyfile(ROOT/'inputs'/plan['assets']['microg']['name'], microg)
        else:
            sums = json.loads((DIST/'checksums.json').read_text())
            for name in ['BlueM-unsigned.apk', 'MicroG.apk']:
                if build.digest(DIST/name) != sums[name]: raise ValueError('Build artifact was damaged')
            build.verify_profiles(DIST/'BlueM-unsigned.apk')
            env = build.signing_env()
            build.run([build.atool('apksigner'), 'sign', '--ks', env['SYMORPHE_KEYSTORE_FILE'],
                '--ks-key-alias', env['KEYSTORE_ENTRY_ALIAS'], '--ks-pass', 'env:KEYSTORE_PASSWORD',
                '--key-pass', 'env:KEYSTORE_ENTRY_PASSWORD', '--out', youtube, DIST/'BlueM-unsigned.apk'], log, env)
            shutil.copyfile(DIST/'MicroG.apk', microg)
        profile = build.verify_profiles(youtube)
        if 'sha256:' + build.digest(microg) != plan['assets']['microg']['digest']:
            raise ValueError('MicroG differs from official release')
        packages = []
        for apk, package, certificate in [(youtube, 'app.morphe.android.youtube', build.CERT),
                                         (microg, 'app.morphe.android.gms', MICROG_CERT)]:
            info = identity(apk, log)
            if info['package'] != package or info['signer_sha256'] != [certificate] or set(info['abis']) != ABIS:
                raise ValueError('Signed APK identity/ABI validation failed')
            if apk == microg and info['version_name'] != plan['microg_version']:
                raise ValueError('Official service version does not match the tested plan')
            if apk == youtube and (info['version_code'] != plan['code'] or info['version_name'] != plan['selection']['youtube_version']):
                raise ValueError('Signed APK version differs from plan')
            packages.append({key: info[key] for key in ['package','version_code','version_name','size','sha256','abis']}
                | {'min_sdk': int(info['min_sdk']), 'signer_sha256':certificate,
                   'url':f'https://github.com/{REPO}/releases/download/{plan["tag"]}/{apk.name}'})
        manifest = {'schema':1, 'channel':'blue-m-stable', 'sequence':plan['code'],
            'published_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'upstream':plan['selection'], 'packages':packages,
            'client':{'revision':17,'baseline_profile':profile,'fingerprint':plan['fingerprint'],'source_commit':plan['source_commit']},
            'playback':PLAYBACK_POLICY}
        write(READY/'blue-m-stable.json', manifest)
        # Compile only our small standard-library signer in the secret-bearing job.
        (ROOT/'build/tools').mkdir(parents=True, exist_ok=True)
        build.run([build.jtool('javac'), '-d', ROOT/'build/tools', ROOT/'src/tools/SignManifest.java'], log)
        build.sign_manifest(READY/'blue-m-stable.json', READY/'blue-m-stable.json.sig', log)
        generate_routes(manifest, log)
    write(READY/'plan.json', plan)
    notes = f'''藍色 M 穩定版

- 一般車機和賓士 GT6 使用同一份主程式，分開驗證簽署通道。依實際 WebView 功能顯示播放檢查，閒置時可前往 Google Play。原廠或商店未提供更新時請向原廠確認。
- 舊版先經相容過渡版，收到新版 MicroG 時先安裝服務再換主程式。保留先前的服務，視需要重新登入或確認 Android 權限。


YouTube {plan['selection']['youtube_version']} / Morphe patches {plan['selection']['patches_version']} / 官方 MicroG {plan['microg_version']}。

- 外觀預設深色，藍色 M 會沿用已儲存的外觀選擇。
- 交由 Android 安裝時，等待該安裝工作階段完成並核對實際安裝的 APK。
- 開啟時在背景檢查與下載。「更新中心」可看進度、暫停續傳，並在 Android 要求時開始確認安裝。
- 初次開啟會先進入 MicroG 設定，服務就緒後開啟藍色 M。
- 更新入口會沿橫向車機的首頁工具列定位。初次設定可從同一畫面前往 Android 確認 MicroG 的背景執行權限。
- 修正部分 Android 10 車機點原廠桌面的藍色 M 圖示後立即返回桌面的問題。更新完成後可從原本的圖示開啟。
- 子母畫面預設關閉，可從藍色 M 設定手動開啟。已儲存的選擇會沿用。
- 發布前核對原生子母畫面預設值、播放自動復原與影視直播橋接所需介面。
- 以版號、簽章、SHA-256、Android／ABI 及修復版本共同判斷更新；同版不同檔案、本機版本較新及不相容版本均明確提示。
- 安裝完成後立即重新取得簽署頻道，修正舊快取造成延後取得最新版本的問題。
- 啟動時優先檢查簽署頻道，閒置時自動下載相容新版。
- 裝置已安裝同簽章的較高版本時，會清理過期的下載紀錄並繼續檢查。
- 統一車機與雲端的 Android 9 共用版本選擇，避免誤報只適用較新 Android 的版本。
- GitHub 支援分段時並行下載藍色 M 與 MicroG，依序合併後再次驗證整份 APK。需要時以一般下載接續，並顯示進度。
- 下載完成驗證 SHA-256、簽章、套件與版本。已授予安裝來源權限時，自動交給 Android 安裝。
- 首次開啟或更新時，未授權的裝置會在背景保留已驗證的更新並留在 App。使用者明確選擇「允許安裝」才開啟 Android 的來源授權畫面。
- 缺少 MicroG 時顯示原生初次設定頁，取代開啟網頁並結束程式的舊流程。
- 修正缺少 MicroG 時 HTTPS 被全域 SSL guard 阻擋，下載仍保留平台憑證與主機名驗證。
- 安裝完成後等待系統交易完成再進入 YouTube；車機缺少電池設定入口時提供替代設定頁。
- 修正首頁預載資訊誤判成正在播放、導致更新一直等待的問題；真正播放中仍保護播放。
- 已驗證 APK 可離線接續安裝；保留帳號與設定，沿用正式簽章。
- 修正首次設定重新啟動／程序中斷後遺失系統安裝確認的情況，從原系統交易繼續安裝，無須重新下載或等待一小時。
- 每次開啟都查核簽署頻道。下載顯示速度和進度，暫停後可續傳。允許安裝來源後，閒置時自動帶出系統確認。
- 支援的系統安裝器會獨立顯示換版進度及「開啟」，避免藍色 M 被 Android 替換時連帶關閉進度畫面。取消後保留已驗證的安裝檔，不連續彈窗。
- 更新清單與簽章以單一檔案傳送，避免發布時不同快取取得不同版本。更新已安裝的 MicroG 也由支援的系統安裝器顯示進度，完成後請選「完成」。
- 修正緩衝圖示反覆出現、影片卻沒有前進時未啟動恢復的問題。暫停、切換影片與離線時不會強迫播放。
- 內建啟動、分頁、播放及更新流程的基準設定檔。更新後首次開啟會在背景提交，由 Android 安排編譯。
- 修訂 16 起，每版均依最終 APK 重建並核對設定檔，保留前景安裝、TLS 與安裝恢復。

保留既有播放錯誤恢復。Android 首次安裝來源授權及必要的系統安裝確認仍須操作；系統替換套件時可能關閉 App，完成後可重新開啟。
相容 Android 9 以上及四種 ABI；實際設備驗收範圍請參照交付紀錄。
'''
    (READY/'release-notes.txt').write_text(notes, encoding='utf-8')
    print(json.dumps({'prepared':plan['tag'],'sequence':plan['code'],'packages':packages}, ensure_ascii=False))


def publish():
    plan = json.loads((READY/'plan.json').read_text())
    manifest = json.loads((READY/'blue-m-stable.json').read_text())
    path = 'repos/'+REPO
    bootstrap = not (ROOT.parent/'channels/blue-m-current.json').is_file()
    location = '/contents/channels/blue-m-stable.json' if bootstrap else '/contents/channels/blue-m-current.json'
    if bootstrap and not any(x['package']=='app.revanced.android.gms' for x in manifest['packages']):
        raise ValueError('The transition release must retain the original MicroG package')
    previous = api(path+location)
    prior_manifest = json.loads(base64.b64decode(previous['content']))
    if prior_manifest['sequence'] != plan['previous_sequence']:
        raise ValueError('Channel moved; rerun against the current release')
    if manifest['sequence'] <= prior_manifest['sequence']: raise ValueError('Channel rollback')
    tag = plan['tag']
    base = api(path+'/git/ref/heads/main')['object']['sha']
    def check_source(ref):
        if plan['source_commit']=='local-verified' or ref==plan['source_commit']: return
        for folder in ('bluem',):
            def subtree(revision):
                tree=api(path+'/git/trees/'+revision)['tree']
                return next(x['sha'] for x in tree if x['path']==folder)
            if subtree(ref)!=subtree(plan['source_commit']):
                raise ValueError('Release source or group policy changed. Rebuild the current branch.')
    check_source(base)
    assets = [READY/p['url'].rsplit('/',1)[-1] for p in manifest['packages']]
    for item, file in zip(manifest['packages'], assets):
        if build.digest(file) != item['sha256']: raise ValueError('Prepared APK changed')
    release = api(path+'/releases/tags/'+tag, missing=True)
    if release is None:
        gh('release','create',tag,'--repo',REPO,'--target',plan['source_commit'] if plan['source_commit'] != 'local-verified' else base,
           '--title','Blue M 自動恢復 '+str(plan['code']),'--notes-file',READY/'release-notes.txt',
           '--draft','--latest=false',*assets,READY/'blue-m-stable.json',READY/'blue-m-stable.json.sig')
        gh('release','edit',tag,'--repo',REPO,'--draft=false','--latest=false')
    # A retry never overwrites immutable release assets. Verify public bytes before pointing the channel at them.
    for item in manifest['packages']:
        downloaded = READY/('download-'+item['url'].rsplit('/',1)[-1])
        for attempt in range(4):
            try:
                with urllib.request.urlopen(urllib.request.Request(item['url'],headers={'User-Agent':'BlueM-publication-verifier'}), timeout=90) as response, downloaded.open('wb') as out:
                    shutil.copyfileobj(response,out,1024*1024)
                break
            except Exception:
                if attempt == 3: raise
                time.sleep(2 ** attempt)
        if build.digest(downloaded) != item['sha256'] or downloaded.stat().st_size != item['size']:
            raise ValueError('Public release APK differs from prepared artifact')
    # One cache key for all new clients. Preserve the raw signed bytes and legacy URLs.
    signature = (READY/'blue-m-stable.json.sig').read_bytes().strip()
    raw = (READY/'blue-m-stable.json').read_bytes()
    if not 0 < len(signature) <= 8192 or not 0 < len(raw) <= 131072:
        raise ValueError('Invalid signed release length')
    base64.b64decode(signature, validate=True)
    (READY/'blue-m-stable.json.bundle').write_bytes(signature + b'\n' + raw)
    files = files_for_release(bootstrap)
    # The envelope and both legacy files move in one non-forced commit.
    for attempt in range(4):
        current = api(path+'/git/ref/heads/main')['object']['sha']
        if api(path+location)['sha'] != previous['sha']:
            raise ValueError('Concurrent channel publication; preserve it')
        check_source(current)
        parent = api(path+'/git/commits/'+current)
        entries=[]
        for name in files:
            blob=api(path+'/git/blobs',{'content':base64.b64encode((READY/name).read_bytes()).decode(),'encoding':'base64'})
            entries.append({'path':'channels/'+name,'mode':'100644','type':'blob','sha':blob['sha']})
        tree=api(path+'/git/trees',{'base_tree':parent['tree']['sha'],'tree':entries})
        commit=api(path+'/git/commits',{'message':'Publish verified Blue M '+str(plan['code'])+' [skip ci]',
            'tree':tree['sha'],'parents':[current]})
        try:
            api(path+'/git/refs/heads/main',{'sha':commit['sha'],'force':False},method='PATCH')
            break
        except RuntimeError:
            if attempt == 3: raise
    for name in files:
        remote=api(path+'/contents/channels/'+name+'?ref='+commit['sha'])
        if base64.b64decode(remote['content']) != (READY/name).read_bytes(): raise ValueError('Channel readback mismatch')
    write(READY/'receipt.json',{'tag':tag,'commit':commit['sha'],'sequence':plan['code'],
        'public_apk_sha256_verified':True,'release_url':f'https://github.com/{REPO}/releases/tag/{tag}'})
    print('Published and verified https://github.com/'+REPO+'/releases/tag/'+tag)


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser=argparse.ArgumentParser()
    parser.add_argument('action',choices=['prepare','publish'])
    parser.add_argument('--local',action='store_true')
    args=parser.parse_args()
    if args.action=='prepare':prepare(args.local)
    else:publish()
