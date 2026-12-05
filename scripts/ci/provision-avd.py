#!/usr/bin/env python3
"""provision-avd.py — make an Android emulator, its system image and its AVD exist
on this machine. Idempotent: a machine that already has all three is left alone.

Why this exists
---------------
The AVD is produced by one job (`setup-avd`) and consumed by another (`e2e` /
`instrumented`), and runners do not share a filesystem. The cache is the intended
transport between them, and it is an optimisation, not a guarantee — a cache entry
can be evicted, and the entry that was written before the paths were fixed holds
nothing at all. A consumer that depends on the cache alone turns "the cache was
evicted" into "every shard is red", which is what run 39253664636 did: all four
Maestro shards died with "'emulator' binary not found in PATH" on a runner where
the producer had installed that exact binary ninety seconds earlier.

So: the cache makes the common case fast, and this script makes the uncommon
case work. Both the producer and the consumers run it, so the two sides cannot
disagree about what "provisioned" means.

What the script does, in order: it checks that the inputs are usable, it makes
the emulator, the system image and the AVD exist — creating only what is
missing — it proves the emulator lists the AVD, it applies the GPU policy the
caller asked for, it puts the tools on PATH for the steps that follow, and it
reports what the cache carries.

Usage
-----
    python3 scripts/ci/provision-avd.py

Environment
    AVD_NAME          — name of the AVD to create             (required)
    SYSTEM_IMAGE      — sdkmanager package id                 (required)
    DEVICE            — avdmanager hardware profile           (default: pixel_6)
    GPU_MODE          — 'host' to make the AVD render through the host GPU
                        (default: leave the profile's own GPU settings alone)
    SDK_ROOT          — Android SDK root
                        (default: $ANDROID_SDK_ROOT/$ANDROID_HOME)
    ANDROID_AVD_HOME  — directory holding the AVD             (default: $HOME/.android/avd)

Exit codes
    0 — the emulator, the system image and the AVD are present
    1 — provisioning failed (the message says which part)
    2 — the inputs are missing or unusable
"""

from __future__ import annotations

import os
import pathlib
import subprocess
import sys
from collections.abc import Callable, Mapping, Sequence

#: How a command is run: the command and its arguments in, the finished process
#: out. It is a seam, so the decision logic can be tested without an Android SDK.
Runner = Callable[..., 'subprocess.CompletedProcess[str]']

#: The avdmanager hardware profile used when the caller names none.
DEFAULT_DEVICE = 'pixel_6'

#: The packages sdkmanager installs before the system image.
BASE_PACKAGES = ('emulator', 'platform-tools')

#: The exit codes the script ends with.
EXIT_OK = 0
EXIT_FAILED = 1
EXIT_USAGE = 2

#: The answers given to a tool that asks a question it has no answer for.
LICENSE_ANSWER = 'y\n' * 64
AVD_ANSWER = 'no\n'


class ProvisionError(Exception):
    """A failure that carries the exit code the script ends with.

    The message is the one the caller sees on both streams; the code separates
    a usage error (2) from a provisioning failure (1).
    """

    def __init__(self, message: str, code: int = EXIT_FAILED) -> None:
        """Remember the message and the code.

        @param message what went wrong.
        @param code the exit code the script ends with.
        """
        super().__init__(message)
        self.message = message
        self.code = code


class Settings:
    """The inputs the script works from."""

    def __init__(
        self,
        avd_name: str,
        system_image: str,
        device: str,
        gpu_mode: str,
        sdk_root: pathlib.Path,
        avd_home: pathlib.Path,
    ) -> None:
        """Remember the inputs.

        @param avd_name the name of the AVD to create.
        @param system_image the sdkmanager package id of the system image.
        @param device the avdmanager hardware profile.
        @param gpu_mode 'host' to render through the host GPU, '' to leave the
            profile's own GPU settings alone.
        @param sdk_root the Android SDK root.
        @param avd_home the directory holding the AVD.
        """
        self.avd_name = avd_name
        self.system_image = system_image
        self.device = device
        self.gpu_mode = gpu_mode
        self.sdk_root = sdk_root
        self.avd_home = avd_home

    @property
    def emulator_bin(self) -> pathlib.Path:
        """The emulator binary inside the SDK root."""
        return self.sdk_root / 'emulator' / 'emulator'

    @property
    def image_dir(self) -> pathlib.Path:
        """The directory the system image unpacks into.

        `system-images;android-36;google_apis;x86_64` is the sdkmanager package
        id; it unpacks into the same path with slashes, directly under the SDK
        root.
        """
        return self.sdk_root.joinpath(*self.system_image.split(';'))

    @property
    def avd_dir(self) -> pathlib.Path:
        """The directory of the AVD itself."""
        return self.avd_home / f'{self.avd_name}.avd'

    @property
    def userdata(self) -> pathlib.Path:
        """The file that says the AVD exists."""
        return self.avd_dir / 'userdata.img'


def run(
    args: Sequence[str],
    cwd: pathlib.Path | None = None,
    env: Mapping[str, str] | None = None,
    stdin: str | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run a command and collect what it said.

    @param args the command and its arguments.
    @param cwd the directory to run it in.
    @param env the environment to run it with.
    @param stdin what to answer its questions with.
    @return the finished process.
    """
    return subprocess.run(
        list(args),
        cwd=str(cwd) if cwd else None,
        env=dict(env) if env is not None else None,
        input=stdin,
        capture_output=True,
        text=True,
        check=False,
    )


def resolve_settings(env: Mapping[str, str]) -> Settings:
    """The inputs the script works from, checked for usability.

    A missing input is a usage error (exit 2); an SDK root that does not exist
    is a provisioning failure (exit 1), because the caller named a directory
    and it is not there.

    @param env the environment to read the inputs from.
    @return the resolved inputs.
    @raise ProvisionError when an input is missing or unusable.
    """
    avd_name = (env.get('AVD_NAME') or '').strip()
    if not avd_name:
        raise ProvisionError('AVD_NAME is not set', EXIT_USAGE)

    system_image = (env.get('SYSTEM_IMAGE') or '').strip()
    if not system_image:
        raise ProvisionError('SYSTEM_IMAGE is not set', EXIT_USAGE)

    sdk_root_text = (
        (env.get('SDK_ROOT') or '').strip()
        or (env.get('ANDROID_SDK_ROOT') or '').strip()
        or (env.get('ANDROID_HOME') or '').strip()
    )
    if not sdk_root_text:
        raise ProvisionError(
            'SDK_ROOT is not set and neither ANDROID_SDK_ROOT nor ANDROID_HOME is',
            EXIT_USAGE,
        )
    sdk_root = pathlib.Path(sdk_root_text)
    if not sdk_root.is_dir():
        raise ProvisionError(f'no Android SDK at {sdk_root}', EXIT_FAILED)

    device = (env.get('DEVICE') or '').strip() or DEFAULT_DEVICE
    gpu_mode = (env.get('GPU_MODE') or '').strip()

    avd_home_text = (env.get('ANDROID_AVD_HOME') or '').strip()
    if not avd_home_text:
        home = (env.get('HOME') or '').strip() or os.path.expanduser('~')
        avd_home_text = os.path.join(home, '.android', 'avd')

    return Settings(
        avd_name=avd_name,
        system_image=system_image,
        device=device,
        gpu_mode=gpu_mode,
        sdk_root=sdk_root,
        avd_home=pathlib.Path(avd_home_text),
    )


def report_failure(error: ProvisionError) -> int:
    """Say what went wrong, on both streams, and give the exit code.

    The `::error::` line is what the GitHub Actions log annotates; the plain
    line is what a person reading the raw output sees. Both carry the same
    message.

    @param error the failure to report.
    @return the exit code the script ends with.
    """
    print(f'::error::provision-avd: {error.message}')
    print(f'provision-avd: {error.message}', file=sys.stderr)
    return error.code


def find_sdkmanager(sdk_root: pathlib.Path) -> pathlib.Path | None:
    """The sdkmanager under the SDK root, if there is one.

    The newest of the several that `cmdline-tools` leaves behind is the one
    that is used, so a runner with two versions does not provision itself with
    the older one.

    @param sdk_root the Android SDK root to search.
    @return the sdkmanager, or None when there is none.
    """
    cmdline_root = sdk_root / 'cmdline-tools'
    if not cmdline_root.is_dir():
        return None
    found = sorted(
        (path for path in cmdline_root.rglob('sdkmanager') if path.is_file()),
        key=lambda path: str(path),
    )
    return found[-1] if found else None


def set_ini_value(config: pathlib.Path, key: str, value: str) -> None:
    """Set one key in an ini file, or add it.

    The keys are *set*, not merely substituted: a profile without them gets
    them written, and a profile that cannot be read is a failure rather than
    a warning, because "the script reported success" and "the device renders
    through the host GPU" have to be the same fact.

    @param config the ini file to write.
    @param key the key to set.
    @param value the value to give it.
    """
    lines = config.read_text().splitlines()
    prefix = f'{key}='
    for index, line in enumerate(lines):
        if line.startswith(prefix):
            lines[index] = f'{prefix}{value}'
            break
    else:
        lines.append(f'{prefix}{value}')
    config.write_text('\n'.join(lines) + '\n')


def dir_size_bytes(path: pathlib.Path) -> int:
    """The apparent size of a directory tree, in bytes.

    A path that cannot be measured reports 0 — this is a report, not a gate,
    and it must not fail a job that has already provisioned everything it was
    asked for.

    @param path the tree to measure.
    @return the apparent size in bytes.
    """
    total = 0
    for root, _dirs, files in os.walk(path):
        for name in files:
            try:
                total += os.lstat(os.path.join(root, name)).st_size
            except OSError:
                continue
    return total


def append_lines(path: pathlib.Path, lines: Sequence[str]) -> None:
    """Add lines to a file at the end.

    @param path the file to add to.
    @param lines the lines to add.
    """
    with path.open('a', encoding='utf-8') as handle:
        for line in lines:
            handle.write(f'{line}\n')


def report_cache_payload(settings: Settings, env: Mapping[str, str]) -> None:
    """Report what the cache carries — and what it deliberately does not.

    The cache entry for this AVD carries the SDK payload and nothing else: the
    emulator and the system image, under the SDK root. The AVD is not part of
    it — it is created where it is used, on every runner, by this script.

    The entry that also carried the AVD measured ~2.15 GB, and nothing said so.
    The next person to put the AVD back would have found out from a slow run
    and not from the log. This report is the log: the payload paths, the size
    of each, the total, and the size of the AVD that is deliberately not in it.
    A diff between two runs shows a cache that grew.

    Both the producer and the consumers run this script, so both logs carry the
    same report and the two sides cannot disagree about what the cache holds.

    @param settings the inputs the script works from.
    @param env the environment, which may name a step summary to write to.
    """
    paths = (settings.sdk_root / 'system-images', settings.sdk_root / 'emulator')
    lines = ['cache payload — the paths _setup-avd.yml caches:']
    total = 0
    for path in paths:
        size = dir_size_bytes(path)
        lines.append(f'  {path} = {size} bytes')
        total += size
    lines.append(f'  total = {total} bytes')
    lines.append(
        f'  not cached: {settings.avd_dir} = {dir_size_bytes(settings.avd_dir)} bytes'
        ' (the AVD is created here, it never travels)'
    )

    for line in lines:
        print(f'provision-avd: {line}')

    summary = (env.get('GITHUB_STEP_SUMMARY') or '').strip()
    if summary:
        append_lines(
            pathlib.Path(summary),
            ['### Android SDK cache payload', '', '```', *lines, '```'],
        )


def provision(
    settings: Settings,
    env: Mapping[str, str],
    runner: Runner = run,
) -> None:
    """Make the emulator, the system image and the AVD exist.

    @param settings the inputs the script works from.
    @param env the environment the tools are run with.
    @param runner the command runner.
    @raise ProvisionError when a part could not be provisioned.
    """
    settings.avd_home.mkdir(parents=True, exist_ok=True)
    child_env = dict(env)
    child_env['ANDROID_AVD_HOME'] = str(settings.avd_home)

    if (
        settings.emulator_bin.is_file()
        and os.access(settings.emulator_bin, os.X_OK)
        and settings.image_dir.is_dir()
        and settings.userdata.is_file()
    ):
        print(
            f'provision-avd: emulator, system image and AVD {settings.avd_name}'
            ' are already present'
        )
    else:
        sdkmanager = find_sdkmanager(settings.sdk_root)
        if sdkmanager is None:
            raise ProvisionError(f'no sdkmanager under {settings.sdk_root}/cmdline-tools')
        cmdline = sdkmanager.parent

        # "emulator" and "platform-tools" are named explicitly. Relying on the
        # system image to pull the emulator in as a transitive dependency is a
        # requirement that depends on somebody else's side effect: it happened
        # to work, and the only place it showed up was a different job with no
        # emulator binary.
        runner([str(sdkmanager), '--licenses'], env=child_env, stdin=LICENSE_ANSWER)
        result = runner(
            [str(sdkmanager), *BASE_PACKAGES, settings.system_image],
            env=child_env,
        )
        if result.returncode != 0:
            raise ProvisionError(
                f'sdkmanager failed to install {settings.system_image}'
                f' (exit {result.returncode})'
            )

        if not settings.userdata.is_file():
            print(
                f'provision-avd: creating AVD {settings.avd_name}'
                f' (device {settings.device})'
            )
            avdmanager = cmdline / 'avdmanager'
            if not avdmanager.is_file():
                raise ProvisionError(f'no avdmanager in {cmdline}')
            result = runner(
                [
                    str(avdmanager),
                    'create',
                    'avd',
                    '--force',
                    '--name',
                    settings.avd_name,
                    '--package',
                    settings.system_image,
                    '--device',
                    settings.device,
                ],
                env=child_env,
                stdin=AVD_ANSWER,
            )
            if result.returncode != 0:
                raise ProvisionError(
                    f'avdmanager failed to create AVD {settings.avd_name}'
                    f' (exit {result.returncode})'
                )
        else:
            print(f'provision-avd: AVD {settings.avd_name} already exists')

    if not (settings.emulator_bin.is_file() and os.access(settings.emulator_bin, os.X_OK)):
        raise ProvisionError(f'no emulator binary at {settings.emulator_bin}')

    listed = runner([str(settings.emulator_bin), '-list-avds'], env=child_env)
    names = {line.strip() for line in listed.stdout.splitlines()}
    if settings.avd_name not in names:
        raise ProvisionError(f'emulator -list-avds does not list {settings.avd_name}')

    apply_gpu_mode(settings)

    # Put the tools on PATH for the steps that follow. The workflows also do
    # this, but a script that leaves the machine half-provisioned is how the
    # binary went missing in the first place.
    github_path = (env.get('GITHUB_PATH') or '').strip()
    if github_path:
        append_lines(
            pathlib.Path(github_path),
            [str(settings.sdk_root / 'emulator'), str(settings.sdk_root / 'platform-tools')],
        )


def apply_gpu_mode(settings: Settings) -> None:
    """Apply the GPU policy the caller asked for.

    The AVD has to render through the host GPU — but only when the caller asks
    for it.

    The GPU policy of this repository is split on purpose (ADR
    `2026-10-18-emulator-gpu-strategy-split`): the Maestro E2E surface launches
    with `-gpu off`, the instrumentation surface with `-gpu swiftshader_indirect`,
    and the two are not to be unified before the performance measurements land.
    The launch flag wins over the AVD's configuration, so a global rewrite of
    `config.ini` would not change those two surfaces — but it would change what
    the *file* says, and a file that says something the surfaces do not do is a
    trap for the next person.

    So the GPU line is opt-in: `GPU_MODE=host` asks for the host GPU, and only
    the capture device asks for it. The `pixel_2` profile it uses is written
    with the GPU off, and software rendering is a startup crash on this host —
    the render thread dies before the window opens.

    @param settings the inputs the script works from.
    @raise ProvisionError when the GPU mode is unknown, or when there is no
        profile to write it into.
    """
    if settings.gpu_mode == '':
        return
    if settings.gpu_mode != 'host':
        raise ProvisionError(
            f"unknown GPU_MODE '{settings.gpu_mode}'; expected 'host' or nothing"
        )

    config = settings.avd_dir / 'config.ini'
    if not config.is_file():
        raise ProvisionError(f'no AVD config at {config} to set the GPU mode on')
    set_ini_value(config, 'hw.gpu.enabled', 'yes')
    set_ini_value(config, 'hw.gpu.mode', 'host')
    print(f'provision-avd: AVD {settings.avd_name} renders through the host GPU')


def main(
    argv: Sequence[str] | None = None,
    env: Mapping[str, str] | None = None,
    runner: Runner = run,
) -> int:
    """Provision the emulator, the system image and the AVD.

    @param argv the arguments, without the program name; the script takes none.
    @param env the environment to read the inputs from.
    @param runner the command runner.
    @return the exit code: 0 when everything is present, 1 when provisioning
        failed, 2 when the inputs are missing or unusable.
    """
    environment = dict(os.environ if env is None else env)
    try:
        settings = resolve_settings(environment)
        provision(settings, environment, runner)
        report_cache_payload(settings, environment)
    except ProvisionError as error:
        return report_failure(error)

    print(
        f'provision-avd: emulator {settings.emulator_bin},'
        f' AVD {settings.avd_name} in {settings.avd_home}'
    )
    return EXIT_OK


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
