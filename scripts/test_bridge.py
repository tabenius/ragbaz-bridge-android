"""Host-side secret transport refusal/redaction checks; no physical phone required."""
import json
import subprocess
import unittest
from unittest.mock import patch
import bridge


class SecretTransportTests(unittest.TestCase):
    def test_private_stdin_not_process_arguments(self):
        secret = 'synthetic-test-credential'
        request_id = '12345678-1234-1234-1234-123456789abc'
        invocations = []

        def run(command, **options):
            invocations.append((command, options))
            self.assertNotIn(secret, repr(command))
            if 'cat files/receipts/' in repr(command):
                return subprocess.CompletedProcess(command, 0, json.dumps({'ok': True, 'request_id': request_id}), '')
            return subprocess.CompletedProcess(command, 0, '', '')

        with patch.object(bridge.uuid, 'uuid4', return_value=request_id), patch.object(bridge.subprocess, 'run', side_effect=run):
            result = bridge.call('TEST-SERIAL', dict(op='service.put', url='falcon.ragbaz.cc', key=secret, type='falcon'))
        self.assertTrue(result['ok'])
        private_writes = [options['input'] for _, options in invocations if 'input' in options]
        self.assertEqual(len(private_writes), 1)
        self.assertEqual(json.loads(private_writes[0])['key'], secret)
        self.assertIn('request_file', repr(invocations))
        self.assertIn('rm -f files/requests/', repr(invocations[-1][0]))

    def test_private_request_is_cleaned_up_on_broadcast_failure(self):
        calls = []

        def run(command, **options):
            calls.append(command)
            if 'am broadcast' in repr(command):
                raise subprocess.CalledProcessError(1, command)
            return subprocess.CompletedProcess(command, 0, '', '')

        with patch.object(bridge.subprocess, 'run', side_effect=run):
            with self.assertRaises(subprocess.CalledProcessError):
                bridge.call('TEST-SERIAL', dict(op='service.put', url='falcon.ragbaz.cc', key='synthetic-test-key', type='falcon'))
        self.assertIn('rm -f files/requests/', repr(calls[-1]))


if __name__ == '__main__':
    unittest.main()
