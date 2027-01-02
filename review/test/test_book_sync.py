"""Desktop identity and immutable import tests with a local, in-memory Book Sync."""
import copy
import json
import subprocess
import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

import desktop
from book_sync import PREFIX, check_additions, digest, load_snapshot, publish
from importer.pack import encode, pack


class Store:
    def __init__(self):
        self.files = {}
        self.receipts = {}

    def get(self, key):
        return self.files.get(key)

    def put(self, key, data):
        self.files[key] = data
        self.receipts[key] = 'sha256:' + digest(data)

    def listing(self, prefix):
        return {k: v for k, v in self.receipts.items() if k.startswith(prefix)}

    def snapshot(self):
        return load_snapshot(self.get(PREFIX+'manifest'), lambda h: self.get(PREFIX+'data/'+h))


class IncrementalTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.published = self.root / 'published'
        self.server = Store()
        self.source = dict(v=1, decks=[dict(id='d', name='Test', options=dict(rollover=4),
                                          studyDay='2027-01-02', newToday=2, reviewToday=5)],
                           cards=[dict(id='1', noteId='1', deckId='d', modelId='test', word='初',
                                       history=[dict(time=1770000000000, rating=3)], state=2,
                                       interval=2, due=1770172800000, suspended=False, position=0,
                                       reps=1, lapses=0, fields={'Expression':'初'}, css='')])
        self.media = {'one.bin': b'first'}
        self.weights = json.loads(subprocess.check_output([
            'node', '--input-type=module', '-e',
            'import {FSRS7_DEFAULT_WEIGHTS as w} from "ts-fsrs/models/fsrs-7";'
            'console.log(JSON.stringify([...w]))'
        ], cwd=Path(__file__).resolve().parents[1]))
        self.weights[0] *= 1.01

    def build(self, out, baseline=None, fitted=True):
        def put(name, value):
            (self.root / name).write_bytes(encode(value))
        for name, data in self.media.items():
            (self.root / name).write_bytes(data)
        put('media.json', {n: dict(sha256=digest(data)) for n, data in self.media.items()})
        put('references.json', list(self.media))
        put('optimized.json', {n: dict(original=digest(data),sha256=digest(data),converted=False,
                                      mime='application/octet-stream') for n,data in self.media.items()})
        put('snapshot.anki2', {'synthetic': True})
        put('collection.json', self.source)
        put('report.json', dict(missing=0, emptyKeys=0, sha256={n: digest((self.root / n).read_bytes())
            for n in ['collection.json','snapshot.anki2','media.json']}))
        put('weights.json', {'d': self.weights} if fitted else {})
        pack(self.root, self.root, self.root, out, baseline)

    def add(self):
        self.source['decks'][0].update(studyDay='2027-01-03', newToday=0, reviewToday=0)
        self.source['cards'].append(dict(self.source['cards'][0], id='2', noteId='2', word='次'))
        self.media['extra.bin'] = b'second'
        self.weights[0] *= 1.1

    def test_new_day_and_refit_keep_original_schedule_and_media(self):
        self.build(self.published)
        publish(self.server, self.published, False)
        old = self.server.snapshot()
        self.add()
        out = self.root / 'next'
        self.build(out, self.published)
        publish(self.server, out, True, extend=True)
        self.assertEqual(self.server.snapshot(), old)
        publish(self.server, out, False, extend=True)
        latest = self.server.snapshot()
        self.assertEqual(latest['cards'][0], old['cards'][0])
        self.assertEqual(latest['cards'][1]['memory'], old['cards'][0]['memory'])
        self.assertEqual(latest['decks'][0]['options'], old['decks'][0]['options'])
        self.assertEqual(latest['decks'][0]['reviewToday'], 0)
        self.assertEqual(latest['media']['one.bin'], old['media']['one.bin'])
        self.assertEqual(len(latest['cards']), 2)

    def test_extension_clears_expired_burial_and_backfills_pinned_due_day(self):
        due = int(datetime(2027, 1, 5, 4).timestamp() * 1000)
        self.source['cards'][0].update(ankiQueue=-2, ankiDue=40, buried='2027-01-02', due=due)
        self.build(self.published)
        publish(self.server, self.published, False)
        old = self.server.snapshot()
        self.add()
        for card in self.source['cards']:
            card.update(ankiQueue=2, buried=None, dueDay='2027-01-05')
        out = self.root / 'next'
        self.build(out, self.published)
        publish(self.server, out, False, extend=True)
        latest = self.server.snapshot()
        self.assertEqual(latest['cards'][0], dict(old['cards'][0], ankiQueue=2, buried=None, dueDay='2027-01-05'))
        for change in (dict(due=due+1), dict(ankiDue=41), dict(dueDay='2027-01-06'), dict(ankiQueue=1),
                       dict(suspended=True), dict(buried='2027-01-03', ankiQueue=-2), dict(back='changed')):
            edited = copy.deepcopy(latest)
            edited['cards'][0].update(change)
            with self.assertRaisesRegex(ValueError, 'Existing cards changed'):
                check_additions(old, edited)
        for change in (dict(dueDay='2027-01-06'), dict(dueDay=None), {}):
            edited = copy.deepcopy(latest)
            edited['cards'].append(dict(edited['cards'][0], id='3'))
            del edited['cards'][0]['dueDay']
            edited['cards'][0].update(change)
            with self.assertRaisesRegex(ValueError, 'Existing cards changed'):
                check_additions(latest, edited)

    def test_burial_expiry_and_due_day_follow_native_queue(self):
        self.build(self.published)
        publish(self.server, self.published, False)
        old = self.server.snapshot()
        for state, anki_due, restored in ((0, 7, 0), (1, 7, 3), (2, 7, 2), (3, 7, 3), (3, 1770172800, 1)):
            old['cards'][0].update(state=state, ankiQueue=-3, ankiDue=anki_due, buried='2027-01-02',
                                   due=int(datetime(2027, 1, 5, 4).timestamp() * 1000))
            latest = copy.deepcopy(old)
            latest['cards'].append(dict(latest['cards'][0], id='2'))
            latest['cards'][0].update(ankiQueue=restored, buried=None)
            with self.assertRaisesRegex(ValueError, 'Existing cards changed'):
                check_additions(old, latest)
            latest['decks'][0].update(studyDay='2027-01-03', newToday=0, reviewToday=0)
            check_additions(old, latest)
            latest['cards'][0]['dueDay'] = '2027-01-05'
            if restored in (2, 3):
                check_additions(old, latest)
            else:
                with self.assertRaisesRegex(ValueError, 'Existing cards changed'):
                    check_additions(old, latest)

    def test_extend_backfills_only_missing_queue_preferences_and_expires_day_limits(self):
        self.source['decks'][0].update(newLimitToday=0, reviewLimitToday=10)
        self.build(self.published)
        publish(self.server, self.published, False)
        previous = self.server.snapshot()
        self.add()
        deck = self.source['decks'][0]
        del deck['newLimitToday'], deck['reviewLimitToday']
        deck['options'].update(newMix=2, learnAheadSecs=0)
        out = self.root / 'next'
        self.build(out, self.published)
        publish(self.server, out, False, extend=True)
        latest = self.server.snapshot()
        self.assertEqual(latest['decks'][0]['options'],
                         dict(previous['decks'][0]['options'], newMix=2, learnAheadSecs=0))
        edited = copy.deepcopy(latest)
        edited['decks'][0]['options']['newMix'] = 1
        edited['cards'].append(dict(edited['cards'][0], id='3'))
        with self.assertRaises(ValueError):
            check_additions(latest, edited)

    def test_rebuild_baseline_after_cleaning_private_files(self):
        from book_sync import restore_baseline
        self.build(self.published)
        publish(self.server, self.published, False)
        original = dict(self.server.files)
        recovered = self.root / 'baseline'
        restore_baseline(self.server, recovered)
        self.assertEqual(original, self.server.files)
        with self.assertRaises(FileExistsError):
            restore_baseline(self.server, recovered)
        self.add()
        self.build(self.root / 'next', recovered)
        publish(self.server, self.root / 'next', False, extend=True)
        self.assertEqual(len(self.server.snapshot()['cards']), 2)

    def test_in_place_pack_pins_default_model(self):
        self.build(self.published, fitted=False)
        publish(self.server, self.published, False)
        self.add()
        self.build(self.published)
        publish(self.server, self.published, False, extend=True)
        self.assertNotIn('weights', self.server.snapshot()['decks'][0]['options'])

    def test_changes_to_preexisting_data_are_rejected(self):
        self.build(self.published)
        publish(self.server, self.published, False)
        old = self.server.snapshot()
        for change in (
            lambda d: d['cards'][0].update(due=12),
            lambda d: d['cards'][0].update(word='別'),
            lambda d: d['cards'][0].update(suspended=True),
            lambda d: d['media'].update({'one.bin': ['image/png', []]}),
            lambda d: d['decks'][0].update(studyDay='2027-01-01'),
            lambda d: d['decks'][0].update(studyDay='2027-01-03', newToday=1, reviewToday=0),
            lambda d: d['decks'][0].update(newToday=0),
            lambda d: d['decks'][0]['options'].update(retention=.95),
            lambda d: d.update(defaultDeck='other')
        ):
            latest = copy.deepcopy(old)
            latest['cards'].append(dict(latest['cards'][0], id='2'))
            change(latest)
            with self.assertRaises(ValueError):
                check_additions(old, latest)


class ReviewEventTests(unittest.TestCase):
    def test_study_access_contract(self):
        cases = Path(__file__).resolve().parents[2] / 'fixtures/study/bridge.json'
        for case in json.loads(cases.read_text()):
            args = (case['op'], case['key'], case['value'])
            with self.subTest(case=case['name']):
                if case['limit'] is None:
                    with self.assertRaises(ValueError):
                        desktop.review_limit(*args)
                else:
                    self.assertEqual(desktop.review_limit(*args), case['limit'])

    def test_invalid_event_does_not_reach_transport(self):
        from unittest.mock import Mock
        session = Mock(account='fixture')
        key = PREFIX+'events/ee02920b-0a98-4ce5-bd0d-9d338ee0c961'
        with self.assertRaises(ValueError):
            desktop.rpc(session,dict(op='put',account=session.account,key=key,value='{"v":1,"rating":3}'))
        session.connect.assert_not_called()

    def test_oversized_import_stops_before_any_writes(self):
        from book_sync import DATA_LIMIT, MANIFEST_LIMIT
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root/'data').mkdir()
            name = 'a' * 64
            (root/'files.json').write_text(json.dumps([name]))
            (root/'known').write_bytes(b'[]')
            for index,chunk,reason in [(MANIFEST_LIMIT+1,1,'index'), (2,DATA_LIMIT+1,'chunk')]:
                (root/'manifest').write_bytes(b' ' * index)
                (root/'data'/name).write_bytes(b'x' * chunk)
                client = Store()
                with self.assertRaisesRegex(ValueError,reason):
                    publish(client,root,False)
                self.assertEqual(client.files,{})

    def test_immutable_event_replay_and_mutable_setting(self):
        from urllib.error import HTTPError
        from book_sync import Client
        client = Client.__new__(Client)
        client.token = 'fixture'
        key = PREFIX+'events/'+'a'*36
        for status in (409,412):
            with patch('urllib.request.build_opener') as opener:
                opener.return_value.open.side_effect = HTTPError('fixture',status,'Conflict',None,None)
                with patch.object(client, 'get', return_value=b'first'):
                    client.put(key,b'first')
                    with self.assertRaises(HTTPError):
                        client.put(key,b'second')
                for call in opener.return_value.open.call_args_list:
                    self.assertEqual(call.args[0].get_header('If-none-match'),'*')
                with self.assertRaises(HTTPError):
                    client.put(PREFIX+'duplicates',b'true')
                self.assertIsNone(opener.return_value.open.call_args.args[0].get_header('If-none-match'))


class OfflineTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.cache = Path(temp.name) / 'Study' / 'account'
        self.token = Path(temp.name) / 'credential'
        self.token.write_text('test-only-credential')
        self.client = Store()
        self.client.token = self.token.read_text()
        self.client.account = 'a'*64
        mock = patch.object(desktop, 'Client', return_value=self.client)
        self.connect = mock.start()
        self.addCleanup(mock.stop)
        self.open()
        self.connect.reset_mock()

    def open(self):
        return desktop.DesktopSession(self.token, self.cache)

    def test_cached_start_does_not_require_network_and_checks_before_writing(self):
        self.assertEqual(self.cache.stat().st_mode & 0o777, 0o600)
        self.assertNotIn(self.client.token, self.cache.read_text())
        self.connect.side_effect = OSError('offline')
        session = self.open()
        self.assertEqual(desktop.rpc(session, {'op':'identity'}), self.client.account)
        self.connect.assert_not_called()
        write = dict(op='put', account=self.client.account, key=PREFIX+'duplicates', value='true')
        with self.assertRaises(OSError):
            desktop.rpc(session, write)
        self.assertFalse(self.client.files)
        self.connect.side_effect = None
        self.assertTrue(desktop.rpc(session, write))
        self.assertEqual(self.client.get(PREFIX+'duplicates'), b'true')

    def test_different_token_and_forged_identity_cannot_reuse_cache(self):
        self.connect.side_effect = OSError('offline')
        self.token.write_text('a-different-credential')
        with self.assertRaises(OSError):
            self.open()
        self.token.write_text(self.client.token)
        self.cache.write_text('b'*64 + ' ' + self.cache.read_text().split()[1])
        with self.assertRaises(OSError):
            self.open()

    def test_stale_tab_and_switched_account_cannot_upload(self):
        session = self.open()
        write = dict(op='put', key=PREFIX+'duplicates', value='true')
        with self.assertRaises(ValueError):
            desktop.rpc(session, dict(write, account='b'*64))
        self.connect.assert_not_called()
        self.client.account = 'c'*64
        with self.assertRaises(ValueError):
            desktop.rpc(session, dict(write, account=session.account))
        self.assertFalse(self.client.files)


if __name__=='__main__':
    unittest.main()
