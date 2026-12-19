import os
from dataclasses import dataclass, field


@dataclass(frozen=True)
class Settings:
    service_token: str = field(repr=False)
    model_key: str = field(repr=False)
    model: str
    timeout: float = 55.0

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            os.getenv("AI_INTERNAL_TOKEN", "").strip(),
            os.getenv("DEEPSEEK_API_KEY", "").strip(),
            os.getenv("AI_SELECTION_MODEL", "").strip(),
        )

    @property
    def ready(self) -> bool:
        return bool(
            self.service_token
            and all("!" <= char <= "~" for char in self.service_token)
            and self.model_key
            and self.model == "deepseek-flash"
        )
