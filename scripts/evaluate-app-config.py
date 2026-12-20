#!/usr/bin/env python3
"""evaluate-app-config.py — the Pkl evaluation of the application configuration.

Why this script exists
-----------------------
The Pkl modules of the application configuration are evaluated at BUILD time,
and the evaluation is the one place where the build touches the outside world.
Everything the ADR `2026-12-16-the-pkl-app-config-boundary` says about that
touch lives here, in one place, because a policy that lives in two places is a
policy that drifts.

The policy, in full
-------------------
* The process that evaluates the configuration starts with an environment
  that holds the APPROVED variables and nothing else. A variable that happens
  to be in the shell of whoever runs the build cannot reach a Pkl module, even
  by accident: the module reads `env:NAME`, and the name is not there.
* The approved names are DECLARED in the repository
  (`config/app-config/approved-environment.tsv`), not in a build property.
  A name nobody reviewed is a name nobody read.
* A value whose classification is `secret` is refused. A secret has no
  business in a generated source file, in a build cache entry or in a build
  scan.
* The evaluation reads no module and no resource from outside the
  configuration directory, and no package and no network module at all.
* The `prop:` scheme is refused, with the single exception Pkl's own
  renderer needs (`prop:pkl.outputFormat`, which the base module reads to
  pick its output format).
* A declaration that is named like a secret, or that holds a value shaped
  like one, is refused before the evaluation runs. A secret has no business
  in a generated source file, in a build cache entry or in a build scan — and
  a public identifier, which is neither, stays.
* The VALUE of an approved variable is checked the same way. The
  classification says what a variable is FOR; it does not make a key-shaped
  value a public identifier. The check runs before the evaluator starts, so
  a secret never reaches the output, the diagnostics or the build cache.
* A PUBLISHABLE key is the one value the shape scan lets through, and only
  when the payload agrees: a JSON web token that claims the `anon` role is
  the publishable key of a Supabase project. A token that claims any other
  role — the service-role key claims `service_role` — is refused, and so is
  a token that claims none.
* The NEW format of the Supabase keys says the same thing in the shape of
  the key: `sb_publishable_...` ships and `sb_secret_...` never does. The
  shape scan knows both, and the secret one is refused wherever the others
  are refused — the value of an approved variable, a declaration of a
  module, and the evaluated configuration alike.
* An approved variable that is not set is passed to the evaluator as an
  EMPTY value. Pkl's `read("env:NAME")` fails when the variable is not
  there, and a module cannot catch a failure — so the empty value is what
  lets a module declare an OPTIONAL value, and the module is what says what
  an empty value means.
* The generated tree is emptied before the generator writes into it, so the
  output is exactly what the modules declare. A declaration that was removed
  leaves no Kotlin behind, and a cleanup that fails is a failure.

What the script does NOT do
----------------------------
It does not decide what the configuration contains — the Pkl modules do —
and it does not read the Pkl source. It evaluates a module, under the policy,
and writes what the evaluation produced.

Usage:
    python3 scripts/evaluate-app-config.py --mode eval --pkl-classpath <jar> \
        --module <file.pkl> --root-dir <dir> --allowlist <file> --output <file.json>
    python3 scripts/evaluate-app-config.py --mode codegen --pkl-classpath <jar> \
        --modules-dir <dir> --root-dir <dir> --allowlist <file> --output-dir <dir>

Exit code is 1 when anything is wrong, so it can fail a build.
"""
from __future__ import annotations

import argparse
import base64
import collections
import dataclasses
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
from collections.abc import Mapping

#: The flags every evaluation of the application configuration runs with.
#:
#:   --no-project             no `PklProject` file above the checkout can
#:                            change what the module means;
#:   --allowed-modules=file:  a package or a network module is refused;
#:   --allowed-resources       only the environment and the one property the
#:                            renderer itself reads are readable.
PKL_FLAGS: tuple[str, ...] = (
    '--no-project',
    '--allowed-modules=file:',
    '--allowed-resources=env:,prop:pkl.outputFormat',
)

#: The classifications a variable may have, and what each of them means.
#:
#: A value that is not in this list is refused: an unknown classification is
#: not a public value until somebody says it is.
CLASSIFICATIONS: dict[str, str] = {
    'public-identifier': 'an identifier that is meant to be read — a client id, a project id',
    'publishable-client-config': 'a client-side configuration value that ships in every copy',
}

#: The classification of a value that ships in every copy of the application.
PUBLISHABLE_CLASSIFICATION = 'publishable-client-config'

#: The classification that is refused outright.
SECRET_CLASSIFICATION = 'secret'

#: The names that are a secret by their own name.
#:
#: The words are matched as words and not as substrings of anything: a
#: property called `tokenBudget` is a budget, and a property called `apiKey`
#: is a secret whatever it holds.
SECRET_NAME_WORDS: tuple[str, ...] = (
    'secret',
    'password',
    'passwd',
    'privatekey',
    'apikey',
    'accesstoken',
    'refreshtoken',
    'servicerolekey',
    'credential',
    'signingkey',
)

#: The shapes that are a secret by their own value.
#:
#: The shape is the evidence, not the name: a value that LOOKS like a key is
#: refused even when the property that holds it is named politely.
SECRET_VALUE_PATTERNS: tuple[tuple[str, str], ...] = (
    ('a private key', r'-----BEGIN [A-Z ]*PRIVATE KEY-----'),
    ('an OpenAI-style secret key', r'\bsk-[A-Za-z0-9]{16,}\b'),
    ('a GitHub token', r'\bgh[pousr]_[A-Za-z0-9]{20,}\b'),
    ('an AWS access key id', r'\bAKIA[0-9A-Z]{16}\b'),
    ('a Google API key', r'\bAIza[0-9A-Za-z_\-]{20,}'),
    ('a Google OAuth client secret', r'\bGOCSPX-[A-Za-z0-9_\-]{10,}\b'),
    ('a Supabase secret key', r'\bsb_secret_[A-Za-z0-9_\-]{16,}'),
    ('a JSON web token', r'\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}'),
    ('a Slack token', r'\bxox[baprs]-[A-Za-z0-9-]{10,}'),
    ('a long hexadecimal secret', r'\b[0-9a-fA-F]{40,}\b'),
)

#: The role a PUBLISHABLE Supabase key claims in its payload.
#:
#: The anon key and the service-role key are both JSON web tokens, so the
#: shape alone cannot tell them apart — and the shape is all the scan has
#: when it looks at a value. The payload says which one it is: the anon key
#: claims the `anon` role, and the service-role key claims `service_role`.
#:
#: So a token is allowed exactly when it claims the publishable role, and a
#: token that claims any other role — or none — is refused. A key that is
#: publishable stays; a key that is not never reaches the output.
PUBLISHABLE_JWT_ROLE = 'anon'

#: A declaration of a Pkl module: the name, the type, and the string value
#: when the declaration has one.
#:
#: The type may hold anything but `=` and a newline — a constraint such as
#: `String(length > 0)` is part of the declaration and not of the value.
DECLARATION = re.compile(
    r'^\s*(?P<name>[A-Za-z_][A-Za-z0-9_]*)\s*:\s*[^=\n]+?(?:\s*=\s*"(?P<value>(?:[^"\\]|\\.)*)")?\s*$'
)


class PolicyError(Exception):
    """The configuration cannot be evaluated under the policy.

    The message names the variable or the file, because a build that stops
    with "the policy failed" and no name sends the reader looking in the
    wrong place.
    """


@dataclasses.dataclass(frozen=True)
class ApprovedVariable:
    """One approved environment variable: its name and its classification."""

    name: str
    classification: str


def read_allowlist(path: pathlib.Path) -> list[ApprovedVariable]:
    """The approved variables, as the repository declares them.

    The file is tab-separated: the name, the classification, and what the
    value is. A name that is not in the file is not approved, and a variable
    that is approved but classified as a secret is refused.
    """
    try:
        text = path.read_text(encoding='utf-8')
    except OSError as error:
        raise PolicyError(f'{path}: the approved environment list cannot be read — {error}') from error

    approved: list[ApprovedVariable] = []
    seen: set[str] = set()
    for number, line in enumerate(text.splitlines(), start=1):
        stripped = line.strip()
        if not stripped or stripped.startswith('#'):
            continue
        fields = [field.strip() for field in stripped.split('\t')]
        if len(fields) < 2:
            raise PolicyError(
                f'{path}:{number}: the line is {stripped!r}, and every approved variable needs '
                'a name and a classification'
            )
        name, classification = fields[0], fields[1]
        if not name:
            raise PolicyError(f'{path}:{number}: the approved variable has no name')
        if name in seen:
            raise PolicyError(f'{path}:{number}: the variable {name!r} is approved twice')
        seen.add(name)
        if classification == SECRET_CLASSIFICATION:
            raise PolicyError(
                f'{path}:{number}: the variable {name!r} is classified as a secret — a secret '
                'never reaches a generated source file, a build cache entry or a build scan'
            )
        if classification not in CLASSIFICATIONS:
            raise PolicyError(
                f'{path}:{number}: the variable {name!r} has the classification {classification!r}, '
                f'and the approved classifications are: {", ".join(sorted(CLASSIFICATIONS))}'
            )
        approved.append(ApprovedVariable(name=name, classification=classification))
    return approved


def collect_values(
    approved: list[ApprovedVariable],
    environment: Mapping[str, str],
) -> dict[str, str]:
    """The values of the approved variables that are set.

    A variable that is approved and NOT set is passed as an EMPTY value: the
    evaluation sees the variable, and the module decides what an empty value
    means. The module is the only place that can say so — and it says it in
    the schema, where the rule belongs: an absent Supabase endpoint is no
    endpoint, not a malformed one.

    The alternative — passing nothing — was tried first, and it does not
    work: Pkl's `read("env:NAME")` is a FAILING read when the variable is
    not there, and a module cannot catch a failure. A module that reads an
    optional value would therefore fail the whole evaluation of a checkout
    that has no Supabase configuration, which is a supported checkout.
    """
    return {variable.name: environment.get(variable.name, '') for variable in approved}


def jwt_role(value: str) -> str | None:
    """The role a JSON web token claims, or None when it claims none.

    The payload of a token is base64url without padding. A value that is not
    a token, or a token whose payload cannot be read, claims no role: the
    caller then treats it as a secret, which is the safe direction.
    """
    parts = value.split('.')
    if len(parts) != 3:
        return None
    payload = parts[1]
    try:
        decoded = base64.urlsafe_b64decode(payload + '=' * (-len(payload) % 4))
        claims = json.loads(decoded)
    except (ValueError, TypeError, json.JSONDecodeError):
        return None
    role = claims.get('role') if isinstance(claims, dict) else None
    return role if isinstance(role, str) else None


def is_publishable_token(value: str) -> bool:
    """Whether a JSON web token is a PUBLISHABLE key.

    A token that claims the `anon` role is the publishable key of a Supabase
    project: it ships in every copy of the application and is meant to be
    read. A token that claims any other role — the service-role key claims
    `service_role` — is a secret, and a token that claims no role at all is
    treated as one too: a key nobody can classify is a key nobody may ship.
    """
    return jwt_role(value) == PUBLISHABLE_JWT_ROLE


def find_secret_declarations(path: pathlib.Path) -> list[str]:
    """The declarations of a module that look like a secret.

    Two shapes count: a NAME that says the value is a secret, and a VALUE
    that has the shape of one. A public identifier — a client id, a project
    id — is neither, and it stays.

    The findings name the file, the line and the property, because a build
    that stops with "a secret was found" and no name sends the reader
    looking in the wrong place.
    """
    findings: list[str] = []
    try:
        text = path.read_text(encoding='utf-8')
    except OSError as error:
        raise PolicyError(f'{path}: the module cannot be read — {error}') from error

    for number, line in enumerate(text.splitlines(), start=1):
        stripped = line.strip()
        if not stripped or stripped.startswith('//'):
            continue
        match = DECLARATION.match(line)
        if match is None:
            continue
        name = match.group('name')
        value = match.group('value')

        lowered = name.lower().replace('_', '')
        for word in SECRET_NAME_WORDS:
            if word in lowered:
                findings.append(
                    f'{path}:{number}: the property {name!r} is named like a secret — '
                    'a secret never reaches a generated source file, a build cache entry '
                    'or a build scan'
                )
                break

        if value is None:
            continue
        for label, pattern in SECRET_VALUE_PATTERNS:
            if re.search(pattern, value):
                findings.append(f'{path}:{number}: the property {name!r} holds {label}')
                break
    return findings


def find_secret_values(
    values: Mapping[str, str],
    classifications: Mapping[str, str] | None = None,
) -> list[str]:
    """The approved variables whose VALUE looks like a secret.

    The declarations of the modules are scanned for the shape of a secret,
    and the values of the environment are scanned the same way: the
    classification says what a variable is FOR, and a key-shaped value is a
    secret whatever the classification says. A public identifier — a client
    id, a project id — is neither, and it stays.

    A PUBLISHABLE key is the one exception, and it is an exception the
    classification and the payload agree on: a JSON web token that claims
    the `anon` role is the publishable key of a Supabase project, and a
    project ships it in every copy of the application. A token that claims
    any other role is refused, whatever the classification says.

    The finding names the variable and the shape, and never the value: a
    diagnostic that quotes the value would put the secret into a log, a
    build scan and a test report.
    """
    classified = classifications or {}
    findings: list[str] = []
    for name, value in values.items():
        for label, pattern in SECRET_VALUE_PATTERNS:
            if re.search(pattern, value):
                if (
                    label == 'a JSON web token'
                    and classified.get(name) == PUBLISHABLE_CLASSIFICATION
                    and is_publishable_token(value)
                ):
                    break
                findings.append(
                    f'the environment variable {name!r} holds {label} — a secret never reaches '
                    'a generated source file, a build cache entry or a build scan'
                )
                break
    return findings


def find_secret_values_in_data(data: object) -> list[str]:
    """Every string value inside an evaluated configuration, checked for secrets.

    The source scan and the environment scan both look at text that was written
    by hand. A value that is COMPUTED — concatenated, interpolated, assembled
    from several approved variables, or produced by an imported module — is
    neither, and it is exactly the value the application ends up reading. The
    evaluated JSON is that value, so it is checked here, recursively, across
    every object and every collection in it.

    The finding names the shape only, never the value: a diagnostic that
    quotes the value would put the secret into a log, a build scan and a test
    report.
    """
    findings: list[str] = []
    seen: set[int] = set()

    def walk(node: object) -> None:
        if isinstance(node, str):
            for label, pattern in SECRET_VALUE_PATTERNS:
                if re.search(pattern, node):
                    if label == 'a JSON web token' and is_publishable_token(node):
                        break
                    findings.append(
                        f'a value in the evaluated configuration holds {label} — a secret never '
                        'reaches a generated source file, a build cache entry or a build scan'
                    )
                    break
            return
        if isinstance(node, Mapping):
            identity = id(node)
            if identity in seen:
                return
            seen.add(identity)
            for value in node.values():
                walk(value)
            return
        if isinstance(node, (list, tuple, set, frozenset)):
            identity = id(node)
            if identity in seen:
                return
            seen.add(identity)
            for value in node:
                walk(value)
            return

    walk(data)
    return findings


def clean_output_dir(output_dir: pathlib.Path) -> None:
    """The generated tree, emptied before the generator writes into it.

    The generator writes what the modules declare and nothing else: a
    declaration that was removed leaves its generated Kotlin behind, and
    stale Kotlin that still compiles is a value the application can still
    use. The tree is emptied first, so the output is exactly what the
    modules say — and a cleanup that fails is a failure, not a warning.
    """
    try:
        if output_dir.exists():
            shutil.rmtree(output_dir)
        output_dir.mkdir(parents=True, exist_ok=True)
    except OSError as error:
        raise PolicyError(f'{output_dir}: the generated tree cannot be cleaned — {error}') from error


#: The declaration of a Pkl module: 'module com.example.Name'.
_MODULE = re.compile(r'^\s*module\s+([A-Za-z_][\w.]*)', re.MULTILINE)


def module_class_name(path: pathlib.Path) -> str | None:
    """The class the generator writes for a module.

    The generator derives the class name from the module name: the last
    segment of it. A module that declares no name has none to derive, and
    the generator names it after its file — so the check skips it rather
    than guessing.
    """
    try:
        text = path.read_text(encoding='utf-8')
    except OSError as error:
        raise PolicyError(f'{path}: the module cannot be read — {error}') from error
    match = _MODULE.search(text)
    if match is None:
        return None
    return match.group(1).rsplit('.', 1)[-1]


def verify_generated_output(modules: list[pathlib.Path], output_dir: pathlib.Path) -> None:
    """The generated tree holds what the modules declare.

    A generation that wrote SOME of the Kotlin is not a generation: the
    missing class is a value the application can no longer read, and a build
    that accepted it would compile a configuration that is not the one the
    schema declares. The names are counted, not collected: two modules may
    declare classes of the same name in different packages, and one of them
    missing is still a missing class.
    """
    expected_names: list[str] = []
    for module in modules:
        class_name = module_class_name(module)
        if class_name is not None:
            expected_names.append(class_name)
    expected = collections.Counter(expected_names)

    generated_files = [path for path in output_dir.rglob('*.kt') if path.is_file()]
    generated = collections.Counter(path.name for path in generated_files)

    problems: list[str] = []
    # Missing or under-generated classes.
    for class_name, count in expected.items():
        if generated[class_name + '.kt'] < count:
            problems.append(
                f'the generation wrote no {class_name}.kt — the generated tree does not hold '
                'the class a module declares'
            )
    # Unexpected Kotlin files left behind by a renamed or removed module.
    expected_basenames = {name + '.kt' for name in expected}
    for basename in sorted(set(generated)):
        if basename not in expected_basenames:
            problems.append(
                f'{basename}: an unexpected Kotlin file in the generated tree — a renamed or '
                'removed module left stale output behind'
            )
    # Duplicate class files beyond what the modules declare.
    for basename, count in generated.items():
        expected_count = expected.get(basename[:-3], 0) if basename.endswith('.kt') else 0
        if count > expected_count:
            problems.append(
                f'{basename}: the generation wrote it {count} times, expected {expected_count} — '
                'a duplicate class in the generated tree'
            )
    if problems:
        raise PolicyError('\n'.join(problems))


def build_command(
    *,
    mode: str,
    java: str,
    pkl_classpath: str,
    root_dir: str,
    module: str | None = None,
    modules: list[str] | None = None,
    output: str | None = None,
    output_dir: str | None = None,
) -> list[str]:
    """The command that evaluates (or generates) the configuration."""
    if mode == 'eval':
        command = [
            java,
            '-cp',
            pkl_classpath,
            'org.pkl.cli.Main',
            'eval',
            '--format',
            'json',
        ]
    else:
        command = [java, '-cp', pkl_classpath, 'org.pkl.codegen.kotlin.Main']
    command += list(PKL_FLAGS)
    command += ['--root-dir', root_dir]
    if output is not None:
        command += ['--output-path', output]
    if output_dir is not None:
        command += ['--output-dir', output_dir]
    if module is not None:
        command.append(module)
    command += modules or []
    return command


def redact(text: str, values: Mapping[str, str]) -> str:
    """The text without the values of the approved variables.

    A diagnostic that quotes a value must not put it in a log, a build scan
    or a test report. The values are replaced by a marker, and everything
    else is left alone.
    """
    for value in values.values():
        if value:
            text = text.replace(value, '<redacted>')
    return text


def run(
    command: list[str],
    environment: Mapping[str, str],
    values: Mapping[str, str],
    working_dir: str,
) -> int:
    """The command, in a sanitized environment.

    The child sees the approved variables and NOTHING else: no PATH, no HOME,
    no variable of the shell that started the build. That is the whole point
    of the environment allowlist — Pkl's `env:` reader can only read what is
    there.
    """
    result = subprocess.run(  # noqa: S603 — the command is built here, from arguments
        command,
        cwd=working_dir,
        env=dict(environment),
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        sys.stderr.write(redact(result.stdout, values))
        sys.stderr.write(redact(result.stderr, values))
        return result.returncode
    return 0


def resolve_java(java: str | None) -> str:
    """The java executable, as an absolute path.

    The evaluation runs with a sanitized environment, and a sanitized
    environment has no PATH to look a program up in — so the path is resolved
    BEFORE the environment is emptied.
    """
    if java:
        return java
    found = shutil.which('java')
    if found is None:
        raise PolicyError('no java executable was found, and none was given')
    return found


def evaluate(
    *,
    mode: str,
    pkl_classpath: str,
    modules_dir: pathlib.Path,
    root_module: str,
    root_dir: str,
    allowlist: pathlib.Path,
    output: pathlib.Path | None,
    output_dir: pathlib.Path | None,
    java: str | None,
    working_dir: str,
    environment: Mapping[str, str] | None = None,
) -> int:
    """Evaluate (or generate) the configuration under the policy."""
    ambient = os.environ if environment is None else environment
    approved = read_allowlist(allowlist)
    values = collect_values(approved, ambient)

    # The values of the approved variables are checked BEFORE anything runs:
    # a value that has the shape of a secret reaches the output, the
    # diagnostics and the build cache the moment the evaluator reads it.
    secret_values = find_secret_values(
        values,
        {variable.name: variable.classification for variable in approved},
    )
    if secret_values:
        raise PolicyError('\n'.join(secret_values))

    java_path = resolve_java(java)

    # EVERY module of the configuration, in every directory of it: a
    # module under `parts/` is part of the configuration, and the secret scan
    # and the generator have to see it.
    modules = sorted(module for module in modules_dir.rglob('*.pkl') if module.is_file())
    if not modules:
        raise PolicyError(f'{modules_dir}: the configuration directory holds no Pkl module')
    root_path = modules_dir / root_module
    if root_path not in modules:
        raise PolicyError(f'{root_path}: the root module of the configuration is not in {modules_dir}')

    # The secrets are refused BEFORE the evaluation: an evaluation that read
    # a secret has already put it in the output and in the diagnostics.
    secrets: list[str] = []
    for module in modules:
        secrets.extend(find_secret_declarations(module))
    if secrets:
        raise PolicyError('\n'.join(secrets))

    command = build_command(
        mode=mode,
        java=java_path,
        pkl_classpath=pkl_classpath,
        root_dir=root_dir,
        module=str(root_path) if mode == 'eval' else None,
        modules=[str(path) for path in modules] if mode == 'codegen' else None,
        output=str(output) if output is not None else None,
        output_dir=str(output_dir) if output_dir is not None else None,
    )
    if output_dir is not None:
        clean_output_dir(output_dir)
    code = run(command, values, values, working_dir)
    if code == 0 and output is not None and output.exists():
        try:
            evaluated = json.loads(output.read_text(encoding='utf-8'))
        except (OSError, ValueError) as error:
            raise PolicyError(f'{output}: the evaluated configuration cannot be read — {error}') from error
        computed_secrets = find_secret_values_in_data(evaluated)
        if computed_secrets:
            cleanup_issues: list[str] = []
            try:
                output.unlink(missing_ok=True)
            except OSError as error:
                cleanup_issues.append(
                    f'{output}: the evaluated configuration containing a secret could not be '
                    f'removed — {error}'
                )
            if output.exists():
                cleanup_issues.append(
                    f'{output}: the evaluated configuration containing a secret is still present '
                    'after cleanup'
                )
            message = '\n'.join(computed_secrets + cleanup_issues)
            raise PolicyError(message)
    if code == 0 and output_dir is not None:
        verify_generated_output(modules, output_dir)
    return code


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--mode', required=True, choices=['eval', 'codegen'])
    parser.add_argument('--pkl-classpath', required=True, help='The jar of the Pkl tools.')
    parser.add_argument('--java', default=None, help='The java executable to run the Pkl tools with.')
    parser.add_argument('--modules-dir', required=True, help='The directory the Pkl modules live in.')
    parser.add_argument('--root-module', required=True, help='The file name of the root module.')
    parser.add_argument('--root-dir', required=True, help='The directory Pkl may read modules and resources from.')
    parser.add_argument('--allowlist', required=True, help='The file that declares the approved variables.')
    parser.add_argument('--output', default=None, help='The file the evaluated module is written to.')
    parser.add_argument('--output-dir', default=None, help='The directory the generated Kotlin is written to.')
    parser.add_argument('--working-dir', default='.', help='The directory the evaluation runs in.')
    args = parser.parse_args(argv)

    try:
        code = evaluate(
            mode=args.mode,
            pkl_classpath=args.pkl_classpath,
            modules_dir=pathlib.Path(args.modules_dir),
            root_module=args.root_module,
            root_dir=args.root_dir,
            allowlist=pathlib.Path(args.allowlist),
            output=pathlib.Path(args.output) if args.output else None,
            output_dir=pathlib.Path(args.output_dir) if args.output_dir else None,
            java=args.java,
            working_dir=args.working_dir,
        )
    except PolicyError as error:
        print(f'evaluate-app-config: {error}', file=sys.stderr)
        return 1
    if code != 0:
        print(
            'evaluate-app-config: the evaluation failed — the diagnostics above name the module '
            'and the property',
            file=sys.stderr,
        )
    return code


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
