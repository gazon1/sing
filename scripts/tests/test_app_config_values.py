"""Tests for `scripts/app-config-values.py` — the value channel of the Pkl configuration.

The channel turns two files into a third: the generated TYPES of the
configuration, and the evaluated VALUES of it, become the Kotlin the
application reads. It is the one place where a value can be lost or changed
on the way, so the properties asserted here are about that:

* a scalar becomes a constant, and the constant carries the evaluated value;
* an ABSENT optional value stays absent — the channel does not invent a
  default for it, and it does not turn it into an empty string;
* a required value that the evaluation did not produce is refused, because a
  channel that invents one is a channel that lies;
* a value the channel cannot carry without guessing — a collection, a
  mapping, an enum — is refused, and the message names the property;
* the same types and the same values always produce the same Kotlin: the
  output is a function of its inputs, and nothing else.
"""

import importlib.util
import json
import pathlib
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent

_spec = importlib.util.spec_from_file_location(
    "app_config_values", SCRIPTS / "app-config-values.py"
)
channel = importlib.util.module_from_spec(_spec)
sys.modules["app_config_values"] = channel
_spec.loader.exec_module(channel)


TYPES = """package com.singularity.todo.core.config

data class AppConfig(
  val llm: Llm
) {
  data class Llm(
    val defaultModelId: String,
    val openAiBaseUrl: String,
    val customBaseUrl: String?
  )
}
"""


class ChannelTest(unittest.TestCase):
    """What the channel carries, and what it refuses."""

    def _render(self, types: str, values: dict) -> str:
        schema = channel.build_schema(
            [(pathlib.Path("types.kt"), types)], "AppConfig"
        )
        return channel.render(schema, values)

    def test_a_scalar_becomes_a_constant_that_carries_the_value(self):
        source = self._render(
            TYPES,
            {
                "llm": {
                    "defaultModelId": "gpt-4o-mini",
                    "openAiBaseUrl": "https://api.openai.com/v1",
                }
            },
        )

        self.assertIn('public const val LLM_DEFAULT_MODEL_ID: String = "gpt-4o-mini"', source)
        self.assertIn(
            'public const val LLM_OPEN_AI_BASE_URL: String = "https://api.openai.com/v1"',
            source,
        )

    def test_an_absent_optional_value_stays_absent(self):
        source = self._render(
            TYPES,
            {
                "llm": {
                    "defaultModelId": "gpt-4o-mini",
                    "openAiBaseUrl": "https://api.openai.com/v1",
                }
            },
        )

        self.assertIn('public val LLM_CUSTOM_BASE_URL: String? = null', source)
        self.assertIn("customBaseUrl = LLM_CUSTOM_BASE_URL", source)
        self.assertNotIn('LLM_CUSTOM_BASE_URL: String? = ""', source)

    def test_a_missing_required_value_is_refused(self):
        with self.assertRaises(channel.ChannelError) as failure:
            self._render(TYPES, {"llm": {"openAiBaseUrl": "https://api.openai.com/v1"}})

        self.assertIn("defaultModelId", str(failure.exception))
        self.assertIn("refuses to invent one", str(failure.exception))

    def test_a_value_the_channel_cannot_carry_is_refused_by_name(self):
        types = TYPES.replace(
            "val customBaseUrl: String?", "val endpoints: List<String>"
        )
        with self.assertRaises(channel.ChannelError) as failure:
            self._render(
                types,
                {
                    "llm": {
                        "defaultModelId": "gpt-4o-mini",
                        "openAiBaseUrl": "https://api.openai.com/v1",
                        "endpoints": ["https://api.openai.com/v1"],
                    }
                },
            )

        self.assertIn("endpoints", str(failure.exception))

    def test_the_same_inputs_produce_the_same_kotlin(self):
        values = {
            "llm": {
                "defaultModelId": "gpt-4o-mini",
                "openAiBaseUrl": "https://api.openai.com/v1",
            }
        }

        self.assertEqual(self._render(TYPES, values), self._render(TYPES, values))

    def test_a_missing_root_class_is_refused(self):
        with self.assertRaises(channel.ChannelError) as failure:
            channel.build_schema([(pathlib.Path("types.kt"), TYPES)], "Config")

        self.assertIn("AppConfig", str(failure.exception))

    def test_a_generation_leaves_no_kotlin_of_a_previous_one_behind(self):
        # The value channel writes one file into the output directory. A
        # generation that writes over what is there leaves the Kotlin of the
        # previous generation behind: the Kotlin of a class that was removed
        # still compiles, and the Kotlin of a package that was renamed still
        # says what the configuration said before.
        with tempfile.TemporaryDirectory() as temporary:
            output = pathlib.Path(temporary) / "values"
            source = self._render(
                TYPES,
                {
                    "llm": {
                        "defaultModelId": "gpt-4o-mini",
                        "openAiBaseUrl": "https://api.openai.com/v1",
                    }
                },
            )

            published = channel.publish(source, output, "com.singularity.todo.core.config")
            self.assertTrue(published.is_file())

            # What a previous generation left behind.
            (output / "Stale.kt").write_text("class Stale", encoding="utf-8")
            stale_package = output / "com" / "example" / "old"
            stale_package.mkdir(parents=True)
            (stale_package / "Old.kt").write_text("class Old", encoding="utf-8")

            channel.publish(source, output, "com.singularity.todo.core.config")

            self.assertFalse(
                (output / "Stale.kt").exists(),
                "the Kotlin of a previous generation survived - a declaration that was "
                "removed leaves Kotlin that still compiles",
            )
            self.assertFalse(
                (output / "com" / "example").exists(),
                "the package of a previous generation survived - a renamed package "
                "leaves Kotlin behind",
            )
            self.assertTrue(published.is_file())

    def test_a_renamed_package_leaves_no_kotlin_of_the_old_one_behind(self):
        with tempfile.TemporaryDirectory() as temporary:
            output = pathlib.Path(temporary) / "values"
            source = self._render(
                TYPES,
                {
                    "llm": {
                        "defaultModelId": "gpt-4o-mini",
                        "openAiBaseUrl": "https://api.openai.com/v1",
                    }
                },
            )

            channel.publish(source, output, "com.singularity.todo.core.config")
            channel.publish(source, output, "com.example.other")

            self.assertFalse(
                (output / "com" / "singularity").exists(),
                "the package of the previous generation survived - a renamed package "
                "leaves Kotlin behind",
            )
            self.assertTrue(
                (output / "com" / "example" / "other" / "AppConfigValues.kt").is_file()
            )

    def test_an_imported_module_is_carried_by_its_own_class(self):
        # The imported module is a class of its OWN file, so the reference to
        # it is the class itself and not a member of the root class.
        types = """package com.singularity.todo.core.config

data class AppConfig(
  val llm: Llm
)
"""
        imported = """package com.singularity.todo.core.config

data class Llm(
  val defaultModelId: String
)
"""
        schema = channel.build_schema(
            [
                (pathlib.Path("AppConfig.kt"), types),
                (pathlib.Path("Llm.kt"), imported),
            ],
            "AppConfig",
        )
        source = channel.render(schema, {"llm": {"defaultModelId": "gpt-4o-mini"}})

        self.assertIn('public const val LLM_DEFAULT_MODEL_ID: String = "gpt-4o-mini"', source)
        self.assertIn("llm = Llm(", source)
        self.assertNotIn("AppConfig.Llm(", source)


NESTED_TYPES = """package com.singularity.todo.core.config

data class AppConfig(
  val llm: Llm,
  val optionalLlm: Llm?
) {
  data class Llm(
    val defaultModelId: String,
    val optional: Llm?
  )
}
"""


class NestedObjectTest(unittest.TestCase):
    """A nested object, and the absence of one.

    An optional nested property that the evaluation left out is NULL: the
    module declares no value for it, and an empty object is a value the
    channel invented. A required nested property that is missing is refused,
    and a value of another shape is refused by name — the channel does not
    turn a string into an empty object.
    """

    def _render(self, values: dict) -> str:
        schema = channel.build_schema(
            [(pathlib.Path("types.kt"), NESTED_TYPES)], "AppConfig"
        )
        return channel.render(schema, values)

    def test_a_required_nested_object_becomes_an_instance(self):
        source = self._render({"llm": {"defaultModelId": "gpt-4o-mini"}})

        self.assertIn("llm = AppConfig.Llm(", source)
        self.assertIn('public const val LLM_DEFAULT_MODEL_ID: String = "gpt-4o-mini"', source)

    def test_a_required_nested_object_without_a_value_is_refused(self):
        with self.assertRaises(channel.ChannelError) as failure:
            self._render({})

        self.assertIn("llm", str(failure.exception))
        self.assertIn("refuses to invent one", str(failure.exception))

    def test_an_optional_nested_object_without_a_value_is_null(self):
        source = self._render({"llm": {"defaultModelId": "gpt-4o-mini"}})

        self.assertIn("optionalLlm = null", source)
        self.assertNotIn("optionalLlm = AppConfig.Llm(", source)

    def test_an_optional_nested_object_with_an_explicit_null_is_null(self):
        source = self._render(
            {
                "llm": {"defaultModelId": "gpt-4o-mini"},
                "optionalLlm": None,
            }
        )

        self.assertIn("optionalLlm = null", source)

    def test_an_optional_nested_object_with_a_value_is_an_instance(self):
        source = self._render(
            {
                "llm": {"defaultModelId": "gpt-4o-mini"},
                "optionalLlm": {"defaultModelId": "gpt-4o"},
            }
        )

        self.assertIn("optionalLlm = AppConfig.Llm(", source)
        self.assertNotIn("optionalLlm = null", source)

    def test_an_optional_nested_object_of_another_shape_is_refused(self):
        with self.assertRaises(channel.ChannelError) as failure:
            self._render(
                {
                    "llm": {"defaultModelId": "gpt-4o-mini"},
                    "optionalLlm": "not an object",
                }
            )

        self.assertIn("optionalLlm", str(failure.exception))

    def test_a_nested_optional_object_without_a_value_is_null(self):
        source = self._render(
            {"llm": {"defaultModelId": "gpt-4o-mini", "optional": None}}
        )

        self.assertIn("optional = null", source)

    def test_a_nested_optional_object_of_another_shape_is_refused_by_path(self):
        with self.assertRaises(channel.ChannelError) as failure:
            self._render(
                {
                    "llm": {"defaultModelId": "gpt-4o-mini", "optional": "not an object"}
                }
            )

        self.assertIn("llm.optional", str(failure.exception))


COLLIDING_TYPES = """package com.singularity.todo.core.config

data class AppConfig(
  val foo: Foo,
  val fooBar: Bar?
) {
  data class Foo(
    val barBaz: String
  )
  data class Bar(
    val baz: String
  )
}
"""


class ConstantNameTest(unittest.TestCase):
    """The name of a constant, and the paths that want the same one.

    The name of a constant is derived from the path of the property that
    holds the value: `foo.barBaz` and `fooBar.baz` both say
    `FOO_BAR_BAZ`. Two different properties that want the same name are a
    channel that would silently lose one of the two values — and the
    ambiguity is not fixed by a suffix, because a suffix hides it.
    """

    def _render(self, values: dict) -> str:
        schema = channel.build_schema(
            [(pathlib.Path("types.kt"), COLLIDING_TYPES)], "AppConfig"
        )
        return channel.render(schema, values)

    def test_two_paths_that_name_the_same_constant_are_refused(self):
        with self.assertRaises(channel.ChannelError):
            self._render({"foo": {"barBaz": "one"}, "fooBar": {"baz": "two"}})

    def test_the_diagnostic_names_both_paths_and_the_constant(self):
        with self.assertRaises(channel.ChannelError) as failure:
            self._render({"foo": {"barBaz": "one"}, "fooBar": {"baz": "two"}})

        message = str(failure.exception)
        self.assertIn("foo.barBaz", message)
        self.assertIn("fooBar.baz", message)
        self.assertIn("FOO_BAR_BAZ", message)

    def test_the_same_path_with_the_same_value_is_not_a_collision(self):
        # The same property rendered twice is the same value under the same
        # name: that is not a collision, and it is not refused.
        schema = channel.build_schema(
            [(pathlib.Path("types.kt"), TYPES)], "AppConfig"
        )
        source = channel.render(
            schema,
            {"llm": {"defaultModelId": "gpt-4o-mini", "openAiBaseUrl": "https://x"}},
        )

        self.assertIn('public const val LLM_DEFAULT_MODEL_ID: String = "gpt-4o-mini"', source)

    def test_unique_nested_properties_keep_their_own_constants(self):
        source = self._render({"foo": {"barBaz": "one"}})

        self.assertIn('public const val FOO_BAR_BAZ: String = "one"', source)

    def test_the_same_inputs_produce_the_same_kotlin(self):
        values = {"foo": {"barBaz": "one"}, "fooBar": {"baz": "two"}}

        with self.assertRaises(channel.ChannelError) as first:
            self._render(values)
        with self.assertRaises(channel.ChannelError) as second:
            self._render(values)

        self.assertEqual(str(first.exception), str(second.exception))


class CommandTest(unittest.TestCase):
    """What the channel writes, and where."""

    def test_the_kotlin_lands_in_the_package_of_the_generated_types(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            types_dir = root / "types"
            types_dir.mkdir()
            (types_dir / "AppConfig.kt").write_text(TYPES, encoding="utf-8")
            values = root / "AppConfig.json"
            values.write_text(
                json.dumps(
                    {
                        "llm": {
                            "defaultModelId": "gpt-4o-mini",
                            "openAiBaseUrl": "https://api.openai.com/v1",
                        }
                    }
                ),
                encoding="utf-8",
            )
            output = root / "values"

            code = channel.main(
                [
                    "--types",
                    str(types_dir),
                    "--values",
                    str(values),
                    "--root-class",
                    "AppConfig",
                    "--output-dir",
                    str(output),
                ]
            )

            self.assertEqual(code, 0)
            written = output / "com" / "singularity" / "todo" / "core" / "config" / "AppConfigValues.kt"
            self.assertTrue(written.is_file())
            self.assertIn("gpt-4o-mini", written.read_text(encoding="utf-8"))

    def test_a_broken_input_fails_the_build(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            types_dir = root / "types"
            types_dir.mkdir()
            (types_dir / "AppConfig.kt").write_text(TYPES, encoding="utf-8")
            values = root / "AppConfig.json"
            values.write_text("{ not json", encoding="utf-8")

            code = channel.main(
                [
                    "--types",
                    str(types_dir),
                    "--values",
                    str(values),
                    "--root-class",
                    "AppConfig",
                    "--output-dir",
                    str(root / "values"),
                ]
            )

            self.assertEqual(code, 1)


if __name__ == "__main__":
    unittest.main()
