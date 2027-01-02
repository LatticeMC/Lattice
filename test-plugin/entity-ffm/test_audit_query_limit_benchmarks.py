import hashlib
import json
import unittest
from pathlib import Path
from unittest.mock import patch

import audit_query_limit_benchmarks as audit


class QueryLimitEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.root = Path('query-limit-fixture')
        self.inputs = {
            'plan': [dict(zip(('group', 'widths', 'limits'), case)) for case in audit.PLAN],
            'expectedProcesses': 8,
            'expectedFormalWindows': 1242,
            'harnessSha256': 'a' * 64,
        }
        args = audit.read_plan(self.inputs)
        self.log = b'not a benchmark log'
        self.results = []
        for index, (group, widths, limits, reverse) in enumerate(args):
            stem = f"{group}-{widths.replace(',', '_')}-{reverse}"
            self.results.append({
                'arguments': [group, widths, limits, reverse], 'log': f'{stem}.log',
                'startedUtc': f'2026-12-25T00:00:{2 * index:02d}.0000000Z',
                'finishedUtc': f'2026-12-25T00:00:{2 * index + 1:02d}.0000000Z',
                'exitCode': 0, 'launchError': None, 'logSha256': hashlib.sha256(self.log).hexdigest(),
            })

    def verify(self):
        files = {entry['log'].removesuffix('.log') + '.result.json': entry for entry in self.results}
        files['completion.json'] = {'success': True, 'failure': None, 'results': self.results}
        files['inputs.json'] = self.inputs
        with patch.object(Path, 'read_text', lambda path, **_: json.dumps(files[path.name])), \
                patch.object(Path, 'read_bytes', return_value=self.log):
            audit.audit(self.root, 'b' * 64, 'c' * 64)

    def test_reject_changed_matrix_even_when_child_count_is_correct(self):
        self.inputs['plan'][0]['widths'] = '33'
        with self.assertRaisesRegex(ValueError, 'unexpected matrix plan'):
            self.verify()

    def test_reject_missing_child(self):
        self.results.pop()
        with self.assertRaisesRegex(ValueError, 'incomplete batch'):
            self.verify()

    def test_reject_bad_receipt_time(self):
        self.results[0]['startedUtc'] = 'not UTC'
        with self.assertRaisesRegex(ValueError, 'invalid receipt time'):
            self.verify()

    def test_reject_mutated_log_before_parsing(self):
        self.log += b' more'
        with self.assertRaisesRegex(ValueError, 'log hash'):
            self.verify()

    def test_reject_non_benchmark_log_even_with_matching_hash(self):
        with self.assertRaisesRegex(ValueError, 'run identity'):
            self.verify()


if __name__ == '__main__':
    unittest.main()
