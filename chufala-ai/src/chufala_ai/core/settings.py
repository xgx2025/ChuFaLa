import os
from dataclasses import dataclass, field


@dataclass(frozen=True)
class Settings:
    service_token: str = field(repr=False)
    model_key: str = field(repr=False)
    model: str
    timeout: float = 55.0

    doubao_key: str = field(default="", repr=False)
    qwen_url: str = "http://127.0.0.1:11434/v1/chat/completions"

    knowledge_url: str = ""
    knowledge_catalog: str = ""
    knowledge_token: str = field(default="", repr=False)
    require_owner: bool = False
    budget_graph_enabled: bool = False
    budget_graph_dsn: str = field(default="", repr=False)

    def chat_provider(self, model: str) -> tuple[str, str, str]:
        if model == "qwen":
            return self.qwen_url, "qwen3:0.6b", ""
        if model == "doubao" and self.doubao_key:
            return (
                "https://ark.cn-beijing.volces.com/api/v3/chat/completions",
                "doubao-seed-1-6-flash-250828",
                self.doubao_key,
            )
        if model == "deepseek" and self.ready:
            return "https://api.deepseek.com/v1/chat/completions", self.model, self.model_key
        raise ValueError("model not configured")

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            os.getenv("AI_INTERNAL_TOKEN", "").strip(),
            os.getenv("DEEPSEEK_API_KEY", "").strip(),
            os.getenv("AI_SELECTION_MODEL", "").strip(),
            knowledge_url=os.getenv("AI_KNOWLEDGE_URL", "").strip(),
            knowledge_catalog=os.getenv("AI_KNOWLEDGE_CATALOG", "").strip(),
            knowledge_token=os.getenv("AI_KNOWLEDGE_TOKEN", "").strip(),
            doubao_key=os.getenv("DOUBAO_API_KEY", "").strip(),
            qwen_url=os.getenv("AI_QWEN_CHAT_URL", cls.qwen_url).strip(),
            require_owner=os.getenv("AI_REQUIRE_OWNER", "false").strip().lower() == "true",
            budget_graph_enabled=os.getenv("AI_BUDGET_GRAPH_ENABLED", "").strip().lower() == "true",
            budget_graph_dsn=os.getenv("AI_BUDGET_GRAPH_DSN", "").strip(),
        )

    @property
    def ready(self) -> bool:
        return bool(
            self.service_token
            and all("!" <= char <= "~" for char in self.service_token)
            and self.model_key
            and self.model == "deepseek-flash"
        )
