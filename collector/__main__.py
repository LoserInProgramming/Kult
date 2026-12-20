import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import yaml
from .network import Fetcher
from .pipeline import ROOT, collect, export, write
from .model import Catalog, Manifest


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", type=Path, default=ROOT / "config/cities/omsk.yaml")
    parser.add_argument("--state", type=Path, default=Path("state"))
    parser.add_argument("--out", type=Path, default=Path("site"))
    parser.add_argument("--public", action="store_true")
    parser.add_argument("--schemas", action="store_true")
    args = parser.parse_args()
    if args.schemas:
        for name, model in [("catalog", Catalog), ("manifest", Manifest)]:
            schema = model.model_json_schema()
            schema["required"].append("schema_version")
            schema["$schema"] = "https://json-schema.org/draft/2020-12/schema"
            write(
                ROOT / "schemas" / f"{name}.json",
                (json.dumps(schema, indent=2) + "\n").encode(),
            )
        return
    cfg = yaml.safe_load(args.config.read_text())
    path = args.state / (
        cfg["city"]["id"] + ("-public" if args.public else "") + ".json"
    )
    state = json.loads(path.read_text()) if path.exists() else {}
    client = Fetcher(Path(".cache") / "http")
    try:
        catalog = collect(cfg, state, client, datetime.now(timezone.utc), args.public)
        manifest = export(catalog, args.out)
        write(path, json.dumps(state, ensure_ascii=False, sort_keys=True).encode())
        print(manifest.model_dump_json())
    except ValueError as exc:
        raise SystemExit(str(exc)) from exc
    finally:
        client.client.close()
        report = {
            "sources": state.get("reports", []),
            "conflicts": state.get("conflicts", []),
        }
        data = json.dumps(report, ensure_ascii=False, indent=2)
        print(data)
        write(args.state / "report.json", data.encode())


if __name__ == "__main__":
    main()
