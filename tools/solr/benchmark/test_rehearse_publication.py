import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock

from assess_peak import interval
from rehearse_publication import CorePair, latency, transition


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
        return transition(self.pair, check, gate, lambda event, **details: 123)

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
        window = {"label": "refresh", "samples": samples, "start": 10, "count": 3, "rate": 3 / 60}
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
