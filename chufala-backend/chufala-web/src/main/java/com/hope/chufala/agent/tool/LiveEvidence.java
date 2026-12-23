package com.hope.chufala.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.EnumSet;
import java.util.Set;
import java.util.List;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Flux;

/** 对可识别的实时查询，在本轮对应工具成功前不发布模型的猜测。 */
public final class LiveEvidence {
    private enum Fact { WEATHER, PRICE, ORDER, AVAILABILITY }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Set<Fact> required = EnumSet.noneOf(Fact.class);
    private final Set<String> credits = new CopyOnWriteArraySet<>();
    private final Set<Fact> verified = ConcurrentHashMap.newKeySet();

    public LiveEvidence(String question, boolean selectedTrip) {
        String q = question.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", "");
        boolean snapshot = selectedTrip && q.matches(".*(旧行程|原行程|行程里|行程中|当时|原来|快照).*")
                && !q.matches(".*(实时|现在|最新|今天|明天|当前).*");
        if (!snapshot && q.matches(".*(天气|气温|气象|预报|下雨|降雨|温度|weather|forecast|temperature).*")) required.add(Fact.WEATHER);
        if (!snapshot && q.matches(".*(价格|房价|票价|多少钱|几块钱|怎么收费|实时报价|price|howmuch).*")) required.add(Fact.PRICE);
        if (q.matches(".*(余房|库存|几间房|剩几间|还有房|空房|余票|有房吗|空余房间|售罄|availability|stock).*")) required.add(Fact.AVAILABILITY);
        if (q.contains("订单") || q.contains("order")) required.add(Fact.ORDER);
    }

    public void observe(String name, String result) {
        if (required.isEmpty() || result == null) return;
        try {
            JsonNode data = JSON.readTree(result);
            if (data == null || data.isNull() || data.has("error")) return;
            switch (name) {
                case "getCityForecast" -> {
                    if (data.isArray() && !data.isEmpty()) verified.add(Fact.WEATHER);
                }
                case "queryHotelOrderByOrderId", "queryHotelOrderByUserIdPage" -> {
                    if (data.hasNonNull("orderId") || !data.path("orders").isEmpty()) verified.add(Fact.ORDER);
                }
                case "getRoomAvailability" -> {
                    if (data.hasNonNull("availableRooms")) verified.add(Fact.AVAILABILITY);
                    if (data.hasNonNull("nightlyPriceCents")) verified.add(Fact.PRICE);
                }
                case "prepareHotelBooking" -> {
                    if (data.hasNonNull("totalPrice")) verified.add(Fact.PRICE);
                }
                case "findAttractionByCity", "findAttractionById", "searchAttractionsByKeyword",
                     "findHotelByAttraction", "getHotelRoomsByHotelId", "getRoomInfoByRoomId" -> {
                    if (data.findValues("priceCents").stream().anyMatch(JsonNode::isNumber)) verified.add(Fact.PRICE);
                }
            }
        } catch (java.io.IOException ignored) {
            // 非结构化或空结果不能作为依据。
        }
    }

    public void weatherCredits(List<String> attributions) {
        credits.add("和风天气");
        credits.addAll(attributions);
    }

    public Flux<String> guard(Flux<String> output) {
        var attributed = output.concatWith(Flux.defer(() -> credits.isEmpty() ? Flux.empty()
                : Flux.just("\n\n天气来源 · " + String.join(" · ", credits))));
        if (required.isEmpty()) return attributed;
        String fallback = required.contains(Fact.ORDER) ? "没有该订单的可核实信息，请在本人订单页查看。"
                : "暂时无法核实实时信息。请补充城市、日期或具体景点、房型后再试。";
        return attributed.filter(text -> !text.isEmpty() && verified.containsAll(required))
                .switchIfEmpty(Flux.just(fallback));
    }
}
