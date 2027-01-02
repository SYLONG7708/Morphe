import copy
import unittest
import subprocess
from unittest.mock import Mock
from cloud_recovery import decision, failure_output, request_retry


class CloudRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.repo = "SYLONG7708/Morphe"
        self.run = {"id": 123, "repository": {"full_name": self.repo},
                    "head_repository": {"full_name": self.repo}, "head_branch": "main",
                    "path": ".github/workflows/upstream-sync.yml", "event": "schedule",
                    "status": "completed", "conclusion": "failure", "head_sha": "a" * 40,
                    "run_attempt": 1}

    def choose(self, logs="HTTP 503", sha="a" * 40):
        return decision(self.run, self.repo, sha, logs)

    def test_sync_release_and_two_apk_updates_are_recovered(self):
        for path in (".github/workflows/upstream-sync.yml", ".github/workflows/release.yml",
                     ".github/workflows/blue-m-stable.yml"):
            self.run["path"] = path
            self.assertEqual("retry", self.choose()["action"])

    def test_two_apk_verification_failure_is_not_retried(self):
        self.run["path"] = ".github/workflows/blue-m-stable.yml"
        self.assertEqual("retain", self.choose(
            "HTTP 503\nValueError: Official asset digest/size mismatch")["action"])

    def test_release_gradle_test_task_blocked_by_maven_rate_limit(self):
        self.run["path"] = ".github/workflows/release.yml"
        logs = (
            "> Task :app:testDebugUnitTest FAILED\n"
            "> Could not resolve all files for configuration ':app:debugUnitTestRuntimeClasspath'.\n"
            "   > Could not download nativeruntime-dist-compat-1.0.20.jar\n"
            "      > Received status code 429 from server: Too Many Requests\n"
        )
        self.assertEqual("retry", self.choose(logs)["action"])
        self.assertEqual("retain", self.choose(logs + "2 tests completed, 1 failed")["action"])

    def test_release_curl_504_failure_triggers_cloud_recovery(self):
        self.run["id"] = 42465154565
        self.run["path"] = ".github/workflows/release.yml"
        logs = (
            "release\tResolve upstream releases\t2026-11-08T08:59:04Z ##[group]Run set -euo pipefail\n"
            "release\tResolve upstream releases\t2026-11-08T08:59:04Z ##[endgroup]\n"
            "release\tResolve upstream releases\t2026-11-08T08:59:22Z curl: (22) The requested URL returned error: 504\n"
            "release\tResolve upstream releases\t2026-11-08T08:59:22Z Warning: Problem : HTTP error. Will retry in 1 seconds. 3 retries left.\n"
            "release\tResolve upstream releases\t2026-11-08T08:59:29Z curl: (22) The requested URL returned error: 504\n"
            "release\tResolve upstream releases\t2026-11-08T08:59:29Z ##[error]Process completed with exit code 22.\n"
        )
        self.assertEqual("retry", self.choose(failure_output(logs))["action"])
        self.run["run_attempt"] = 3
        self.assertEqual("retain", self.choose(failure_output(logs))["action"])

    def test_curl_credentials_and_verification_errors_keep_the_release(self):
        for error in ("curl: (22) The requested URL returned error: 401",
                      "curl: (22) The requested URL returned error: 403",
                      "signature verification failed", "hash mismatch", "2 tests failed"):
            with self.subTest(error=error):
                logs = "curl: (22) The requested URL returned error: 504\n" + error
                self.assertEqual("retain", self.choose(logs)["action"])

    def test_maximum_three_total_attempts(self):
        for attempt in (1, 2, 3, 4):
            self.run["run_attempt"] = attempt
            self.assertEqual("retry" if attempt < 3 else "retain", self.choose()["action"])

    def test_merge_code_signature_and_test_failures_are_not_retried(self):
        for error in ("Upstream merge needs a code change", "Compilation error", "hash mismatch",
                      "signature verification failed", "2 tests failed", "e: file:///Home.kt: Unresolved reference",
                      "Reviewed resolution result hash mismatch", "Bad credentials"):
            self.assertEqual("retain", self.choose("HTTP 503\n" + error)["action"], error)

    def test_newer_main_is_not_replaced_with_obsolete_code(self):
        self.assertEqual("retain", self.choose(sha="b" * 40)["action"])

    def test_fork_pr_other_branch_and_unknown_workflow_are_rejected(self):
        original = copy.deepcopy(self.run)
        for key, value in (("head_repository", {"full_name": "external/fork"}), ("event", "pull_request"),
                           ("head_branch", "feature"), ("path", ".github/workflows/untrusted.yml")):
            self.run = copy.deepcopy(original)
            self.run[key] = value
            self.assertEqual("retain", self.choose()["action"])

    def test_success_cancelled_and_running_do_not_trigger_recovery(self):
        for conclusion in ("success", "cancelled", "skipped"):
            self.run["conclusion"] = conclusion
            self.assertEqual("retain", self.choose()["action"])
        self.run.update(conclusion="failure", status="in_progress")
        self.assertEqual("retain", self.choose()["action"])

    def test_runner_timeout_and_missing_startup_logs_can_retry(self):
        for conclusion in ("timed_out", "startup_failure"):
            self.run["conclusion"] = conclusion
            self.assertEqual("retry", self.choose(logs="")["action"])

    def test_whole_job_log_does_not_misclassify_successful_regression_examples(self):
        logs = ("##[group]Run python -m unittest\n##[endgroup]\n"
                "CONFLICT (content)\n2 tests failed\nAll tests OK\n"
                "##[group]Run gradlew assemble\n##[endgroup]\nHTTP 503\n"
                "##[error]Process completed with exit code 1.\n"
                "##[group]Run cleanup\n##[endgroup]\n")
        self.assertEqual("retry", self.choose(failure_output(logs))["action"])

    def test_final_command_real_compile_failure_is_retained(self):
        logs = ("##[group]Run gradlew assemble\nHTTP 503\nCompilation error\n"
                "##[error]Process completed with exit code 1.\n")
        self.assertEqual("retain", self.choose(failure_output(logs))["action"])

    def test_package_derivation_and_unknown_errors_are_not_blindly_retried(self):
        for message in ("ValueError: Old GmsCore vendor remains in rebuilt classes.dex",
                        "HTTP 503\nValueError: Unreviewed package identities remain",
                        "unexpected unknown tool failure", ""):
            self.assertEqual("retain", self.choose(message)["action"])

    def test_ambiguous_retry_response_reads_back_without_duplicate_post(self):
        for fresh, expected in (({"run_attempt": 2, "status": "queued"}, "retry_requested"),
                                ({"run_attempt": 1, "status": "completed"}, "retry_uncertain")):
            call = Mock(side_effect=[subprocess.CalledProcessError(1, ["gh"]), fresh])
            self.assertEqual(expected, request_retry(self.repo, 123, 1, call)["action"])
            self.assertEqual(2, call.call_count)
            self.assertEqual({"post": True}, call.call_args_list[0].kwargs)
            self.assertEqual({}, call.call_args_list[1].kwargs)
