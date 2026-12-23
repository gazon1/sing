"""sgate.cli — top-level Click CLI entry point."""
from __future__ import annotations

import importlib
import pkgutil
from pathlib import Path

import click

import sgate
from sgate.log import logger


@click.group()
@click.version_option(version=sgate.__version__, prog_name="sgate")
def main():
    """sgate — the utilities of this checkout's toolchain.

    The gate commands are gone: a gate is an ordinary script under
    `scripts/`, and CI and the local loop run it directly, by name, in a
    step of their own. What is left here is what this CLI is for — the
    questions about this checkout, the host load, the cost of the loop.
    """
    pass


# Lazy-load all command modules from sgate/commands/ and register them.
def _register_gate_commands():
    """Discover and register every <name>.py command module as a Click subcommand."""
    commands_pkg = Path(__file__).parent / "commands"
    if not commands_pkg.is_dir():
        return

    for _finder, module_name, _ispkg in pkgutil.iter_modules([str(commands_pkg)]):
        if module_name in ("base",):
            continue
        if module_name.startswith("_"):
            continue

        try:
            importlib.import_module(f"sgate.commands.{module_name}")
            logger.debug(f"loaded sgate.commands.{module_name}")
        except Exception:
            import traceback
            logger.error(
                f"failed to load sgate.commands.{module_name}: {traceback.format_exc()}"
            )


_register_gate_commands()
