"""Offline tests: skipped, cancelled or absent gates are never passes."""
import sys
import contextlib
import io
import json
import tempfile
from unittest.mock import patch
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import pr_acceptance_report as r

CONFIG = r.load_config()


def check(name, conclusion="success", status="completed", steps=None):
    return {"name": name, "status": status, "conclusion": conclusion, "steps": steps or []}


def all_green(profile):
    return [check(g) for g in r.profile_gates(CONFIG, profile)]


class AcceptanceReportTest(unittest.TestCase):
    def test_all_required_gates_passed_is_acceptable(self):
        report = r.evaluate(all_green("integration"), r.profile_gates(CONFIG, "integration"), CONFIG, {})
        self.assertTrue(report["acceptable"])

    def test_skipped_cancelled_and_absent_gates_are_never_passes(self):
        gates = r.profile_gates(CONFIG, "integration")
        for conclusion in ("skipped", "cancelled"):
            checks = all_green("integration")
            checks[2] = check(gates[2], conclusion)
            with self.subTest(conclusion=conclusion):
                report = r.evaluate(checks, gates, CONFIG, {})
                self.assertFalse(report["acceptable"])
                self.assertEqual(r.NOT_EXECUTED, report["rows"][2]["state"])
        report = r.evaluate(all_green("integration")[:-1], gates, CONFIG, {})
        self.assertFalse(report["acceptable"])
        self.assertEqual(r.NOT_REPORTED, report["rows"][-1]["state"])

    def test_a_draft_is_never_acceptable_even_if_the_cheap_gates_pass(self):
        report = r.evaluate(all_green("foundation"), r.profile_gates(CONFIG, "foundation"), CONFIG, {}, draft=True)
        self.assertFalse(report["acceptable"])

    def test_skipped_matrix_job_without_shard_suffix_is_reported_as_not_executed(self):
        gates = ["add-review-device-test (0)", "add-review-device-test (1)"]
        report = r.evaluate([check("add-review-device-test", "skipped")], gates, CONFIG, {})
        self.assertEqual([r.NOT_EXECUTED, r.NOT_EXECUTED], [row["state"] for row in report["rows"]])
        self.assertFalse(report["acceptable"])

    def test_newest_run_of_a_name_wins_over_a_stale_draft_skip(self):
        stale = dict(check("build-once", "skipped"), id=10)
        fresh = dict(check("build-once", "success"), id=20)
        for order in ([stale, fresh], [fresh, stale]):
            with self.subTest(order=[c["id"] for c in order]):
                self.assertEqual(r.PASSED, r.evaluate(order, ["build-once"], CONFIG, {})["rows"][0]["state"])
        newer_failure = dict(check("build-once", "failure"), id=30)
        self.assertEqual(r.FAILED, r.evaluate([fresh, newer_failure], ["build-once"], CONFIG, {})["rows"][0]["state"])

    def test_actions_workflow_order_beats_late_draft_job_id(self):
        url = "https://github.com/gamesbyian/Chunks/actions/runs/"
        draft = dict(check("build", "skipped"), id=50, details_url=url + "100/job/50")
        ready = dict(check("build", "success"), id=40, details_url=url + "110/job/40")
        self.assertTrue(r.evaluate([draft, ready], ["build"], CONFIG, {})["acceptable"])

        for newer in (
            dict(check("build", "failure"), id=30, details_url=url + "120/job/30"),
            dict(check("build", None, "in_progress"), id=41, details_url=url + "110/job/41"),
        ):
            with self.subTest(newer=newer):
                self.assertFalse(r.evaluate([ready, draft, newer], ["build"], CONFIG, {})["acceptable"])

    def test_reusable_installed_check_names_preserve_exact_gate_identity(self):
        url = "https://github.com/gamesbyian/Chunks/actions/runs/"
        for gate, alias in (("two-server-combined", "combined / two-server-combined"),
                            ("remote-delete-data", "remove / remote-delete-data"),
                            ("installed-protocol-client", "protocol / installed-protocol-client"),
                            ("api29-downloads", "api29 / api29-downloads"),
                            ("installed-resume-death (29)", "resume / installed-resume-death (29)"),
                            ("installed-resume-death (35)", "resume / installed-resume-death (35)")):
            with self.subTest(gate=gate):
                old = dict(check(gate, "success"), id=10, details_url=url + "100/job/10")
                good = dict(check(alias, "success"), id=20, details_url=url + "110/job/20")
                bad = dict(check(alias, "failure"), id=21, details_url=url + "110/job/21")
                self.assertTrue(r.evaluate([good], [gate], CONFIG, {})["acceptable"])
                self.assertFalse(r.evaluate([old, bad], [gate], CONFIG, {})["acceptable"])
                self.assertFalse(r.evaluate([check("unrelated / " + gate)], [gate], CONFIG, {})["acceptable"])
                self.assertFalse(r.evaluate([check(alias, "skipped")], [gate], CONFIG, {})["acceptable"])

    def test_newer_unexpanded_caller_or_matrix_blocks_old_exact_child(self):
        url = "https://github.com/gamesbyian/Chunks/actions/runs/"
        for gate, alias, parent in (
            ("two-server-combined", "combined / two-server-combined", "combined"),
            ("remote-delete-data", "remove / remote-delete-data", "remove"),
            ("installed-protocol-client", "protocol / installed-protocol-client", "protocol"),
            ("api29-downloads", "api29 / api29-downloads", "api29"),
            ("installed-resume-death (29)", "resume / installed-resume-death (29)", "resume"),
            ("installed-resume-death (35)", "resume / installed-resume-death (35)", "resume"),
            ("add-review-device-test (0)", "add-review-device-test (0)", "add-review-device-test"),
        ):
            with self.subTest(gate=gate):
                old = dict(check(alias), id=50, details_url=url + "100/job/50")
                # Later workflow ID wins even if check IDs arrive out of order.
                for conclusion, status, expected in (
                    ("skipped", "completed", r.NOT_EXECUTED),
                    ("cancelled", "completed", r.NOT_EXECUTED),
                    ("failure", "completed", r.FAILED),
                    (None, "in_progress", r.PENDING),
                    ("success", "completed", r.NOT_REPORTED),
                ):
                    parent_check = dict(check(parent, conclusion, status), id=40,
                                        details_url=url + "110/job/40")
                    self.assertEqual(expected, r.evaluate([old, parent_check], [gate], CONFIG, {})["rows"][0]["state"])
                    self.assertFalse(r.evaluate([parent_check], [gate], CONFIG, {})["acceptable"])
                fresh = dict(check(alias), id=30, details_url=url + "120/job/30")
                self.assertTrue(r.evaluate([old, parent_check, fresh], [gate], CONFIG, {})["acceptable"])
                # Same-run later attempt with an unexpanded skipped caller.
                retry = dict(check(parent, "skipped"), id=31, details_url=url + "120/job/31")
                self.assertFalse(r.evaluate([fresh, retry], [gate], CONFIG, {})["acceptable"])

    def test_pending_is_not_a_pass(self):
        gates = r.profile_gates(CONFIG, "foundation")
        checks = [check(gates[0]), check(gates[1], None, "in_progress")]
        self.assertEqual(r.PENDING, r.evaluate(checks, gates, CONFIG, {})["rows"][1]["state"])

    def test_a_waiver_is_explicit_and_echoed(self):
        gates = r.profile_gates(CONFIG, "integration")
        checks = [c for c in all_green("integration") if c["name"] != "minified-smoke"]
        report = r.evaluate(checks, gates, CONFIG, {"minified-smoke": "docs-only change"})
        self.assertTrue(report["acceptable"])
        self.assertIn("waived", r.render(report, "abc", "integration").lower())
        self.assertIn("docs-only change", r.render(report, "abc", "integration"))

    def test_failure_is_labelled_environment_only_for_setup_steps(self):
        gates = ["build"]
        env = check("build", "failure", steps=[{"name": "Set up Java", "conclusion": "failure"}])
        test = check("build", "failure", steps=[{"name": "Run JVM tests", "conclusion": "failure"}])
        self.assertIn("environment/dependency", r.evaluate([env], gates, CONFIG, {})["rows"][0]["detail"])
        detail = r.evaluate([test], gates, CONFIG, {})["rows"][0]["detail"]
        self.assertIn("needs-diagnosis", detail)
        self.assertNotIn("environment/dependency", detail)

    def test_a_journey_step_that_merely_says_installed_is_never_environment(self):
        journey = check("installed-magnet-lifecycle", "failure", steps=[
            {"name": "Installed production local and rTorrent source journeys with real peer pieces",
             "conclusion": "failure"}])
        detail = r.evaluate([journey], ["installed-magnet-lifecycle"], CONFIG, {})["rows"][0]["detail"]
        self.assertIn("needs-diagnosis", detail)
        self.assertNotIn("environment/dependency", detail)
        emulator = check("x", "failure", steps=[{"name": "Run tests on emulator", "conclusion": "failure"}])
        self.assertIn("needs-diagnosis", r.evaluate([emulator], ["x"], CONFIG, {})["rows"][0]["detail"])

    def test_shared_downloads_journey_and_dependency_download_are_distinct(self):
        gate = "api29-downloads"
        for name, expected in (
            ("API 29 shared Downloads write, resume and seed", "needs-diagnosis"),
            ("Downloads permission readback", "needs-diagnosis"),
            ("Download Android SDK package", "environment/dependency"),
            ("Run actions/checkout@v4", "environment/dependency"),
        ):
            with self.subTest(name=name):
                failed = check(gate, "failure", steps=[{"name": name, "conclusion": "failure"}])
                report = r.evaluate([failed], [gate], CONFIG, {})
                self.assertEqual(r.FAILED, report["rows"][0]["state"])
                self.assertIn(expected, report["rows"][0]["detail"])
                self.assertFalse(report["acceptable"])

    def test_native_receipt_resolution_failure_still_blocks_acceptance(self):
        gate = "verify-complete-native-add"
        failed = check(gate, "failure", steps=[
            {"name": "Resolve newest attempt per shard, preserving every original receipt",
             "conclusion": "failure"}])
        report = r.evaluate([failed], [gate], CONFIG, {})
        self.assertEqual([gate], report["blockers"])
        self.assertEqual(r.FAILED, report["rows"][0]["state"])
        self.assertIn("shard receipt resolution", report["rows"][0]["detail"])
        self.assertFalse(report["acceptable"])

    def test_real_peer_profile_extends_integration(self):
        base = r.profile_gates(CONFIG, "integration")
        extended = r.profile_gates(CONFIG, "integration-real-peer")
        self.assertEqual(base + ["installed-magnet-lifecycle"], extended)

    def test_live_inventory_requires_full_sha_before_request(self):
        for ref in ("main", "abc123", "refs/pull/1/merge", "g" * 40):
            with self.subTest(ref=ref), patch.object(r, "_get") as get:
                with self.assertRaises(ValueError):
                    r.fetch_checks("gamesbyian/Chunks", ref)
                get.assert_not_called()

    def test_live_inventory_fetches_all_attempts_and_exact_source(self):
        sha = "a" * 40
        first = dict(check("build", "success"), head_sha=sha, id=1)
        second = dict(check("build", "failure"), head_sha=sha, id=2)
        with patch.object(r, "_get", side_effect=[
            {"total_count": 2, "check_runs": [first]},
            {"total_count": 2, "check_runs": [second]},
        ]) as get:
            checks = r.fetch_checks("gamesbyian/Chunks", sha)
        self.assertEqual([first, second], checks)
        self.assertEqual(2, get.call_count)
        self.assertIn("filter=all", get.call_args_list[0].args[0])
        self.assertIn("page=2", get.call_args_list[1].args[0])
        self.assertFalse(r.evaluate(checks, ["build"], CONFIG, {})["acceptable"])

    def test_live_inventory_rejects_incomplete_or_inconsistent_pages(self):
        sha = "a" * 40
        first = dict(check("build"), head_sha=sha, id=1)
        second = dict(check("check"), head_sha=sha, id=2)
        for pages in (
            [{"total_count": 2, "check_runs": [first]},
             {"total_count": 2, "check_runs": []}],
            [{"total_count": 2, "check_runs": [first]},
             {"total_count": 3, "check_runs": [second]}],
            [{"total_count": 2, "check_runs": [first, first]}],
            [{"total_count": 1, "check_runs": [first, second]}],
            [{"total_count": 1, "check_runs": [dict(first, head_sha="b" * 40)]}],
            [{"total_count": 1, "check_runs": [check("build")]}],
            [{"total_count": 1, "check_runs": [dict(first, id=None)]}],
        ):
            with self.subTest(pages=pages), patch.object(r, "_get", side_effect=pages):
                with self.assertRaises(ValueError):
                    r.fetch_checks("gamesbyian/Chunks", sha)

    def test_empty_inventory_is_not_a_pass(self):
        with patch.object(r, "_get", return_value={"total_count": 0, "check_runs": []}):
            checks = r.fetch_checks("gamesbyian/Chunks", "a" * 40)
        self.assertEqual([], checks)
        self.assertFalse(r.evaluate(checks, ["build"], CONFIG, {})["acceptable"])

    def superseded_native_fixture(self):
        sha = "a" * 40
        run = {"id": 20, "head_sha": sha, "path": ".github/workflows/native-add-instrumentation.yml",
               "event": "pull_request", "run_attempt": 1, "status": "completed", "conclusion": "cancelled"}
        common = {"head_sha": sha, "run_id": 20, "run_attempt": 1, "status": "completed"}
        build = dict(common, id=30, name="build-once", conclusion="cancelled", steps=[
            {"name": "Compile immutable installed debug app/test APK pair once", "conclusion": "skipped"}])
        matrix = dict(common, id=31, name="add-review-device-test", conclusion="cancelled", steps=[])
        verifier = dict(common, id=32, name="verify-complete-native-add", conclusion="failure", steps=[
            {"name": "Resolve newest attempt per shard, preserving every original receipt", "conclusion": "failure"}])
        return run, {"total_count": 3, "jobs": [build, matrix, verifier]}, {"total_count": 0, "artifacts": []}

    def test_disclosed_cancelled_duplicate_does_not_override_real_exact_success(self):
        run, inventory, artifacts = self.superseded_native_fixture()
        repo = "gamesbyian/Chunks"
        gate = "add-review-device-test (0)"
        exact = dict(check(gate), id=22, details_url=f"https://github.com/{repo}/actions/runs/19/job/22")
        duplicate = dict(check("add-review-device-test", "cancelled"), id=31,
                         details_url=f"https://github.com/{repo}/actions/runs/20/job/31")
        self.assertFalse(r.evaluate([exact, duplicate], [gate], CONFIG, {})["acceptable"])
        with patch.object(r, "_get", side_effect=[run, inventory, artifacts]):
            remaining = r.exclude_superseded_native_pr_run(repo, run["head_sha"], [exact, duplicate], 20)
        self.assertEqual([exact], remaining)
        self.assertTrue(r.evaluate(remaining, [gate], CONFIG, {})["acceptable"])
        self.assertFalse(r.evaluate(remaining, [gate, "build-once"], CONFIG, {})["acceptable"])

    def test_cannot_exclude_a_run_with_ambiguous_identity_or_observed_work(self):
        for condition in ("different SHA", "retry", "partial inventory",
                          "compiled or interrupted build", "executed shard", "artifact"):
            with self.subTest(condition=condition):
                run, inventory, artifacts = self.superseded_native_fixture()
                build, matrix, _ = inventory["jobs"]
                if condition == "different SHA":
                    run["head_sha"] = "b" * 40
                elif condition == "retry":
                    run["run_attempt"] = 2
                elif condition == "partial inventory":
                    inventory["total_count"] += 1
                elif condition == "compiled or interrupted build":
                    build["steps"][0]["conclusion"] = "cancelled"
                elif condition == "executed shard":
                    matrix["steps"] = [{"name": "Installed journey", "conclusion": "success"}]
                else:
                    artifacts = {"total_count": 1, "artifacts": [{"id": 123}]}
                with patch.object(r, "_get", side_effect=[run, inventory, artifacts]):
                    with self.assertRaises(ValueError):
                        r.exclude_superseded_native_pr_run("gamesbyian/Chunks", "a" * 40, [], 20)

    def test_cancelled_builder_without_steps_needs_positive_unallocated_runner_fields(self):
        repo = "gamesbyian/Chunks"
        for runner_id, runner_name, steps, unallocated in (
            (0, "", [], True),
            (123, "GitHub Actions 123", [], False),
            (None, "", [], False),
            (0, None, [], False),
            (False, "", [], False),
            (0, "", None, False),
            (0, "", [{"name": "Set up job", "conclusion": "success"}], False),
        ):
            with self.subTest(runner_id=runner_id, runner_name=runner_name, steps=steps):
                run, inventory, artifacts = self.superseded_native_fixture()
                inventory["jobs"][0].update(runner_id=runner_id, runner_name=runner_name, steps=steps)
                exact = dict(check("add-review-device-test (0)"), id=23,
                             details_url=f"https://github.com/{repo}/actions/runs/19/job/23")
                duplicate = dict(check("build-once", "cancelled"), id=30,
                                 details_url=f"https://github.com/{repo}/actions/runs/20/job/30")
                with patch.object(r, "_get", side_effect=[run, inventory, artifacts]):
                    if unallocated:
                        self.assertEqual([exact], r.exclude_superseded_native_pr_run(
                            repo, run["head_sha"], [exact, duplicate], 20))
                    else:
                        with self.assertRaisesRegex(ValueError, "before immutable APK|step inventory"):
                            r.exclude_superseded_native_pr_run(repo, run["head_sha"], [exact, duplicate], 20)

    def manual_native_fixture(self):
        repo = "gamesbyian/Chunks"
        sha = "a" * 40
        name = "combined / two-server-combined"
        run = {"id": 20, "head_sha": sha, "head_repository": {"full_name": repo},
               "path": r.NATIVE_WORKFLOW, "event": "workflow_dispatch", "run_attempt": 1,
               "status": "completed", "conclusion": "success"}
        job = dict(check(name), id=30, head_sha=sha, run_id=20, run_attempt=1, steps=[
            {"name": r.NATIVE_EXECUTION_STEPS[name], "conclusion": "success"}])
        return repo, sha, run, {"total_count": 1, "jobs": [job]}

    def test_manual_execution_attributes_one_exact_gate_over_a_later_skip(self):
        repo, sha, run, inventory = self.manual_native_fixture()
        skip = dict(check("combined", "skipped"), id=35, details_url=f"https://github.com/{repo}/actions/runs/21/job/35")
        with patch.object(r, "_get", side_effect=[run, inventory]):
            executed = r.fetch_verified_native_execution(repo, sha, 20)
        gates = ["two-server-combined", "remote-delete-data"]
        report = r.evaluate([skip], gates, CONFIG, {}, verified_native=executed)
        self.assertEqual([r.PASSED, r.NOT_REPORTED], [row["state"] for row in report["rows"]])
        self.assertIn("native run 20, attempt 1", report["rows"][0]["detail"])
        draft = r.evaluate([skip], gates[:1], CONFIG, {}, draft=True, verified_native=executed)
        self.assertFalse(draft["acceptable"])

    def test_manual_execution_cannot_hide_newer_active_or_failed_jobs(self):
        repo, sha, run, inventory = self.manual_native_fixture()
        skip = dict(check("combined", "skipped"), id=90, details_url=f"https://github.com/{repo}/actions/runs/23/job/90")
        with patch.object(r, "_get", side_effect=[run, inventory]):
            executed = r.fetch_verified_native_execution(repo, sha, 20)
        for status, conclusion in (("queued", None), ("completed", "failure"), ("completed", "cancelled")):
            with self.subTest(conclusion=conclusion):
                blocker = dict(check("combined / two-server-combined", conclusion, status),
                               id=45, details_url=f"https://github.com/{repo}/actions/runs/22/job/45")
                report = r.evaluate([skip, blocker], ["two-server-combined"], CONFIG, {}, verified_native=executed)
                self.assertFalse(report["acceptable"])

    def test_manual_execution_requires_exact_source_complete_inventory_and_executed_step(self):
        for fault in ("wrong sha", "other repo", "pr event", "failed run", "incomplete", "no step", "skipped"):
            with self.subTest(fault=fault):
                repo, sha, run, inventory = self.manual_native_fixture()
                job = inventory["jobs"][0]
                if fault == "wrong sha":
                    run["head_sha"] = "b" * 40
                elif fault == "other repo":
                    run["head_repository"]["full_name"] = "another/Chunks"
                elif fault == "pr event":
                    run["event"] = "pull_request"
                elif fault == "failed run":
                    run["conclusion"] = "failure"
                elif fault == "incomplete":
                    inventory["total_count"] += 1
                elif fault == "no step":
                    job["steps"] = []
                else:
                    job["conclusion"] = "skipped"
                with patch.object(r, "_get", side_effect=[run, inventory]), self.assertRaises(ValueError):
                    r.fetch_verified_native_execution(repo, sha, 20)

    def ready_native_execution_fixture(self):
        repo, sha, run, _ = self.manual_native_fixture()
        base_sha, merge_sha = "b" * 40, "c" * 40
        identity = {"number": 7, "head": {"sha": sha}, "base": {"ref": "main", "sha": base_sha}}
        run.update(event="pull_request", pull_requests=[identity])
        pull = dict(identity, state="open", draft=False, merge_commit_sha=merge_sha)
        merge = {"sha": merge_sha, "parents": [{"sha": base_sha}, {"sha": sha}], "tree": {"sha": "d" * 40}}
        names = ("build-once", "add-review-device-test (0)", "add-review-device-test (1)",
                 "verify-complete-native-add", "api29 / api29-downloads")
        jobs = [dict(check(name), id=30 + index, head_sha=sha, run_id=20, run_attempt=1,
                     steps=[{"name": r.NATIVE_EXECUTION_STEPS[name], "conclusion": "success"}])
                for index, name in enumerate(names)]
        return repo, sha, run, pull, merge, {"total_count": len(jobs), "jobs": jobs}

    def test_current_ready_native_execution_attributes_its_own_jobs_over_later_manual_skips(self):
        repo, sha, run, pull, merge, inventory = self.ready_native_execution_fixture()
        names = ["build-once", "add-review-device-test (0)", "add-review-device-test (1)",
                 "verify-complete-native-add", "api29-downloads"]
        skips = [dict(check(name, "skipped"), id=91 + index,
                      details_url=f"https://github.com/{repo}/actions/runs/23/job/{91 + index}")
                 for index, name in enumerate(("build-once", "add-review-device-test",
                                                "verify-complete-native-add", "api29"))]
        with patch.object(r, "_get", side_effect=[run, pull, merge, inventory]):
            executed = r.fetch_verified_native_execution(repo, sha, 20, pr_number=7)
        self.assertTrue(r.evaluate(skips, names, CONFIG, {}, verified_native=executed)["acceptable"])
        blocker = dict(check("add-review-device-test (1)", "failure"), id=80,
                       details_url=f"https://github.com/{repo}/actions/runs/22/job/80")
        self.assertFalse(r.evaluate([*skips, blocker], names, CONFIG, {}, verified_native=executed)["acceptable"])

    def test_ready_native_execution_requires_current_base_merge_and_both_executed_shards(self):
        for fault in ("draft", "stale base", "other PR", "wrong merge parents", "missing shard"):
            with self.subTest(fault=fault):
                repo, sha, run, pull, merge, inventory = self.ready_native_execution_fixture()
                if fault == "draft":
                    pull["draft"] = True
                elif fault == "stale base":
                    pull["base"] = {"ref": "main", "sha": "e" * 40}
                elif fault == "other PR":
                    run["pull_requests"] = [dict(run["pull_requests"][0], number=8)]
                elif fault == "wrong merge parents":
                    merge["parents"].reverse()
                elif fault == "missing shard":
                    inventory["jobs"][2]["conclusion"] = "skipped"
                with patch.object(r, "_get", side_effect=[run, pull, merge, inventory]), self.assertRaises(ValueError):
                    r.fetch_verified_native_execution(repo, sha, 20, pr_number=7)

    def ready_recovery_fixture(self):
        repo, sha = "gamesbyian/Chunks", "a" * 40
        pull = {"number": 7, "state": "open", "draft": False, "head": {"sha": sha}, "base": {"ref": "main"}}
        ready = {"id": 20, "event": "pull_request", "status": "completed", "head_sha": sha,
                 "conclusion": "success", "head_repository": {"full_name": repo}, "run_attempt": 2,
                 "path": ".github/workflows/android-check.yml", "pull_requests": [pull],
                 "run_started_at": "2026-12-09T04:03:16Z"}
        first = dict(ready, run_attempt=1, conclusion="cancelled")
        skipped = dict(ready, id=21, run_attempt=1, conclusion="skipped", updated_at="2026-12-09T04:02:27Z")
        cancelled_job = dict(check("build", "cancelled"), id=30, run_id=20,
                             run_attempt=1, head_sha=sha, runner_id=0)
        skipped_job = dict(check("build", "skipped"), id=31, run_id=21,
                           run_attempt=1, head_sha=sha, runner_id=None)
        proof = [pull, ready, first, skipped,
                 {"total_count": 1, "jobs": [cancelled_job]},
                 {"total_count": 1, "jobs": [skipped_job]}, {"total_count": 0, "artifacts": []}]
        finished = dict(check("build"), id=41, head_sha=sha,
                        details_url=f"https://github.com/{repo}/actions/runs/20/job/41")
        placeholder = dict(skipped_job, details_url=f"https://github.com/{repo}/actions/runs/21/job/31")
        return repo, sha, proof, finished, placeholder

    def test_ready_recovery_retains_executed_check_and_rejects_any_other_newer_red(self):
        repo, sha, proof, finished, placeholder = self.ready_recovery_fixture()
        gates = ["build"]
        self.assertFalse(r.evaluate([finished, placeholder], gates, CONFIG, {})["acceptable"])
        with patch.object(r, "_get", side_effect=proof):
            remaining = r.exclude_skipped_draft_run(repo, sha, [finished, placeholder], 7, 20, 21)
        self.assertEqual([finished], remaining)
        self.assertTrue(r.evaluate(remaining, gates, CONFIG, {})["acceptable"])
        for status, result in (("in_progress", None), ("completed", "failure"), ("completed", "cancelled")):
            with self.subTest(status=status, result=result):
                later = dict(check("build", result, status), id=45, head_sha=sha,
                             details_url=f"https://github.com/{repo}/actions/runs/22/job/45")
                with patch.object(r, "_get", side_effect=proof):
                    remaining = r.exclude_skipped_draft_run(repo, sha, [finished, placeholder, later], 7, 20, 21)
                self.assertFalse(r.evaluate(remaining, gates, CONFIG, {})["acceptable"])

    def test_ready_recovery_requires_later_exact_execution_and_no_placeholder_work(self):
        for index, values in (
            (0, {"draft": True}),
            (1, {"head_sha": "b" * 40}),
            (1, {"run_started_at": "2026-12-09T04:01:00Z"}),
            (2, {"conclusion": "failure"}),
            (3, {"path": ".github/workflows/minified-smoke.yml"}),
            (4, {"total_count": 2}),
            (6, {"total_count": 1}),
        ):
            with self.subTest(index=index, values=values):
                repo, sha, proof, finished, placeholder = self.ready_recovery_fixture()
                proof[index].update(values)
                with patch.object(r, "_get", side_effect=proof), self.assertRaises(ValueError):
                    r.exclude_skipped_draft_run(repo, sha, [finished, placeholder], 7, 20, 21)
        for kind in ("ran", "missing check", "red check"):
            with self.subTest(kind=kind):
                repo, sha, proof, finished, placeholder = self.ready_recovery_fixture()
                if kind == "ran":
                    proof[5]["jobs"][0].update(runner_id=15, steps=[{"name": "Build", "conclusion": "success"}])
                if kind == "red check":
                    placeholder.update(conclusion="failure")
                checks = [placeholder] if kind == "missing check" else [finished, placeholder]
                with patch.object(r, "_get", side_effect=proof), self.assertRaises(ValueError):
                    r.exclude_skipped_draft_run(repo, sha, checks, 7, 20, 21)

    def test_offline_fixture_is_explicitly_not_live_evidence(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory) / "checks.json"
            fixture.write_text(json.dumps({"check_runs": all_green("foundation")}))
            output = io.StringIO()
            with contextlib.redirect_stdout(output), patch.object(r, "_get") as get:
                code = r.main(["--fixture", str(fixture), "--sha", "a" * 40,
                               "--profile", "foundation"])
            self.assertEqual(0, code)
            get.assert_not_called()
            self.assertIn("OFFLINE FIXTURE: synthetic input, not live commit acceptance evidence.", output.getvalue())

    def test_waiver_verdict_never_claims_every_gate_executed(self):
        report = r.evaluate([], ["build"], CONFIG, {"build": "explicit scope waiver"})
        rendered = r.render(report, "a" * 40, "foundation")
        self.assertIn("ACCEPTABLE with explicit waivers", rendered)
        self.assertNotIn("every required gate executed", rendered)

    def test_unknown_profile_is_rejected(self):
        with self.assertRaises(ValueError):
            r.profile_gates(CONFIG, "nope")


if __name__ == "__main__":
    unittest.main()
