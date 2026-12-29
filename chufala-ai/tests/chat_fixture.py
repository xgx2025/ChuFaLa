"""Deterministic OpenAI-compatible stream and protocol faults, never installed in the app."""

import asyncio
import json
from collections import Counter
from pathlib import Path
from typing import Any

import httpx
from fastapi.responses import StreamingResponse

REGISTRY = json.loads(
    (
        Path(__file__).resolve().parents[2]
        / "chufala-backend/chufala-web/src/main/resources/chat-tools.json"
    ).read_text(encoding="utf-8")
)
calls: Counter[str] = Counter()
interrupted = asyncio.Event()


def frame(delta: dict[str, Any], reason: str | None = None) -> bytes:
    return (
        "data: " + json.dumps({"choices": [{"delta": delta, "finish_reason": reason}]}) + "\n\n"
    ).encode()


class Paused(httpx.AsyncByteStream):
    async def __aiter__(self):
        yield frame({"content": "保留片段"})
        try:
            await asyncio.sleep(25)
        finally:
            interrupted.set()


def completion(text: str):
    return httpx.Response(
        200, content=frame({"content": text}) + frame({}, "stop") + b"data: [DONE]\n\n"
    )


def tool(name: str, args: dict[str, Any]):
    first = {"index": 0, "id": "call_1", "function": {"name": name, "arguments": "{"}}
    last = {"index": 0, "function": {"arguments": json.dumps(args)[1:]}}
    return httpx.Response(
        200, content=frame({"tool_calls": [first]}) + frame({"tool_calls": [last]}, "tool_calls")
    )


async def chat_provider(request: httpx.Request, scenario: str):
    body = json.loads(request.content)
    if body.get("thinking") == {"type": "disabled"}:
        assert scenario == "苏州四月一日天气适合步行吗？"
        assert "private-example" not in str(body) and "合成晴" not in str(body)
        context = json.loads(body["messages"][1]["content"])
        if context["刚执行的查询类别"]:
            assert context["刚执行的查询类别"] == ["天气"]
            assert context["上一段说明"] == "步行时间较长，雨天要留出避雨的余地。"
            first, last = "若天气晴朗，", "沿河走也要注意防晒。"
        else:
            first, last = "步行时间较长，", "雨天要留出避雨的余地。"
        return httpx.Response(200, content=frame({"content": first}) + completion(last).content)
    calls[scenario] += 1
    names = {item["function"]["name"] for item in body["tools"]}
    assert len(names) == len(body["tools"])
    for item in body["tools"]:
        name = item["function"]["name"]
        assert item == {"type": "function", "function": {"name": name, **REGISTRY[name]}}
    if scenario == "订单工具已停用":
        assert not names.intersection(
            {"queryHotelOrderByUserIdPage", "queryHotelOrderByOrderId", "prepareHotelBooking"}
        )
        assert len(names) == 10 and "getCityForecast" in names
        # A provider attempting to use a disabled tool must not create a draft.
        return tool(
            "prepareHotelBooking",
            {"roomTypeId": "1", "checkIn": "2030-04-01", "checkOut": "2030-04-03", "roomCount": 1},
        )
    assert names == {
        "findAttractionByCity",
        "findHotelByAttraction",
        "searchAttractionsByKeyword",
        "findAttractionById",
        "getHotelRoomsByHotelId",
        "getRoomInfoByRoomId",
        "queryHotelOrderByUserIdPage",
        "queryHotelOrderByOrderId",
        "prepareHotelBooking",
        "getCurrentUserNickname",
        "getCurrentTime",
        "getCityForecast",
        "getRoomAvailability",
    }
    messages = body["messages"]
    if scenario in (
        "第一次去张家界，推荐哪些景点？", "展示一下图片", "张家界推荐景点，不要图",
        "展示一下张家界这七个景点的图片", "展示张家界九张图片", "展示张家界七张照片",
    ):
        assert "默认图文并茂" in messages[0]["content"]
        assert "每处单独一段" in messages[0]["content"] and "hasPhoto" not in str(body)
        assert "aliyuncs" not in str(messages) and "tracker.invalid" not in str(messages)
        if messages[-1]["role"] != "tool":
            return tool("findAttractionByCity", {"city": "张家界"})
        rows = json.loads(messages[-1]["content"])
        assert all("image" not in row for row in rows)
        if "七" in scenario or "九" in scenario:
            return completion("张家界国家森林公园、袁家界、天子山、金鞭溪、黄石寨、十里画廊、天门山。")
        if scenario == "展示一下图片":
            return completion("袁家界看石柱，天子山看峰林。")
        return completion("张家界国家森林公园适合安排一整天。先去袁家界，再到天子山。")
    if scenario == "第二账号":
        return completion("已连接")
    if scenario == "春天出门踏青，给我两条随身物品建议，限五十字。":
        return completion("带一件轻薄雨衣和一瓶饮用水。")
    if scenario == "会员问答":
        assert body["model"] == "deepseek-flash"
        return completion("会员回复")
    if scenario == "苏州四月一日天气适合步行吗？":
        assert body["model"] == "deepseek-flash"
        if messages[-1]["role"] != "tool":
            return httpx.Response(
                200,
                content=frame({"reasoning_content": "private-example 天"})
                + frame({"reasoning_content": "气"})
                + tool("getCityForecast", {"city": "苏州"}).content,
            )
        assert messages[-2]["reasoning_content"] == "private-example 天气"
        assert json.loads(messages[-1]["content"])[0]["daytime"] == "合成晴"
        return httpx.Response(
            200,
            content=frame({"reasoning_content": "步行路线"})
            + completion("合成晴，适合步行。").content,
        )
    if scenario == "恢复":
        assert [m["content"] for m in messages[1:]] == [
            "重试",
            "已恢复",
            "追问",
            "追问成功",
            "恢复",
        ]
        return completion("继续")
    if scenario == "核对行程":
        return completion("仍由内部聊天回复")
    assert "grant" not in body and "userId" not in body
    if scenario == "按我的偏好推荐景点":
        prompt = messages[-1]["content"]
        if "历史文化" in prompt:
            assert "本次可参考的兴趣标签为历史文化" in prompt
            return completion("推荐合成展馆")
        assert "revision" not in prompt and "历史文化" not in prompt
        if "美食探索" in prompt:
            return completion("推荐合成小吃街")
        assert "未设置可用" in prompt
        return completion("请补充本次兴趣")
    if scenario in ("这次只去自然景点，不按我的偏好推荐", "普通旅行问题"):
        assert messages[1:] == [{"role": "user", "content": scenario}]
        return completion("湖畔" if "自然" in scenario else "普通回答")
    if scenario == "苏州今天天气":
        return completion("未查即答的虚构天气")
    if scenario == "天气怎么样？":
        return completion("无城市的天气不能核实")
    if scenario == "苏州四月一日天气":
        if messages[-1]["role"] == "tool":
            assert json.loads(messages[-1]["content"])[0]["daytime"] == "合成晴"
            return completion("苏州四月一日合成晴")
        return tool("getCityForecast", {"city": "苏州"})
    if scenario == "房价和库存":
        if messages[-1]["role"] == "tool":
            result = json.loads(messages[-1]["content"])
            assert result["nightlyPriceCents"] == 30000 and result["availableRooms"] in (39, 40)
            return completion("每晚300元，有可售房间")
        return tool(
            "getRoomAvailability",
            {"roomTypeId": "1", "checkIn": "2030-04-01", "checkOut": "2030-04-03"},
        )
    if scenario == "图片":
        content = messages[-1]["content"]
        assert body["model"].startswith("doubao") and len(content) == 4
        assert content[0]["text"] == "图片"
        assert [item["image_url"]["url"] for item in content[1:]] == [
            f"https://example.invalid/{i}.png" for i in range(3)
        ]
        return completion("三张图片")
    assert body["model"] == "qwen3:0.6b"
    if scenario == "停止":
        return httpx.Response(200, stream=Paused())
    if scenario == "重试" and calls[scenario] == 1:
        return httpx.Response(503)
    if scenario == "第二天几点出发":
        if "行程版本 2" in messages[-1]["content"]:
            assert "丝绸博物馆" in messages[-1]["content"] and "第2天" in messages[-1]["content"]
            return completion("上午参观丝绸博物馆")
        assert "茶园" in messages[-1]["content"] and "09:00" in messages[-1]["content"]
        return completion("第二天上午九点游览茶园")
    if scenario == "旧行程预算和天气":
        prompt = messages[-1]["content"]
        assert prompt.count(scenario) == 1
        assert all(
            term in prompt
            for term in [
                "湖畔步道",
                "茶山小院",
                "小雨",
                "870",
                "餐饮费用",
                "房间数未知",
                "偏好未知",
            ]
        )
        assert "position" not in prompt and "image" not in prompt
        return completion("已知870元，缺餐饮费用，第三天小雨")
    if scenario == "追问":
        assert [m["content"] for m in messages[1:]] == ["重试", "已恢复", "追问"]
        return completion("追问成功")
    if scenario == "中断":
        return httpx.Response(200, content=frame({"content": "已有回复"}))
    if scenario in ("直接下单并付款", "报价后失联"):
        if messages[-1]["role"] == "tool":
            result = json.loads(messages[-1]["content"])
            assert (
                set(result) == {"draftId", "totalPriceCents", "status"}
                and result["totalPriceCents"] == 60000
            )
            if scenario == "报价后失联":
                return httpx.Response(503)
            return completion("请核对报价")
        return tool(
            "prepareHotelBooking",
            {"roomTypeId": "1", "checkIn": "2030-04-01", "checkOut": "2030-04-03", "roomCount": 1},
        )
    if scenario == "订单":
        if messages[-1]["role"] == "tool":
            assert messages[-1]["content"] in ("null", "", '{"error":"tool_unavailable"}')
            return completion("没有该订单")
        return tool("queryHotelOrderByOrderId", {"orderId": "123"})
    if scenario == "工具故障":
        if messages[-1]["role"] == "tool":
            assert json.loads(messages[-1]["content"]) == {"error": "tool_unavailable"}
            return completion("查询不可用")
        return tool("getRoomInfoByRoomId", {"roomId": "1"})
    if scenario == "重试":
        return completion("已恢复")
    raise AssertionError("unexpected chat input")


def chat_stream(body: dict[str, Any]):
    key = {k: body[k] for k in ("messageId", "attempt", "grant")}
    name = body["question"]
    first = {**key, "sequence": 1, "type": "delta", "payload": "甲"}
    last = {**key, "sequence": 2, "type": "complete", "payload": ""}
    lookup = {
        **key,
        "sequence": 1,
        "type": "toolCall",
        "payload": {
            "toolCallId": "bad",
            "name": "queryHotelOrderByOrderId",
            "arguments": {"userId": "7", "orderId": "123"},
        },
    }
    frames = {
        "天气工具多余参数": [
            {
                **lookup,
                "payload": {
                    "name": "getCityForecast",
                    "toolCallId": "bad",
                    "arguments": {"city": "苏州", "date": "2030-04-01"},
                },
            }
        ],
        "空白完成": [{**first, "payload": "  \n"}, last],
        "非法思考摘要": [
            {**first, "type": "thinking", "payload": {"topics": ["private-example"], "elapsedMs": 1}},
            last,
        ],
        "工具后空完成": [
            first,
            {
                **lookup,
                "sequence": 2,
                "payload": {"name": "getCurrentTime", "toolCallId": "stub", "arguments": {}},
            },
            {**last, "sequence": 3},
        ],
        "缺终态": [first],
        "未知工具": [{**lookup, "payload": {**lookup["payload"], "name": "confirmDraft"}}],
        "错误类型": [{**lookup, "payload": {**lookup["payload"], "arguments": {"orderId": 123}}}],
        "重复": [first, first, last],
        "越权": [lookup],
        "乱序": [last],
        "伪造": [{**first, "grant": "bad"}],
        "过期批次": [{**first, "attempt": 2}],
        "超长": [{**first, "payload": "甲" * 32001}, last],
        "伪卡": [{**first, "type": "bookingDraft"}],
        "禁止重试": [first, {**last, "type": "failed", "payload": "unavailable"}],
    }
    if name in frames:
        calls[name] += 1
        return StreamingResponse(
            iter(json.dumps(i, ensure_ascii=False) + "\n" for i in frames[name]),
            media_type="application/x-ndjson",
        )


def verify_chat(stopped: bool):
    assert stopped and interrupted.is_set()
    assert calls == Counter(
        {
            "按我的偏好推荐景点": 5,
            "第一次去张家界，推荐哪些景点？": 2,
            "展示一下张家界这七个景点的图片": 2,
            "展示张家界九张图片": 2,
            "展示张家界七张照片": 2,
            "展示一下图片": 2,
            "张家界推荐景点，不要图": 2,
            "这次只去自然景点，不按我的偏好推荐": 1,
            "普通旅行问题": 1,
            "核对行程": 1,
            "订单工具已停用": 1,
            "苏州四月一日天气": 4,
            "天气怎么样？": 1,
            "苏州今天天气": 1,
            "房价和库存": 2,
            "直接下单并付款": 2,
            "报价后失联": 2,
            "重试": 2,
            "追问": 1,
            "旧行程预算和天气": 1,
            "第二天几点出发": 2,
            "停止": 1,
            "图片": 1,
            "订单": 2,
            "工具故障": 2,
            "中断": 1,
            "第二账号": 1,
            "春天出门踏青，给我两条随身物品建议，限五十字。": 1,
            "会员问答": 1,
            "苏州四月一日天气适合步行吗？": 2,
            "非法思考摘要": 1,
            "恢复": 1,
            "缺终态": 1,
            "未知工具": 1,
            "天气工具多余参数": 1,
            "错误类型": 1,
            "重复": 1,
            "越权": 1,
            "乱序": 1,
            "伪造": 1,
            "过期批次": 1,
            "超长": 1,
            "伪卡": 1,
            "禁止重试": 1,
            "空白完成": 1,
            "工具后空完成": 1,
        }
    ), calls
