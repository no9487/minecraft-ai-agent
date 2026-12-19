#!/usr/bin/env python3
"""Check repository skill YAML syntax and the fields required by SkillRegistry."""

from pathlib import Path
import sys

import yaml


def main() -> int:
    skill_dir = Path(__file__).resolve().parents[1] / "skills"
    files = sorted((*skill_dir.glob("*.yaml"), *skill_dir.glob("*.yml")))
    if not files:
        print("No skill YAML files found", file=sys.stderr)
        return 1

    names: set[str] = set()
    errors: list[str] = []
    for path in files:
        try:
            data = yaml.safe_load(path.read_text(encoding="utf-8"))
            if not isinstance(data, dict):
                raise ValueError("top level must be a mapping")
            name = data.get("name", path.stem)
            if not isinstance(name, str) or not name.strip():
                raise ValueError("name must be a non-empty string")
            if name in names:
                raise ValueError(f"duplicate skill name: {name}")
            names.add(name)
            if not isinstance(data.get("steps"), list):
                raise ValueError("steps must be a list")
            params = data.get("params", {})
            if not isinstance(params, dict):
                raise ValueError("params must be a mapping")
        except Exception as exc:  # include parser errors with the file path
            errors.append(f"{path.relative_to(skill_dir.parent)}: {exc}")

    if errors:
        print("Skill YAML validation failed:", file=sys.stderr)
        print("\n".join(f"- {error}" for error in errors), file=sys.stderr)
        return 1
    print(f"Validated {len(files)} skill YAML files")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
