"""Only publish travel topics, never provider text, tool arguments or preliminary answers."""

import re
import time
from typing import Any

from chufala_ai.api.chat import Thinking, Topic

_TOPICS: dict[Topic, str] = {
    "ROUTE": r"路线|线路|行程|顺路|绕路|游览顺序|\b(?:route|itinerary)",
    "TRANSIT": r"交通|换乘|步行|地铁|公交|高铁|打车|自驾|\b(?:transport|transit|subway|walk|train)",
    "TIME": r"时间|小时|分钟|时长|开放时段|闭馆|\b(?:time|schedule|duration|hours|minutes)",
    "BUDGET": r"预算|花费|费用|开销|价格|房价|票价|\b(?:budget|cost|price)",
    "LODGING": r"住宿|酒店|民宿|房型|入住|\b(?:hotel|lodging|accommodation)",
    "SIGHTS": r"景点|景区|风景|名胜|博物馆|\b(?:attraction|sightseeing|museum)",
    "WEATHER": r"天气|气温|降雨|下雨|晴天|气候|\b(?:weather|rain|temperature|forecast)",
    "FOOD": r"餐厅|美食|小吃|用餐|餐饮|\b(?:food|restaurant|meal|dining)",
    "PACKING": r"随身|物品|装备|行李|携带|穿搭|雨伞|雨衣|防晒|\b(?:pack|bring|carry|items)",
    "TICKETS": r"门票|预约|订票|购票|入园|\b(?:ticket|admission|reservation)",
}


class ThinkingSummary:
    """One provider round. Keep just enough overlap for terms split across chunks."""

    def __init__(self):
        self.started: float | None = None
        self.topics: list[Topic] = []
        self.tail = ""
        self.closed = False

    def observe(self, delta: dict[str, Any]) -> Thinking | None:
        if self.closed:
            return None
        text = delta.get("reasoning_content") or delta.get("reasoning") or delta.get("thinking")
        first, count = self.started is None, len(self.topics)
        if isinstance(text, str) and text and count < 3 and (not first or text.strip()):
            if first:
                self.started = time.monotonic()
            self._add_topics(text)
        self.closed = bool(delta.get("content") or delta.get("tool_calls"))
        if self.started is None:
            return None
        if self.closed:
            elapsed = int((time.monotonic() - self.started) * 1000)
            return Thinking(topics=self.topics, elapsedMs=min(elapsed, 300000))
        return Thinking(topics=self.topics) if first or len(self.topics) > count else None

    def _add_topics(self, text: str) -> None:
        window = self.tail + text.lower()
        self.tail = window[-16:]
        matches: list[tuple[int, Topic]] = []
        for topic, pattern in _TOPICS.items():
            if topic not in self.topics and (match := re.search(pattern, window)):
                matches.append((match.start(), topic))
        matches.sort()
        self.topics.extend(topic for _, topic in matches[: 3 - len(self.topics)])
