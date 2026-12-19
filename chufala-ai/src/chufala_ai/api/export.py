import json
from pathlib import Path

from chufala_ai.main import app

if __name__ == "__main__":
    Path("openapi-v1.json").write_text(
        json.dumps(app.openapi(), indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
        newline="\n",
    )
