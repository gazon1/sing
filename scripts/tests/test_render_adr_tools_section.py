"""Tests for the generated "ADR tools" section (#526).

The generator writes a block into the agent skills and the MCP server document, so the
block cannot describe tools the code does not have. What earns a test here is the
generator itself: what it reads out of the Kotlin sources, and the two invariants it
cannot render without breaking -- the command line and the MCP server offer the same
ADR operations, and the flag key space the documentation shows is the key space the
catalogue declares.
"""

import importlib.util
import pathlib
import re
import shutil
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
ROOT = SCRIPTS.parent


def _load(name: str, filename: str):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


renderer = _load('render_adr_tools_section', 'render-adr-tools-section.py')

class RenderTest(unittest.TestCase):
    """What the renderer reads out of the code."""

    def test_every_command_is_read(self):
        commands = renderer.commands()
        names = [c[0] for c in commands]
        for expected in ('new', 'list', 'list-open', 'read', 'update', 'stale',
                         'prune', 'validate'):
            self.assertIn(expected, names)

    def test_every_adr_domain_mcp_tool_is_read(self):
        names = [n for n, _ in renderer.mcp_adr_tools()]
        self.assertEqual(
            names,
            [
                'write_adr',
                'list_adrs',
                'update_adr',
                'read_adr',
                'list_open_deferred',
                'search_decisions',
            ],
        )

    def test_the_adr_domain_is_read_by_domain_not_by_a_slice_of_the_file(self):
        """The slice swallowed whatever section was declared next.

        `search_docs` is in the `docs` domain and is declared right after the ADR
        section, so a renderer that cut the file between the "ADR" and "AI Write Tools"
        markers listed it as an ADR tool. The domain is a property of the entry, and
        reading it from the entry is the only way the list stays right when a section is
        added in the middle.
        """
        adr_names = {n for n, _, domain in renderer.catalog_entries() if domain == 'adr'}
        self.assertNotIn('search_docs', adr_names)
        self.assertIn('search_docs', [n for n, _, _ in renderer.catalog_entries()])

    def test_a_description_belongs_to_its_own_tool(self):
        """The off-by-one this parser originally had.

        `write_adr`'s description is built by string concatenation, which pushes the
        `annotations` argument onto a later line. A single regex matching
        `name = ... .*? description = ...` therefore fails to close and walks on to the
        *next* entry — rendering `write_adr` with `list_adrs`'s description. Plausible,
        confident, and wrong.

        The texts asserted here are the ones the tool classes declare, because the
        tool class is where the description lives. The catalogue used to carry a second
        copy, and the two copies drifted apart in 32 of 39 tools — so asserting the
        catalogue's wording would have pinned a lie.
        """
        descriptions = dict(renderer.mcp_adr_tools())
        self.assertIn('Create a NEW Architecture Decision Record', descriptions['write_adr'])
        self.assertIn('List all Architecture Decision Records', descriptions['list_adrs'])
        self.assertIn('Read a specific ADR by its slug', descriptions['read_adr'])
        self.assertNotEqual(descriptions['write_adr'], descriptions['list_adrs'])

    def test_a_concatenated_description_is_read_whole(self):
        """Not just its first string literal."""
        descriptions = dict(renderer.mcp_adr_tools())
        self.assertIn('it leaves the predecessor unlinked', descriptions['write_adr'])

    def test_flags_have_summaries(self):
        """`AdrFlagSpec` has two arguments; reading three renders "--json — None"."""
        for flag, summary in renderer.global_flags():
            self.assertTrue(summary and summary != 'None', f'{flag} has no summary')

    def test_render_is_deterministic(self):
        self.assertEqual(renderer.render(), renderer.render())

    def test_render_carries_both_ends_of_the_markers(self):
        block = renderer.render()
        self.assertTrue(block.startswith(renderer.BEGIN))
        self.assertTrue(block.endswith(renderer.END))

    def test_an_unreadable_declaration_is_an_error_not_a_skip(self):
        """Skipping would drop a command while the section still looked complete."""
        with tempfile.TemporaryDirectory() as tmp:
            broken = pathlib.Path(tmp) / 'AdrSurface.kt'
            text = renderer.SURFACE_KT.read_text(encoding='utf-8')
            # Wrap the first declaration across lines — the exact reformatting a
            # developer would plausibly apply to a long line.
            text = text.replace(
                'AdrCommandSpec("new", "new <slug> <title> [tag ...]", "write a new decision"),',
                'AdrCommandSpec(\n            "new", "new <slug> <title> [tag ...]",\n'
                '            "write a new decision",\n        ),',
                1,
            )
            broken.write_text(text, encoding='utf-8')
            saved = renderer.SURFACE_KT
            renderer.SURFACE_KT = broken
            try:
                with self.assertRaises(renderer.ParseError):
                    renderer.commands()
            finally:
                renderer.SURFACE_KT = saved



class FlagKeySpaceTest(unittest.TestCase):
    """The flag key space, as a generated block.

    An operator writes a remote configuration against these names, so a list that has
    drifted from the catalogue is a list that teaches the wrong keys. The block is
    generated, and the gate compares it with the catalogue — the same arrangement as
    the ADR tool block.
    """

    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='flag-keys-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def test_the_flag_key_space_is_generated_into_the_architecture_document(self):
        path = pathlib.Path(renderer.FLAG_DOCUMENTS[0])
        self.assertTrue(path.is_file(), f'{path} does not exist')
        block = renderer.current_flag_block(path)
        self.assertIsNotNone(block, f'{path} has no generated flag key space')

    def test_the_flag_key_space_lists_every_tool(self):
        declared = {name for _domain, name in renderer.flag_keys()}
        self.assertEqual(
            len(renderer.catalog_entries()),
            len(declared),
            'every tool is a key a configuration may use',
        )

    def test_a_hand_edited_flag_key_space_is_reported(self):
        path = pathlib.Path(renderer.FLAG_DOCUMENTS[0])
        planted = self.tmp / 'mcp-server.md'
        planted.write_text(
            path.read_text(encoding='utf-8').replace('| adr | `list_adrs` |', '| adr | `list_adrr` |', 1),
            encoding='utf-8',
        )
        original = renderer.FLAG_DOCUMENTS
        self.addCleanup(setattr, renderer, 'FLAG_DOCUMENTS', original)
        renderer.FLAG_DOCUMENTS = (planted,)

        drifted = renderer.current_flag_block(planted) != renderer.render_flag_block()

        self.assertTrue(drifted, 'a hand-edited key space must not pass unnoticed')





class AdrCliMcpMappingTest(unittest.TestCase):
    """The command line and the MCP server offer the same ADR operations.

    `AdrSurface.mcpTools` maps every CLI command to the MCP tool an agent calls for
    the same operation. A mapping that names a tool nobody implements is a promise the
    client cannot keep, and an ADR tool with no command is an operation reachable from
    a terminal but not from an agent -- one of the two surfaces has drifted.
    """

    def test_every_mapped_tool_is_an_adr_tool(self):
        adr_tools = {name for name, _description in renderer.mcp_adr_tools()}
        for command, tool in renderer.mcp_tool_mapping():
            with self.subTest(command=command):
                self.assertIn(tool, adr_tools)

    def test_every_adr_tool_has_a_command(self):
        mapped = {tool for _command, tool in renderer.mcp_tool_mapping()}
        for name, _description in renderer.mcp_adr_tools():
            with self.subTest(tool=name):
                self.assertIn(name, mapped)

    def test_every_mapped_command_exists(self):
        commands = {name for name, _usage, _summary in renderer.commands()}
        for command, _tool in renderer.mcp_tool_mapping():
            with self.subTest(command=command):
                self.assertIn(command, commands)


class DocumentedFlagKeyTest(unittest.TestCase):
    """A flag the documentation shows must name a tool that exists.

    An operator switches a tool off by naming it. A flag naming a tool that does not
    exist matches nothing, and nothing tells the operator so: the tool stays exposed
    and the operator believes it is off.
    """

    DOCUMENTED_SOURCES = (
        'openspec/specs/agent-toolbox-surface/spec.md',
        'docs/architecture/mcp-server.md',
    )

    def _documented_keys(self) -> list[tuple[str, str]]:
        found: list[tuple[str, str]] = []
        for relative in self.DOCUMENTED_SOURCES:
            path = ROOT / relative
            if not path.is_file():
                continue
            text = path.read_text(encoding='utf-8')
            for block in re.finditer(r'mcpToolFlags\s*=\s*\{([^}]*)\}', text):
                for key in re.findall(r'"([^"]+)"\s*:', block.group(1)):
                    found.append((relative, key))
        return found

    def test_every_documented_flag_names_a_tool(self):
        declared = {name for _domain, name in renderer.flag_keys()}
        for relative, key in self._documented_keys():
            with self.subTest(document=relative, key=key):
                self.assertIn(key, declared)

    def test_the_documentation_names_at_least_one_flag(self):
        """A check that reads nothing passes for the wrong reason."""
        self.assertTrue(self._documented_keys())

class TargetSetTest(unittest.TestCase):
    """What the generator writes into.

    `renderer.DOCUMENTS` is the generator's entire output set. Shrinking it is the
    quiet failure: the block is written into one document instead of two, and nothing
    says so. These pin the size and the existence so that failure cannot be silent.
    """

    def test_render_targets_two_documents_and_both_exist(self):
        self.assertEqual(len(renderer.DOCUMENTS), 2)
        for document in renderer.DOCUMENTS:
            self.assertTrue(document.is_file(), f'{document} does not exist')

    def test_the_alias_documents_is_the_same_tuple(self):
        """`SKILLS` is the alias other callers use; a copy would drift from it."""
        self.assertIs(renderer.SKILLS, renderer.DOCUMENTS)

    def test_a_target_is_not_needed_because_another_one_matches(self):
        """Both documents are compared independently.

        The failure this guards against is a document drifting while its sibling stays
        correct: a check that compared only the first target would be green.
        """
        expected = renderer.render()
        for document in renderer.DOCUMENTS:
            with self.subTest(document=document.name):
                self.assertEqual(renderer.current_block(document), expected)


if __name__ == '__main__':
    unittest.main(verbosity=2)