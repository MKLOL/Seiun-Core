"""Integration tests use local remotes only."""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / 'tools/update-consumers.py'


def git(path, *args):
    return subprocess.check_output(['git', '-C', str(path), '-c', 'protocol.file.allow=always',
                                    '-c', 'user.name=Test', '-c', 'user.email=test@example.invalid',
                                    '-c', 'commit.gpgsign=false', *args], text=True).strip()


class TestPins(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.core = self.root / 'local'
        self.remote = self.root / 'Sui-Study-Core.git'
        git(self.root, 'init', '-q', '-b', 'main', self.core)
        self.base = self.commit('baseline')
        git(self.root, 'clone', '-q', '--bare', self.core, self.remote)
        git(self.core, 'remote', 'add', 'origin', self.remote)
        self.app = self.consumer('reader')
        self.other = self.consumer('video')
        (self.core / 'tools').mkdir()
        self.script = self.core / 'tools' / SCRIPT.name
        self.script.write_bytes(SCRIPT.read_bytes())
        self.new = self.commit('tap')
    def consumer(self, name):
        app = self.root / name
        git(self.root, 'init', '-q', '-b', 'main', app)
        git(app, 'submodule', 'add', '-q', str(self.remote), 'core')
        git(app / 'core', 'switch', '-q', '--detach')
        git(app, 'commit', '-qm', 'add checkout')
        return app
    def commit(self, name):
        git(self.core, 'commit', '-qm', name, '--allow-empty')
        return git(self.core, 'rev-parse', 'HEAD')
    def update(self, *args):
        return subprocess.run([sys.executable, self.script, *args], cwd=self.core,
                              text=True, capture_output=True)
    def test_current_relative_remote_and_legacy_checkout(self):
        git(self.app, 'config', '-f', '.gitmodules', 'submodule.core.url', '../Seiun-Core.git')
        git(self.app, 'commit', '-qam', 'use renamed repository')
        git(self.core, 'push', '-q', 'origin', 'main')
        result = self.update(self.app, self.other)
        self.assertEqual(result.returncode, 0, result.stderr)
        for app in (self.app, self.other):
            self.assertEqual(git(app, 'rev-parse', ':core'), self.new)

    def test_check_does_not_fetch_into_module(self):
        git(self.core, 'push', '-q', 'origin', 'main')
        r = self.update('--check', self.app)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertNotEqual(subprocess.run(['git', '-C', self.app / 'core', 'cat-file', '-e', self.new],
                                           capture_output=True).returncode, 0)

    def test_verify_pins_offline_checks_every_consumer_without_advancing(self):
        git(self.core, 'push', '-q', 'origin', 'main')
        self.assertEqual(self.update(self.app).returncode, 0)
        git(self.app, 'commit', '-qm', 'pin current revision')
        git(self.core, 'remote', 'remove', 'origin')
        result = self.update('--verify-pins', self.app, self.other, self.root / 'missing')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(str(self.app), result.stdout)
        self.assertIn(str(self.other), result.stderr)
        self.assertIn('missing', result.stderr)
        self.assertIn(self.new[:12], result.stderr)
        self.assertEqual(git(self.other, 'rev-parse', ':core'), self.base)
        self.assertEqual(git(self.other / 'core', 'rev-parse', 'HEAD'), self.base)
        self.assertNotEqual(subprocess.run(['git', '-C', self.other / 'core', 'cat-file', '-e', self.new],
                                           capture_output=True).returncode, 0)
        self.assertEqual(self.update('--verify-pins', self.app).returncode, 0)

    def test_verify_pins_uses_selected_revision_and_preserves_unrelated_edits(self):
        git(self.core, 'remote', 'remove', 'origin')
        (self.app / 'keep').write_text('unchanged')
        git(self.app, 'add', 'keep')
        result = self.update('--verify-pins', '--revision', self.base, self.app, self.other)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(git(self.app, 'show', ':keep'), 'unchanged')

    def test_verify_pins_distinguishes_committed_staged_and_working_revisions(self):
        git(self.core, 'push', '-q', 'origin', 'main')
        self.assertEqual(self.update(self.app, self.other).returncode, 0)
        staged = self.update('--verify-pins', self.app)
        self.assertNotEqual(staged.returncode, 0)
        self.assertIn('committed gitlink', staged.stderr)
        git(self.app / 'core', 'checkout', '-q', '--detach', self.base)
        git(self.other, 'commit', '-qm', 'pin current revision')
        git(self.other / 'core', 'checkout', '-q', '--detach', self.base)
        index = self.update('--verify-pins', '--revision', self.base, self.app)
        self.assertNotEqual(index.returncode, 0)
        self.assertIn('index gitlink', index.stderr)
        checkout = self.update('--verify-pins', self.other)
        self.assertNotEqual(checkout.returncode, 0)
        self.assertIn('checkout HEAD', checkout.stderr)

    def test_verify_pins_reports_dirty_checkouts_even_when_git_hides_untracked_files(self):
        for app in (self.app, self.other):
            git(app / 'core', 'config', 'status.showUntrackedFiles', 'no')
            (app / 'core' / 'edit').write_text('local')
        git(self.other / 'core', 'add', 'edit')
        result = self.update('--verify-pins', '--revision', self.base, self.app, self.other)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count('dirty checkout'), 2)
        self.assertEqual(git(self.other / 'core', 'show', ':edit'), 'local')

    def test_verify_pins_never_publishes(self):
        for flag in ('--publish', '--check'):
            self.assertNotEqual(self.update('--verify-pins', flag, self.app).returncode, 0)
        self.assertEqual(git(self.remote, 'rev-parse', 'main'), self.base)

    def test_publish_does_not_promote_side_branch(self):
        git(self.core, 'switch', '-qc', 'draft')
        draft = self.commit('draft')
        self.assertNotEqual(self.update('--publish', '--revision', draft, self.app).returncode, 0)
        self.assertEqual(git(self.remote, 'rev-parse', 'main'), self.base)
    def test_local_only_ref(self):
        self.assertNotEqual(self.update(self.app).returncode, 0)
        self.assertEqual(git(self.app / 'core', 'rev-parse', 'HEAD'), self.base)
    def test_preflight_all_ancestors(self):
        git(self.core, 'push', '-q', 'origin', 'main')
        git(self.other / 'core', 'commit', '-qm', 'streak', '--allow-empty')
        sibling = git(self.other / 'core', 'rev-parse', 'HEAD')
        git(self.other, 'commit', '-qam', 'retain streak')
        self.assertNotEqual(self.update(self.app, self.other).returncode, 0)
        self.assertEqual(git(self.other / 'core', 'rev-parse', 'HEAD'), sibling)
        self.assertEqual(git(self.app / 'core', 'rev-parse', 'HEAD'), self.base)
    def test_missing_path_has_no_side_effects(self):
        git(self.core, 'push', '-q', 'origin', 'main')
        r = self.update(self.app, self.root / 'stale')
        self.assertNotEqual(r.returncode, 0)
        self.assertNotIn('Traceback',r.stderr)
        self.assertEqual(git(self.app / 'core', 'rev-parse', 'HEAD'), self.base)
    def test_success_preserves_unrelated_edits(self):
        (self.app / 'keep').write_text('untouched')
        git(self.app, 'add', 'keep')
        git(self.core, 'push', '-q', 'origin', 'main')
        result = self.update(self.app, self.other)
        self.assertEqual(result.returncode, 0, result.stderr)
        for app in (self.app, self.other):
            self.assertEqual(git(app, 'rev-parse', ':core'), self.new)
        self.assertEqual(git(self.app, 'show', ':keep'), 'untouched')
        self.assertNotEqual(self.update('--revision', self.base, self.app).returncode, 0)
        self.assertEqual(git(self.app, 'rev-parse', ':core'), self.new)
    def test_unstaged_pin_is_protected(self):
        git(self.core, 'push', '-q', 'origin', 'main')
        git(self.other / 'core', 'commit', '-qm', 'work', '--allow-empty')
        pin = git(self.other / 'core', 'rev-parse', 'HEAD')
        self.assertNotEqual(self.update(self.other).returncode, 0)
        self.assertEqual(git(self.other / 'core', 'rev-parse', 'HEAD'), pin)

if __name__ == '__main__':
    unittest.main()
