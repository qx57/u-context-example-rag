#!/usr/bin/env python3
"""Generate the repository documentation and agent files from project/."""

import argparse
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]


def generated_files():
    yield Path("AGENTS.md"), Path("project/AGENTS.md")
    yield Path("README.md"), Path("project/docs/README.md")
    for name in ("architecture.md", "mcp-tools.md", "testing.md"):
        yield Path("docs", name), Path("project/docs", name)
    for name in ("plan-and-develop", "test-rag", "sync-project-docs"):
        source = Path("project", "skills", name, "SKILL.md")
        for directory in (".agents", ".claude"):
            yield Path(directory, "skills", name, "SKILL.md"), source


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="report stale files without editing")
    options = parser.parse_args()

    expected = {Path("CLAUDE.md"): b"@AGENTS.md\n"}
    for destination, source in generated_files():
        # Preserve YAML front matter for SKILL.md and keep copies identical.
        expected[destination] = (ROOT / source).read_bytes()

    stale = []
    for destination, content in expected.items():
        path = ROOT / destination
        if path.is_file() and path.read_bytes() == content:
            continue
        if options.check:
            stale.append(destination.as_posix())
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
            print(f"Updated {destination.as_posix()}")

    if stale:
        print("Run python3 scripts/sync_project_files.py to update:")
        print("\n".join(stale))
    return int(bool(stale))


if __name__ == "__main__":
    raise SystemExit(main())
