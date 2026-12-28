#!/usr/bin/env python3
"""Opt-in runtime checks. Adds synthetic metadata and cancels future schedules."""
import argparse
import concurrent.futures
import uuid
from bridge import call

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True)
args = parser.parse_args()


def rpc(op, **params):
    result = call(args.serial, dict(op=op, **params))
    assert result.get('ok') is not False, result
    return result


assert rpc('status')['classes'] == ['file', 'model', 'download']
with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
    assert all(r['ok'] for r in pool.map(lambda _: rpc('status'), range(3)))
for when in ['19:50', '50 19 * * *']:
    result = rpc('schedule.add', when=when, timezone='Europe/Stockholm',
                 command=dict(op='download', url='https://example.com/', filename='bridge-smoke.txt'))
    assert rpc('schedule.cancel', uuid=result['uuid'])['cancelled']
for command in [dict(op='shell', url='https://example.com/', filename='safe'),
                dict(op='download', url='http://example.com/', filename='safe'),
                dict(op='download', url='https://user@example.com/', filename='safe'),
                dict(op='download', url='https://example.com/', filename='safe', allow_metered='true'),
                dict(op='download', url='https://example.com/', filename='../unsafe')]:
    assert call(args.serial, dict(op='schedule.add', when='now', command=command))['ok'] is False
item = str(uuid.uuid4())
assert rpc('inventory.register', information=dict(uuid=item, filename='bridge-smoke.txt',
    **{'class': 'file'}, title='Bridge runtime smoke test', description='Synthetic metadata; no personal data'))['uuid'] == item
rpc('class.call', uuid=item, procedure='annotate', **{'class': 'test.metadata'}, data={'checked': True})
assert rpc('class.call', uuid=item, procedure='describe')['classes'][0]['class'] == 'test.metadata'
assert any(entry['uuid'] == item for entry in rpc('inventory.list')['information'])
assert call(args.serial, dict(op='class.call', uuid=item, procedure='annotate',
                              **{'class': 'download'}, data={'download_id': 123}))['ok'] is False
assert call(args.serial, dict(op='class.call', uuid=item, procedure='download.status'))['ok'] is False
assert call(args.serial, dict(op='inventory.register', information=dict(uuid=item, **{'class': 'file'})))['ok'] is False
event = rpc('event.receive', kind='external.smoke', payload={'uuid': item})
assert rpc('event.list', after=int(event['id']) - 1)['events'][0]['kind'] == 'external.smoke'
assert call(args.serial, dict(op='event.receive', kind='network.up', payload={}))['ok'] is False
print('PASS: concurrent receipts, wall-clock/cron cancellation, refusal checks, inventory, class procedures, durable events')
