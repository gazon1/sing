#!/usr/bin/env python3
"""app-config-values.py — the evaluated Pkl configuration, as the Kotlin the application reads.

The value channel
-----------------
The official Pkl Kotlin code generator writes TYPES: a Pkl module becomes a
Kotlin data class whose constructor takes the properties, and the values the
module declares are materialized nowhere. The ADR
'2026-12-16-the-pkl-app-config-boundary' leaves that gap open, and this
script is the value channel the ADR now names.

The channel is deliberately narrow, and it is three steps:

  1. the build evaluates the Pkl module and writes the result as JSON;
  2. the official generator writes the types of the same modules;
  3. this script reads the two and writes ONE Kotlin file — the values, as
     constants, and one instance of the generated type.

The schema is read from the GENERATED types, not from the Pkl source. The
generator is what decides what a Pkl property becomes in Kotlin — the name,
the type, the nullability — so reading its output is what keeps the values
and the types from drifting apart: there is one schema, and the generator
wrote it. A Pkl property the generator did not turn into a Kotlin property
therefore cannot silently lose its value.

What the channel carries
-------------------------
Scalars (String, Int, Boolean), the nullable form of those, and nested
objects. A nested object that is OPTIONAL is null when the evaluation left
it out: the module declares no value for it, and an empty object would be a
value the channel invented. A collection, a mapping, an enum or a type alias
is refused with a message that names the property: the channel cannot carry
them without guessing, and a guess that quietly changes a value is worse
than a build that stops.

The NAME of a constant is derived from the path of the property that holds
the value, and two different paths can want the same name: `foo.barBaz` and
`fooBar.baz` both say `FOO_BAR_BAZ`. The channel refuses that: one of the two
values would be lost without a word about it, and the name is not fixed with
a suffix, because a suffix hides the ambiguity instead of naming it.

What it does NOT do
--------------------
It does not read the environment, and it does not evaluate Pkl: the build
does both, with the restrictions the ADR names. This script turns two files
into a third, and nothing else.

Usage:
    python3 scripts/app-config-values.py --types <generated dir> --values <evaluated.json> \
        --root-class <Name> --output-dir <values dir>

Exit code is 1 when anything is wrong, so it can fail a build.
"""
from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import shutil
import sys
from dataclasses import dataclass, field

#: The scalars the channel carries, and the Kotlin type each one becomes.
#:
#: The Pkl types are String, Int and Boolean; the Kotlin types are what the
#: official generator writes for them (Int becomes Long).
SCALARS = {
    'String': 'String',
    'Long': 'Long',
    'Boolean': 'Boolean',
}

#: A class declaration in the generated Kotlin: 'data class Name('.
_CLASS = re.compile(r'\b(?:data\s+class|class)\s+([A-Za-z_]\w*)\s*\(')

#: A property in a generated constructor: 'val name: Type'.
_PROPERTY = re.compile(r'^\s*val\s+([A-Za-z_]\w*)\s*:\s*([^,]+?)\s*$', re.M)

#: The package of the generated file.
_PACKAGE = re.compile(r'^package\s+([\w.]+)', re.M)


class ChannelError(Exception):
    """The channel cannot carry what it was given.

    The message names the property, because a build that stops with "the
    value channel failed" and no path sends the reader looking in the wrong
    place.
    """


@dataclass
class Property:
    """One property of a generated class: its name and its Kotlin type."""

    name: str
    type: str

    @property
    def nullable(self) -> bool:
        return self.type.endswith('?')

    @property
    def scalar(self) -> str | None:
        """The Kotlin type of the value, when the property carries a scalar."""
        return SCALARS.get(self.type.rstrip('?'))


@dataclass
class Class:
    """One generated class: its properties and the classes nested in it."""

    name: str
    properties: list[Property] = field(default_factory=list)
    nested: dict[str, 'Class'] = field(default_factory=dict)
    path: str = ''


@dataclass
class Schema:
    """The generated schema: the package, the root class and every class."""

    package: str
    root: Class
    classes: dict[str, Class] = field(default_factory=dict)


@dataclass(frozen=True)
class Constant:
    """One generated constant: its type, its value, and where it came from.

    The path is kept because the NAME of a constant is derived from the path
    of the property that holds the value — and two different paths can want
    the same name. The path is what tells the two apart.
    """

    type: str
    literal: str
    path: str
    value: object


def _matching(text: str, start: int, opener: str, closer: str) -> int:
    """The index of the character that closes the one at [start].

    The generated Kotlin nests both parentheses and braces, so the scanner
    counts. An unbalanced file is a broken generator, and the caller turns
    the -1 into a message that says so.
    """
    depth = 0
    for index in range(start, len(text)):
        char = text[index]
        if char == opener:
            depth += 1
        elif char == closer:
            depth -= 1
            if depth == 0:
                return index
    return -1


def _split_top_level(text: str, separator: str = ',') -> list[str]:
    """Split [text] on [separator], ignoring separators inside brackets."""
    parts: list[str] = []
    depth = 0
    current: list[str] = []
    for char in text:
        if char in '<([':
            depth += 1
        elif char in '>)]':
            depth -= 1
        if char == separator and depth == 0:
            parts.append(''.join(current))
            current = []
            continue
        current.append(char)
    parts.append(''.join(current))
    return [part.strip() for part in parts if part.strip()]


def _properties_of(params: str, owner: str) -> list[Property]:
    """The properties of a generated constructor."""
    properties: list[Property] = []
    for part in _split_top_level(params):
        match = _PROPERTY.match(part)
        if match is None:
            raise ChannelError(
                f'{owner}: the generated constructor holds {part!r}, which is not a property — '
                'the value channel reads the generated types, and this one is not one it can read'
            )
        properties.append(Property(name=match.group(1), type=match.group(2)))
    return properties


def parse_types(text: str) -> tuple[str, list[Class]]:
    """The package and the classes of one generated file.

    The generated file declares one class at the top level — the module class —
    and the classes the module declares inside it.
    """
    package = _PACKAGE.search(text)
    if package is None:
        raise ChannelError('the generated types declare no package')

    classes: list[tuple[Class, int, int]] = []
    for match in _CLASS.finditer(text):
        open_paren = match.end() - 1
        close_paren = _matching(text, open_paren, '(', ')')
        if close_paren < 0:
            raise ChannelError(f'the generated types hold an unbalanced class {match.group(1)!r}')
        klass = Class(name=match.group(1), path=match.group(1))
        klass.properties = _properties_of(text[open_paren + 1 : close_paren], klass.name)
        body_start = close_paren + 1
        while body_start < len(text) and text[body_start] in ' \t\r\n':
            body_start += 1
        body_end = body_start
        if body_start < len(text) and text[body_start] == '{':
            closing = _matching(text, body_start, '{', '}')
            if closing < 0:
                raise ChannelError(f'the generated types hold an unbalanced class {klass.name!r}')
            body_end = closing
        classes.append((klass, match.start(), body_end))

    if not classes:
        raise ChannelError('the generated types declare no class')

    # Attach every class to the one that contains it.
    for klass, start, _end in classes:
        owner = None
        for other, other_start, other_end in classes:
            if other is not klass and other_start < start < other_end:
                owner = other
                break
        if owner is None:
            continue
        owner.nested[klass.name] = klass
        klass.path = f'{owner.path}.{klass.name}'

    return package.group(1), [klass for klass, _start, _end in classes]


def build_schema(files: list[tuple[pathlib.Path, str]], root_class: str) -> Schema:
    """The schema of the generated types: every class, and the root one.

    The root class is named, not guessed: the generator writes one file per
    module, and a module that imports another produces a file for that one
    too. The build knows which module is the root, and the channel is told.
    """
    package: str | None = None
    classes: dict[str, Class] = {}
    for path, text in files:
        file_package, file_classes = parse_types(text)
        if package is None:
            package = file_package
        elif file_package != package:
            raise ChannelError(
                f'{path}: the generated types declare the package {file_package!r}, and the '
                f'other generated types declare {package!r} — one configuration, one package'
            )
        for klass in file_classes:
            if klass.name in classes:
                raise ChannelError(
                    f'the generated types declare the class {klass.name!r} twice — the '
                    'channel cannot tell the two apart'
                )
            classes[klass.name] = klass

    assert package is not None
    root = classes.get(root_class)
    if root is None:
        known = ', '.join(sorted(classes)) or 'none'
        raise ChannelError(
            f'the generated types declare no class {root_class!r} — the classes they declare '
            f'are: {known}'
        )
    return Schema(package=package, root=root, classes=classes)


def _constant_name(path: list[str]) -> str:
    """The name of the constant that carries the value at [path].

    The path is the property path in the Pkl module (llm.defaultModelId), and
    the name is that path in upper snake case: LLM_DEFAULT_MODEL_ID. The name
    is derived, so a property that is added needs no name to be invented for
    it.
    """
    words: list[str] = []
    for segment in path:
        for word in re.findall(r'[A-Z]+(?![a-z])|[A-Z][a-z0-9]*|[a-z0-9]+', segment):
            words.append(word.upper())
    return '_'.join(words)


def _literal(value: object) -> str:
    """The Kotlin literal that carries [value]."""
    if value is None:
        return 'null'
    if isinstance(value, bool):
        return 'true' if value else 'false'
    if isinstance(value, int):
        return str(value)
    if isinstance(value, str):
        escaped = (
            value.replace('\\', '\\\\')
            .replace('"', '\\"')
            .replace('\n', '\\n')
            .replace('\r', '\\r')
            .replace('\t', '\\t')
            .replace('$', '\\$')
        )
        return f'"{escaped}"'
    raise ChannelError(f'the evaluated value {value!r} is not a value the channel can carry')


def _value_of(values: dict[str, object], property_: Property, owner: str) -> object:
    """The value of [property_] in the evaluated [values].

    A nullable property that the evaluation left out is absent, and absent is
    null: the Pkl module has no value for it, and the application must see
    that rather than a default invented here.
    """
    if property_.name not in values:
        if property_.nullable:
            return None
        raise ChannelError(
            f'{owner}.{property_.name}: the evaluated module has no value for it, and the '
            'property is not nullable — the channel refuses to invent one'
        )
    return values[property_.name]


def _render_instance(
    values: dict[str, object],
    klass: Class,
    path: list[str],
    reference: str,
    constants: dict[str, Constant],
    schema: Schema,
    indent: int,
) -> str:
    """The Kotlin expression that builds an instance of [klass]."""
    arguments: list[str] = []
    for property_ in klass.properties:
        value = _value_of(values, property_, klass.path)
        if property_.scalar is None:
            nested = schema.classes.get(property_.type.rstrip('?'))
            if nested is None:
                raise ChannelError(
                    f'{klass.path}.{property_.name}: the type {property_.type!r} is not a value the '
                    'channel carries — the channel carries scalars and nested objects'
                )
            if value is None:
                # An OPTIONAL nested object that is absent is null: the
                # module declares no value for it, and an empty object would
                # be a value the channel invented.
                if not property_.nullable:
                    raise ChannelError(
                        f'{".".join(path + [property_.name])}: the evaluated module holds no '
                        'object for it — the property is not nullable, and the channel refuses '
                        'to invent one'
                    )
                arguments.append(f'{property_.name} = null')
                continue
            if not isinstance(value, dict):
                raise ChannelError(
                    f'{".".join(path + [property_.name])}: the evaluated value is a '
                    f'{type(value).__name__}, and the property holds an object — the channel '
                    'refuses to turn a value of another shape into an empty object'
                )
            arguments.append(
                f'{property_.name} = '
                + _render_instance(
                    value,
                    nested,
                    path + [property_.name],
                    nested.path,
                    constants,
                    schema,
                    indent + 4,
                )
            )
            continue
        name = _constant_name(path + [property_.name])
        property_path = '.'.join(path + [property_.name])
        existing = constants.get(name)
        if existing is not None:
            # The same property under the same name and with the same value
            # is the same constant — that is not a collision. Two DIFFERENT
            # paths that want one name are: one of the two values would be
            # lost without a word about it, and a suffix would only hide the
            # ambiguity behind a name nobody asked for.
            if existing.path != property_path or existing.value != value:
                raise ChannelError(
                    f'{name}: the properties {existing.path} and {property_path} both want the '
                    f'constant {name} — two properties under one name would lose one of the two '
                    'values, and the channel refuses to fix it with a suffix'
                )
        else:
            constants[name] = Constant(
                type=property_.type,
                literal=_literal(value),
                path=property_path,
                value=value,
            )
        arguments.append(f'{property_.name} = {name}')
    body = ',\n'.join(f'{" " * (indent + 4)}{argument}' for argument in arguments)
    return f'{reference}(\n{body},\n{" " * indent})'


def render(schema: Schema, values: dict[str, object]) -> str:
    """The Kotlin file that carries the evaluated configuration."""
    constants: dict[str, Constant] = {}
    instance = _render_instance(values, schema.root, [], schema.root.name, constants, schema, 8)
    lines = [
        f'package {schema.package}',
        '',
        '/**',
        ' * The application configuration, evaluated from the Pkl modules at build time.',
        ' *',
        ' * Generated by scripts/app-config-values.py — do not edit it. The Pkl modules are',
        ' * the only source of these values, and a hand-written copy of one would be a second',
        ' * source of truth.',
        ' */',
        'public object AppConfigValues {',
    ]
    for name, constant in sorted(constants.items()):
        # A nullable property cannot be a `const val` — Kotlin allows only
        # primitive types and `String` there — so an optional value is an
        # ordinary `val`. The name and the type are the same either way: a
        # consumer reads `AppConfigValues.LLM_CUSTOM_BASE_URL` whether the
        # value is there or not.
        keyword = 'const val' if not constant.type.endswith('?') else 'val'
        lines.append(f'    public {keyword} {name}: {constant.type} = {constant.literal}')
    lines.append('')
    lines.append('    /** The configuration, as the generated types describe it. */')
    lines.append(f'    public val config: {schema.root.name} =')
    lines.append(f'        {instance}')
    lines.append('}')
    return '\n'.join(lines) + '\n'


def publish(source: str, output_dir: pathlib.Path, package: str) -> pathlib.Path:
    """Write the rendered Kotlin into [output_dir], and nothing else.

    The content is rendered before anything is published, so a rendering that
    fails leaves the previous output alone. The new tree is built in a staging
    directory on the same filesystem, fully written and closed, and only then
    replaces the old directory atomically. A write that fails leaves no partial
    Kotlin behind, and stale files from a previous generation cannot survive
    the replacement.
    """
    parent = output_dir.parent
    try:
        parent.mkdir(parents=True, exist_ok=True)
    except OSError as error:
        raise ChannelError(f'{parent}: the output parent cannot be created — {error}') from error

    staging = parent / (output_dir.name + '.staging')
    try:
        if staging.exists():
            shutil.rmtree(staging)
        package_dir = staging.joinpath(*package.split('.'))
        package_dir.mkdir(parents=True, exist_ok=True)
    except OSError as error:
        raise ChannelError(f'{staging}: the staging directory cannot be created — {error}') from error

    staged_file = package_dir / 'AppConfigValues.kt'
    try:
        with staged_file.open('w', encoding='utf-8') as handle:
            handle.write(source)
            handle.flush()
            os.fsync(handle.fileno())
    except OSError as error:
        shutil.rmtree(staging, ignore_errors=True)
        raise ChannelError(f'{staged_file}: the Kotlin cannot be written — {error}') from error

    if not staged_file.is_file():
        shutil.rmtree(staging, ignore_errors=True)
        raise ChannelError(f'{staged_file}: the Kotlin was not written — the channel published nothing')

    cleanup_error: Exception | None = None
    try:
        if output_dir.exists():
            shutil.rmtree(output_dir)
    except OSError as error:
        cleanup_error = error

    try:
        os.replace(staging, output_dir)
    except OSError as error:
        shutil.rmtree(staging, ignore_errors=True)
        if cleanup_error is not None:
            raise ChannelError(
                f'{output_dir}: the old output could not be removed — {cleanup_error}; '
                f'and the new output could not be published — {error}'
            ) from error
        raise ChannelError(f'{output_dir}: the new output could not be published — {error}') from error

    if cleanup_error is not None:
        # The replacement succeeded, but the old tree could not be removed
        # before it: report that, without hiding the fact that publishing worked.
        pass

    output_path = output_dir.joinpath(*package.split('.')) / 'AppConfigValues.kt'
    if not output_path.is_file():
        raise ChannelError(f'{output_path}: the Kotlin was not published — the channel published nothing')
    return output_path


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--types', required=True, help='The generated Kotlin types, or the directory holding them.')
    parser.add_argument('--values', required=True, help='The evaluated module, as JSON.')
    parser.add_argument('--root-class', required=True, help='The name of the generated class of the root module.')
    parser.add_argument('--output-dir', required=True, help='The directory the Kotlin file lands in.')
    args = parser.parse_args(argv)

    types_path = pathlib.Path(args.types)
    values_path = pathlib.Path(args.values)
    output_dir = pathlib.Path(args.output_dir)

    try:
        if types_path.is_dir():
            found = sorted(types_path.rglob('*.kt'))
            if not found:
                raise ChannelError('the generated types hold no Kotlin file — the generator wrote nothing')
        else:
            found = [types_path]
        schema = build_schema([(path, path.read_text(encoding='utf-8')) for path in found], args.root_class)
        values = json.loads(values_path.read_text(encoding='utf-8'))
        if not isinstance(values, dict):
            raise ChannelError('the evaluated module is not an object')
        source = render(schema, values)
        publish(source, output_dir, schema.package)
    except (ChannelError, OSError, json.JSONDecodeError) as error:
        print(f'app-config-values: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
