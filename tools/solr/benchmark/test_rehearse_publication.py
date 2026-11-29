import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, call, patch

from assess_peak import interval
from rehearse_publication import CorePair, latency, rehearse, stop_replay, transition


class PublicationTest(unittest.TestCase):
    def run_trial(self, results, fail_check=None):
        self.pair = Mock()
        self.pair.mapping.return_value = "original"
        self.checked = []

        def check(phase):
            self.checked.append(phase)
            if phase == fail_check:
                raise ValueError("marker mismatch")

        gate = Mock(side_effect=[{"passed": value} for value in results])
        return transition(self.pair, check, gate, lambda event, **details: 123, lambda: False)

    def test_rejected_preflight_does_not_publish(self):
        with self.assertRaisesRegex(RuntimeError, "Preflight"):
            self.run_trial([False])
        self.pair.move.assert_not_called()
        self.pair.restore.assert_not_called()

    def test_validation_failure_restores_and_checks_original(self):
        with self.assertRaisesRegex(ValueError, "marker"):
            self.run_trial([True], fail_check="candidate")
        self.pair.move.assert_called_once_with("original", "candidate")
        self.pair.restore.assert_called_once()
        self.assertEqual(self.checked, ["original", "candidate", "original"])

    def test_candidate_latency_breach_restores_original(self):
        with self.assertRaisesRegex(RuntimeError, "Candidate peak"):
            self.run_trial([True, False])
        self.pair.restore.assert_called_once()
        self.assertEqual(self.checked[-1], "original")

    def test_rollback_latency_breach_fails_trial(self):
        with self.assertRaisesRegex(RuntimeError, "Rollback peak"):
            self.run_trial([True, True, False])
        self.pair.restore.assert_called_once()

    def test_restore_waits_for_pending_swap_and_is_repeatable(self):
        with TemporaryDirectory() as directory:
            pair = CorePair(Mock(solr_url="http://localhost:8983/solr", serving="live", candidate="next",
                                 original_dir="/data/live", candidate_dir="/data/next", runs_dir=Path(directory)))
            pair.pending.write_text(json.dumps({"id": "previous", "pair": pair.identity}))
            swapped = True
            actions = []

            def call(action, **params):
                nonlocal swapped
                actions.append(action)
                if action == "REQUESTSTATUS":
                    return {"STATUS": "completed"}
                if action == "SWAP":
                    swapped = not swapped
                    return {}
                paths = pair.original[::-1] if swapped else pair.original
                return {"status": {n: {"instanceDir": str(p)} for n, p in zip(pair.names, paths)}}

            pair.call = call
            pair.restore()
            pair.restore()
            self.assertFalse(swapped)
            self.assertEqual(actions[0], "REQUESTSTATUS")
            self.assertEqual(actions.count("SWAP"), 1)
            self.assertFalse(pair.pending.exists())

    def test_lost_acknowledgement_is_reconciled_before_rollback(self):
        with TemporaryDirectory() as directory:
            pair = CorePair(Mock(solr_url="http://localhost:8983/solr", serving="live", candidate="next",
                                 original_dir="/data/live", candidate_dir="/data/next", runs_dir=Path(directory)))
            swapped = False
            submitted = []

            def call(action, **params):
                nonlocal swapped
                if action == "SWAP":
                    swapped = not swapped
                    submitted.append(params["async"])
                    if len(submitted) == 1:
                        raise TimeoutError("lost reply")
                    return {}
                if action == "REQUESTSTATUS":
                    self.assertIn(params["requestid"], submitted)
                    return {"STATUS": "completed"}
                paths = pair.original[::-1] if swapped else pair.original
                return {"status": {n: {"instanceDir": str(p)} for n, p in zip(pair.names, paths)}}

            pair.call = call
            with self.assertRaises(TimeoutError):
                pair.move("original", "candidate")
            self.assertEqual(json.loads(pair.pending.read_text())["id"], submitted[0])
            pair.restore()
            self.assertFalse(swapped)
            self.assertEqual(len(set(submitted)), 2)
            self.assertFalse(pair.pending.exists())

    def test_gate_uses_supplied_rate_and_limits(self):
        args = Mock(requests_per_minute=3, p95_ms=20, p99_ms=30)
        samples = [{"ok": True, "latency_ms": n} for n in (1, 3, 15)]
        window = {"label": "refresh", "samples": samples, "start": 1000, "monotonic_start": 10, "count": 3, "rate": 3 / 60}
        with TemporaryDirectory() as directory:
            path = Path(directory) / "replay.jsonl"
            path.write_text(json.dumps(window) + "\n")
            self.assertTrue(latency(args, path, 10, 70)["passed"])
            self.assertFalse(latency(args, path, 10, 50)["passed"])
            args.p95_ms = 14
            self.assertFalse(latency(args, path, 10, 70)["passed"])
            args.requests_per_minute = 4
            with self.assertRaisesRegex(ValueError, "rate"):
                latency(args, path, 10, 70)

    def test_cancel_at_publication_boundary(self):
        pair = Mock()
        pair.mapping.return_value = "original"
        with self.assertRaises(InterruptedError):
            transition(pair, Mock(), lambda start: {"passed": True}, Mock(), lambda: True)
        pair.move.assert_not_called()
        pair.restore.assert_not_called()

    def test_gates_start_at_confirmed_mappings(self):
        pair = Mock()
        pair.mapping.return_value = "original"
        log = []
        pair.move.side_effect = lambda *args: log.append("swap")
        pair.restore.side_effect = lambda: log.append("restore")

        def record(event, **details):
            log.append(event)
            return len(log)

        gate = Mock(return_value={"passed": True})
        bounds = transition(pair, Mock(), gate, record, lambda: False)
        self.assertEqual(bounds, tuple(log.index(event) + 1 for event in
                                      ("publish", "candidate_confirmed", "rollback", "rollback_confirmed")))
        self.assertLess(log.index("swap"), log.index("candidate_confirmed"))
        self.assertLess(log.index("restore"), log.index("rollback_confirmed"))
        self.assertEqual(gate.call_args_list, [call(float("-inf")), call(bounds[1]), call(bounds[3])])

    def test_untracked_swap_requires_a_new_jvm_before_mapping(self):
        with TemporaryDirectory() as directory:
            pair = CorePair(Mock(solr_url="http://localhost:8983/solr", serving="live", candidate="next",
                                 original_dir="/data/live", candidate_dir="/data/next", runs_dir=Path(directory)))
            pair.write_pending({"id": "lost", "pair": pair.identity})
            pair.call = Mock(return_value={"STATUS": "notfound"})
            pair.jvm_start = Mock(side_effect=[10, 10, 20])
            pair.mapping = Mock(return_value="original")
            for _ in range(2):
                with self.assertRaisesRegex(RuntimeError, "Untracked SWAP"):
                    pair.restore()
                pair.mapping.assert_not_called()
                self.assertTrue(pair.pending.exists())
            pair.restore()
            pair.mapping.assert_called_once()
            self.assertFalse(pair.pending.exists())

    def test_failed_replace_preserves_existing_journal(self):
        with TemporaryDirectory() as directory:
            pair = CorePair(Mock(solr_url="http://localhost:8983/solr", serving="live", candidate="next",
                                 original_dir="/data/live", candidate_dir="/data/next", runs_dir=Path(directory)))
            pair.write_pending({"id": "first"})
            with patch("rehearse_publication.os.replace", side_effect=OSError("replace failed")):
                with self.assertRaisesRegex(OSError, "replace failed"):
                    pair.write_pending({"id": "second"})
            self.assertEqual(list(Path(directory).iterdir()), [pair.pending])
            self.assertEqual(json.loads(pair.pending.read_bytes()), {"id": "first"})

    def test_replay_reads_the_hashed_trace_even_if_input_changes(self):
        with TemporaryDirectory() as directory:
            trial = Path(directory)
            source = trial / "source.json"
            trace = b'[{"query":"first"}]'
            source.write_bytes(trace)
            args = Mock(trace=source, athena_url="http://localhost", requests_per_minute=60)
            pair = Mock()
            pair.mapping.return_value = "original"

            def start(cmd, **kwargs):
                source.write_bytes(b"[]")
                captured = Path(cmd[3])
                self.assertEqual(captured.parent, trial)
                self.assertEqual(captured.stat().st_mode & 0o077, 0)
                self.assertEqual(captured.read_bytes(), trace)
                return Mock(returncode=0)

            with patch("rehearse_publication.ServingChecks"), patch("rehearse_publication.subprocess.Popen",
                    side_effect=start), patch("rehearse_publication.transition", side_effect=InterruptedError):
                with self.assertRaises(InterruptedError):
                    rehearse(args, pair, trial, lambda: False)
            event = json.loads((trial / "events.jsonl").read_text().splitlines()[0])
            self.assertEqual(event["trace_sha256"], hashlib.sha256(trace).hexdigest())

    def test_stop_file_failure_reaps_child(self):
        process, stop = Mock(), Mock()
        stop.touch.side_effect = OSError("stop file unavailable")
        with self.assertRaisesRegex(OSError, "stop file unavailable"):
            stop_replay(process, stop)
        self.assertEqual(process.method_calls, [call.kill(), call.wait()])

    def test_nonfinite_window_start_rejected(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "replay.jsonl"
            for value in (float("nan"), float("inf"), float("-inf")):
                window = dict(label="refresh", samples=[{}], count=1, rate=1, start=value)
                path.write_text(json.dumps(window) + "\n")
                with self.assertRaisesRegex(ValueError, "finite"):
                    interval(path, 0, 10, 60)

    def test_live_reader_waits_for_complete_window(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "replay.jsonl"
            partial = '{"label":"refresh"'
            path.write_text(partial)
            self.assertEqual(interval(path, 0, float("inf"), 120, live=True), [])
            with self.assertRaises(json.JSONDecodeError):
                interval(path, 0, float("inf"), 120)
            path.write_text("bad complete row\n")
            with self.assertRaises(json.JSONDecodeError):
                interval(path, 0, float("inf"), 120, live=True)


if __name__ == "__main__":
    unittest.main()
