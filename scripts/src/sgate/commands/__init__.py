"""sgate.commands — Click command modules, one per command.

Each module exposes a @click.command() decorator. The cli.py module
discovers and registers them via importlib.

The gate commands are gone. A gate is an ordinary script under `scripts/`,
and the two surfaces that run gates — CI and the local loop — run it
directly, by name, in a step of their own. What is left here are the
utilities: the questions about this checkout, the host load, the cost of
the loop.
"""

from __future__ import annotations
