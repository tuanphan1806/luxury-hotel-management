"""Print a local Compose override for the Render Free memory regression check."""
import json
import re
from pathlib import Path


def memory_override(blueprint):
    # Only plain, explicitly listed runtime settings may enter the QA environment.
    # Reject ambiguous or missing entries instead of silently using Docker defaults.
    runtime = {}
    for key in (
        "JAVA_TOOL_OPTIONS",
        "MALLOC_ARENA_MAX",
        "SPRING_DATA_JPA_REPOSITORIES_BOOTSTRAP_MODE",
        "SPRING_DATASOURCE_HIKARI_IDLE_TIMEOUT",
        "DB_POOL_MAX_SIZE",
        "DB_POOL_MIN_IDLE",
        "DB_KEEPALIVE_TIME_MS",
        "SEPAY_RECONCILIATION_ENABLED",
    ):
        values = re.findall(
            rf"(?m)^ +\- key: {key} *\n(?: +#[^\n]*\n)* +value: ([^\n#]+)$", blueprint,
        )
        if len(values) != 1 or "$" in values[0]:
            raise ValueError(f"Expected one literal value for {key}")
        runtime[key] = values[0].strip().strip("\"'")
    if runtime["SEPAY_RECONCILIATION_ENABLED"] != "false":
        raise ValueError("QA requires reconciliation to be disabled")
    return {"services": {"backend": {
        "mem_limit": "512m",
        "memswap_limit": "512m",
        "cpus": 1.0,
        "environment": runtime,
    }}}


if __name__ == "__main__":
    manifest = Path(__file__).resolve().parents[1] / "render.yaml"
    print(json.dumps(memory_override(manifest.read_text(encoding="utf-8"))))
