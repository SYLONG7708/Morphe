import io
import json
import unittest
import urllib.request
from bluem_probe import GitHubAPIAuth, check_service_asset, service_repository


class MicroGOriginTest(unittest.TestCase):
    def setUp(self):
        self.repo = "MorpheApp/morphe-microg"
        self.data = {"id": 725874642, "owner": {"login": "MorpheApp", "id": 246280111},
                     "full_name": self.repo, "html_url": "https://github.com/" + self.repo}

    def fetch(self, url):
        self.assertEqual(url, "https://api.github.com/repositories/725874642")
        return json.dumps(self.data).encode()

    def test_rename_uses_repo_and_owner_identity(self):
        for repo in ("MorpheApp/MicroG-RE", self.repo, "MorpheApp/renamed-service"):
            self.data.update(full_name=repo, html_url="https://github.com/" + repo)
            self.assertEqual(service_repository(self.fetch), repo)

    def test_rejects_reused_slug_and_changed_owner(self):
        for changed in ({"id": 999}, {"owner": {"login": "MorpheApp", "id": 999}},
                        {"owner": {"id": 246280111, "login": "other"}},
                        {"full_name": "MorpheApp/../release"}, {"html_url": "https://example.org"}):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                service_repository(lambda url: json.dumps({**self.data, **changed}))

    def test_exact_asset_after_rename(self):
        asset = {"name": "microg-8.0.2.apk"}
        plan = {"microg_version": "8.0.2", "assets": {"microg": asset}}
        base = "https://github.com/" + self.repo + "/releases/download/"
        for tag in ("8.0.2", "v8.0.2"):
            asset["browser_download_url"] = base + tag + "/" + asset["name"]
            check_service_asset(self.repo, plan)
        for suffix in ("8.0.1/microg-8.0.2.apk", "8.0.2/microg-8.0.2-noicon.apk",
                       "8.0.2/microg-8.0.2.apk?download=1"):
            asset["browser_download_url"] = base + suffix
            with self.assertRaises(ValueError):
                check_service_asset(self.repo, plan)


class GitHubAPIAuthTest(unittest.TestCase):
    def setUp(self):
        self.handler = GitHubAPIAuth("test-token")

    def test_authenticates_exact_https_api_origin(self):
        for url in ("https://api.github.com/repos/MorpheApp/morphe-patches/releases/latest",
                    "https://api.github.com:443/repos/MorpheApp/MicroG-RE/releases/latest"):
            request = urllib.request.Request(url)
            self.handler.https_request(request)
            self.assertEqual(request.get_header("Authorization"), "Bearer test-token")
            self.assertNotIn("Authorization", request.headers)

    def test_other_origins_and_assets_do_not_receive_token(self):
        for url in ("https://github.com/MorpheApp/MicroG-RE/releases/download/v7.2.1/a.apk",
                    "https://raw.githubusercontent.com/MorpheApp/morphe-patches/main/patches-list.json",
                    "https://release-assets.githubusercontent.com/a.apk",
                    "https://api.github.com.example.com/repos/a",
                    "https://api.github.com:8443/repos/a",
                    "https://someone@api.github.com/repos/a",
                    "http://api.github.com/repos/a"):
            request = urllib.request.Request(url)
            self.handler.https_request(request)
            self.assertIsNone(request.get_header("Authorization"), url)

    def test_redirect_does_not_forward_authorization(self):
        original = urllib.request.Request("https://api.github.com/repos/a/releases/assets/1")
        self.handler.https_request(original)
        redirected = urllib.request.HTTPRedirectHandler().redirect_request(
            original, io.BytesIO(), 302, "Found", {},
            "https://release-assets.githubusercontent.com/a.apk",
        )
        self.handler.https_request(redirected)
        self.assertIsNone(redirected.get_header("Authorization"))

    def test_no_empty_bearer_header(self):
        request = urllib.request.Request("https://api.github.com/repos/a")
        GitHubAPIAuth("").https_request(request)
        self.assertIsNone(request.get_header("Authorization"))


if __name__ == "__main__":
    unittest.main()
