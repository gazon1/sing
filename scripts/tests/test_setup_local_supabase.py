"""Tests for `scripts/setup-local-supabase.py` — the stack comes up, or it does not.

The script brings a local Supabase stack up: it clones the stack repository,
generates the .env with the JWT keys the stack needs, fetches the database init
files, starts docker compose, applies this repository's migrations and prints
the anon key.

The tests here use a fake command runner and scratch directories: no clone, no
docker, no network. What they hold:

  - the .env carries every key the stack reads, and the anon key is a JWT the
    stack can verify — the header, the payload and the signature;
  - the steps that can fail fail the script: a failed clone, a failed compose
    and a failed migration each end the run with exit code 1;
  - the migrations are applied in order, and the .env is not regenerated when
    it is already there.
"""

import base64
import hashlib
import hmac
import importlib.util
import pathlib
import subprocess
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'setup-local-supabase.py'

_spec = importlib.util.spec_from_file_location('setup_local_supabase', SCRIPT)
assert _spec is not None and _spec.loader is not None
setup_local_supabase = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(setup_local_supabase)


class FakeRunner:
    """A command runner that answers from a script and records the calls."""

    def __init__(self, returncodes=None):
        """Remember the answers.

        @param returncodes the exit codes, one per call; the last one repeats.
        """
        self.returncodes = list(returncodes or [])
        self.calls = []
        self.stdins = []

    def __call__(self, args, cwd=None, stdin=None):
        """Answer one command.

        @param args the command and its arguments.
        @param cwd the directory it would run in.
        @param stdin the text it would read on stdin.
        @return the finished process.
        """
        self.calls.append(list(args))
        self.stdins.append(stdin)
        if args[:2] == ['git', 'clone']:
            # A real clone leaves the directory there.
            pathlib.Path(args[-1]).mkdir(parents=True, exist_ok=True)
        index = min(len(self.calls) - 1, len(self.returncodes) - 1)
        code = self.returncodes[index] if self.returncodes else 0
        return subprocess.CompletedProcess(args, code, stdout='', stderr='')

    def commands(self):
        """The commands that were run.

        @return the first word of every command.
        """
        return [call[0] for call in self.calls]


def make_stack(root: pathlib.Path, with_env: bool = True) -> pathlib.Path:
    """A stack directory that looks like a cloned stack.

    @param root where to put it.
    @param with_env whether the .env is already there.
    @return the stack directory.
    """
    stack = root / 'supabase-repo-sing'
    (stack / 'volumes' / 'db').mkdir(parents=True)
    (stack / 'volumes' / 'db' / 'roles.sql').write_text('-- roles\n', encoding='utf-8')
    (stack / 'entrypoint.sh').write_text('#!/usr/bin/env bash\n', encoding='utf-8')
    if with_env:
        (stack / '.env').write_text(
            'POSTGRES_PASSWORD=p\nANON_KEY=header.payload.signature\n', encoding='utf-8'
        )
    return stack


class EnvTest(unittest.TestCase):
    """The .env the stack needs."""

    def test_env_carries_every_key_the_stack_reads(self):
        """The keys are all there."""
        lines = setup_local_supabase.env_lines()
        names = {line.split('=', 1)[0] for line in lines}
        for name in (
            'POSTGRES_PASSWORD',
            'POSTGRES_DB',
            'JWT_SECRET',
            'ANON_KEY',
            'SERVICE_ROLE_KEY',
            'SUPABASE_PUBLIC_URL',
            'DASHBOARD_PASSWORD',
            'MINIO_ROOT_PASSWORD',
            'SECRET_KEY_BASE',
            'VAULT_ENC_KEY',
            'KONG_HTTP_PORT',
            'POOLER_MAX_CLIENT_CONN',
            'PGRST_DB_SCHEMAS',
        ):
            self.assertIn(name, names)

    def test_env_lines_have_no_duplicates(self):
        """No key is written twice — the later one would silently win."""
        names = [line.split('=', 1)[0] for line in setup_local_supabase.env_lines()]
        self.assertEqual(len(names), len(set(names)))

    def test_anon_key_is_a_verifiable_jwt(self):
        """The anon key is the header, the payload and the signature."""
        secret = 'a' * 64
        token = setup_local_supabase.make_jwt(secret, 'anon')
        header, payload, signature = token.split('.')
        self.assertEqual(
            setup_local_supabase.b64url(b'{"alg": "HS256", "typ": "JWT"}'),
            header,
        )
        decoded = base64.urlsafe_b64decode(payload + '=' * (-len(payload) % 4))
        self.assertIn('"role": "anon"', decoded.decode())
        self.assertIn('"iss": "supabase"', decoded.decode())
        expected = setup_local_supabase.b64url(
            hmac.new(
                secret.encode(), f'{header}.{payload}'.encode(), hashlib.sha256
            ).digest()
        )
        self.assertEqual(expected, signature)

    def test_service_role_key_carries_the_service_role(self):
        """The two keys differ in the role they claim."""
        secret = 'b' * 64
        self.assertNotEqual(
            setup_local_supabase.make_jwt(secret, 'anon'),
            setup_local_supabase.make_jwt(secret, 'service_role'),
        )

    def test_read_value_finds_the_value(self):
        """A value is read back out of the file."""
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / '.env'
            setup_local_supabase.write_env(path, ['A=1', 'B=2'])
            self.assertEqual('2', setup_local_supabase.read_value(path, 'B'))

    def test_read_value_of_a_missing_key_is_empty(self):
        """A key that is not there is not a crash."""
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / '.env'
            setup_local_supabase.write_env(path, ['A=1'])
            self.assertEqual('', setup_local_supabase.read_value(path, 'Z'))


class MainTest(unittest.TestCase):
    """The steps of the bootstrap, in order."""

    def setUp(self):
        """A scratch directory for the stack and the migrations."""
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def make_migrations(self):
        """A checkout with two migrations.

        @return the checkout root.
        """
        migrations = self.root / 'checkout' / 'infra' / 'supabase' / 'migrations'
        migrations.mkdir(parents=True, exist_ok=True)
        (migrations / '001_first.sql').write_text('select 1;\n', encoding='utf-8')
        (migrations / '002_second.sql').write_text('select 2;\n', encoding='utf-8')
        return self.root / 'checkout'

    def test_a_missing_stack_is_cloned(self):
        """The clone runs when the directory is not there."""
        stack = self.root / 'clone-me'
        runner = FakeRunner()
        code = setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        self.assertEqual(0, code)
        self.assertEqual('git', runner.commands()[0])

    def test_a_failed_clone_ends_the_run(self):
        """A failed clone is a failed bootstrap."""
        runner = FakeRunner(returncodes=[1])
        code = setup_local_supabase.main(
            [],
            runner=runner,
            root=self.make_migrations(),
            stack_dir=self.root / 'clone-me',
        )
        self.assertEqual(1, code)
        self.assertEqual(['git'], runner.commands())

    def test_the_stack_comes_up_and_the_key_is_printed(self):
        """The happy path: compose runs, the migrations are applied, the key is printed."""
        stack = make_stack(self.root, with_env=False)
        runner = FakeRunner()
        code = setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        self.assertEqual(0, code)
        self.assertTrue((stack / '.env').is_file())
        self.assertIn('docker', runner.commands())
        self.assertIn(
            'ANON_KEY', (stack / '.env').read_text(encoding='utf-8')
        )

    def test_the_migrations_are_applied_in_order(self):
        """The migrations run in the order the files are named."""
        stack = make_stack(self.root)
        runner = FakeRunner()
        setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        applied = [stdin for call, stdin in zip(runner.calls, runner.stdins) if stdin]
        self.assertEqual(['select 1;\n', 'select 2;\n'], applied)

    def test_a_failed_migration_ends_the_run(self):
        """A failed migration is a failed bootstrap."""
        stack = make_stack(self.root)
        runner = FakeRunner(returncodes=[0, 0, 1])
        code = setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        self.assertEqual(1, code)

    def test_a_failed_compose_ends_the_run(self):
        """A stack that did not come up is not a stack."""
        stack = make_stack(self.root)
        runner = FakeRunner(returncodes=[0, 1])
        code = setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        self.assertEqual(1, code)

    def test_an_existing_env_is_kept(self):
        """The .env is not regenerated when the stack already has one."""
        stack = make_stack(self.root, with_env=True)
        runner = FakeRunner()
        setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        self.assertIn('ANON_KEY=header.payload.signature', (stack / '.env').read_text(encoding='utf-8'))

    def test_an_env_without_an_anon_key_ends_the_run(self):
        """A stack with no anon key cannot be printed for the caller."""
        stack = make_stack(self.root, with_env=False)
        runner = FakeRunner()
        setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        (stack / '.env').write_text('POSTGRES_PASSWORD=p\n', encoding='utf-8')
        runner = FakeRunner()
        code = setup_local_supabase.main(
            [], runner=runner, root=self.make_migrations(), stack_dir=stack
        )
        self.assertEqual(1, code)


if __name__ == '__main__':
    unittest.main()
