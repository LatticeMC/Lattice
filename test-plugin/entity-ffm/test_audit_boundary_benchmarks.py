"""In-memory regression checks for the boundary runner's execution evidence."""

import copy
import json
import unittest
from pathlib import Path
from unittest.mock import patch

import audit_boundary_benchmarks as audit


class ExecutionEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.root = Path("mock-ffm-run").resolve()
        self.prefix = "remaining-ffm-02"
        self.matrix = audit.expected_matrix(self.prefix)
        self.logs = {name: {"sha256": "a" * 64} for name in self.matrix}
        self.first = next(iter(self.matrix))
        self.data = {
            "completion.json": {name: 0 for name in self.matrix},
            "run-result.json": {"success": True, "failure": None, "completedChildren": 28},
            "inputs.json": {
                "prefix": self.prefix,
                "expectedProcesses": 28,
                "expectedFormalWindows": 4464,
                "minimumCpuNs": 100_000_000,
                "maximumWallNs": 5_000_000_000,
                "artifacts": [{"path": "library.jar", "sha256": "b" * 64}],
                "libraries": ["library.jar"],
            },
        }
        for name in self.matrix:
            self.data[name + ".result.json"] = {
                "name": name, "exitCode": 0, "launchError": None, "logSha256": "a" * 64,
            }

    def verify(self, data, completion="completion.json"):
        raw = {
            name: value if isinstance(value, bytes) else json.dumps(value).encode()
            for name, value in data.items()
        }

        def read(path):
            if path.parent != self.root or path.name not in raw:
                raise FileNotFoundError(path)
            return raw[path.name]

        evidence = {}
        with patch.object(Path, "read_bytes", read):
            audit.verify_execution(self.root, self.root / completion, self.matrix,
                                   self.logs, self.prefix, evidence)
        return evidence

    def test_complete_evidence_records_all_fingerprints(self):
        self.assertEqual(31, len(self.verify(self.data)))

    def test_reject_incomplete_or_inconsistent_evidence(self):
        child = self.first + ".result.json"
        cases = {
            "final-failure": lambda d: d["run-result.json"].update(success=False),
            "missing-failure-field": lambda d: d["run-result.json"].pop("failure"),
            "nonzero-child": lambda d: d[child].update(exitCode=1),
            "boolean-child-exit": lambda d: d[child].update(exitCode=False),
            "wrong-log-hash": lambda d: d[child].update(logSha256="c" * 64),
            "missing-launch-error": lambda d: d[child].pop("launchError"),
            "launch-error": lambda d: d[child].update(launchError="start failed"),
            "wrong-child-name": lambda d: d[child].update(name="other"),
            "wrong-child-count": lambda d: d["run-result.json"].update(completedChildren=27),
            "boolean-child-count": lambda d: d["run-result.json"].update(completedChildren=True),
            "wrong-prefix": lambda d: d["inputs.json"].update(prefix="other"),
            "missing-artifacts": lambda d: d["inputs.json"].pop("artifacts"),
            "invalid-artifact-hash": lambda d: d["inputs.json"]["artifacts"][0].update(sha256="bad"),
            "unbound-library": lambda d: d["inputs.json"].update(libraries=["other.jar"]),
            "duplicate-artifact": lambda d: d["inputs.json"]["artifacts"].append(
                {"path": "LIBRARY.JAR", "sha256": "b" * 64}),
            "nonzero-completion": lambda d: d["completion.json"].update({self.first: 1}),
            "boolean-completion": lambda d: d["completion.json"].update({self.first: False}),
            "missing-completion-child": lambda d: d["completion.json"].pop(self.first),
            "duplicate-json-key": lambda d: d.update({
                "run-result.json": (
                    b'{"success":true,"success":true,"failure":null,"completedChildren":28}'),
            }),
        }
        for label, mutate in cases.items():
            with self.subTest(label=label):
                data = copy.deepcopy(self.data)
                mutate(data)
                with self.assertRaises(ValueError):
                    self.verify(data)

    def test_observed_exits_cannot_impersonate_final_completion(self):
        self.data["observed-exits.json"] = self.data["completion.json"]
        with self.assertRaises(ValueError):
            self.verify(self.data, "observed-exits.json")

    def test_missing_child_evidence_is_rejected(self):
        del self.data[self.first + ".result.json"]
        with self.assertRaises(FileNotFoundError):
            self.verify(self.data)


if __name__ == "__main__":
    unittest.main()
