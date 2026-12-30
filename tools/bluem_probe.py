#!/usr/bin/env python3
"""Use scoped GitHub authentication for the Blue M release metadata probe."""
import json
import os
from pathlib import Path
import re
import sys
import urllib.parse
import urllib.request


MICROG_ID = 725874642
MORPHE_OWNER_ID = 246280111


def service_repository(fetch):
    """Resolve renames by project identity without trusting a reused slug."""
    data = json.loads(fetch(f"https://api.github.com/repositories/{MICROG_ID}"))
    owner = data.get("owner") or {}
    repo = data.get("full_name", "")
    if (data.get("id") != MICROG_ID or owner.get("id") != MORPHE_OWNER_ID
            or owner.get("login") != "MorpheApp"
            or not re.fullmatch(r"MorpheApp/[A-Za-z0-9][A-Za-z0-9._-]*", repo)
            or data.get("html_url") != "https://github.com/" + repo):
        raise ValueError("Unexpected MicroG repository or owner")
    return repo


def check_service_asset(repo, plan):
    """Check the exact stable universal APK URL before any build job starts."""
    version = plan["microg_version"]
    if not re.fullmatch(r"[0-9]+(?:[.][0-9]+){1,3}", version):
        raise ValueError("Unexpected MicroG version")
    name = f"microg-{version}.apk"
    asset = plan["assets"]["microg"]
    urls = {f"https://github.com/{repo}/releases/download/{p}{version}/{name}"
            for p in ("", "v")}
    if asset.get("name") != name or asset.get("browser_download_url") not in urls:
        raise ValueError("Unexpected official MicroG asset")


class GitHubAPIAuth(urllib.request.BaseHandler):
    def __init__(self, token):
        self.token = token

    def https_request(self, request):
        url = urllib.parse.urlsplit(request.full_url)
        if (url.scheme == "https" and url.hostname == "api.github.com"
                and url.port in (None, 443) and url.username is None
                and url.password is None and self.token):
            # RedirectHandler copies ordinary headers. This header must remain
            # on the original API request, never follow an asset/CDN redirect.
            request.add_unredirected_header("Authorization", "Bearer " + self.token)
        return request


def main():
    token = os.environ.get("GH_TOKEN", "")
    if os.environ.get("GITHUB_ACTIONS") == "true" and not token:
        raise RuntimeError("The metadata probe requires its read-only GitHub token")
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "bluem"))
    import cloud
    # The wrapper changes only CI networking. The APK build fingerprint and
    # existing signed channel remain unchanged when upstream versions match.
    urllib.request.install_opener(urllib.request.build_opener(GitHubAPIAuth(token)))
    cloud.MICROG_REPO = service_repository(cloud.fetch)
    plan = cloud.probe(force=os.environ.get("BLUEM_VERIFY_BUILD") == "true")
    check_service_asset(cloud.MICROG_REPO, plan)


if __name__ == "__main__":
    main()
