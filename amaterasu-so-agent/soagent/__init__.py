"""Amaterasu Security Onion agent."""

import json
import os


def _version():
    try:
        with open(os.path.join(os.path.dirname(__file__), os.pardir, "package.json"), encoding="utf-8") as file:
            return json.load(file)["version"]
    except (OSError, ValueError, KeyError):
        return "unknown"


__version__ = _version()
