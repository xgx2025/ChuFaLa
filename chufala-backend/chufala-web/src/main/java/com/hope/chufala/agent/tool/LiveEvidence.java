package com.hope.chufala.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.EnumSet;
import java.util.Set;
import java.util.List;
import java.time.LocalDate;
import java.util.regex.Pattern;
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
    private static final Pattern SINGLE_DAY = Pattern.compile(
            "^(?:请问|请告诉我|帮我查一下|查一下)?([\\p{IsHan}·]{2,12}?)(今天|明天|后天|\\d{4}-\\d{2}-\\d{2}"
                    + "|[一二三四五六七八九十\\d]{1,2}月[一二三四五六七八九十\\d]{1,3}[日号])"
                    + "(?:的|会|有)?(?:天气|下雨|降雨|气温|预报|温度)(?:怎么样|如何|吗|多少度)?[？?。！!]*$");
    private final String requestedCity;
    private final String requestedDay;
    private final boolean missingCity;

    public LiveEvidence(String question, boolean selectedTrip) {
        this(question, selectedTrip, false);
    }

    public LiveEvidence(String question, boolean selectedTrip, boolean hasContext) {
        String q = question.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", "");
        missingCity = !selectedTrip && !hasContext && q.matches(
                "(?:请问)?(?:今天|明天|后天)?(?:的|会)?(?:天气|气温|下雨|降雨|温度)(?:怎么样|如何|吗|多少度)?[？?。！!]*");
        var forecast = SINGLE_DAY.matcher(q);
        boolean single = forecast.matches();
        requestedCity = single ? forecast.group(1).replaceFirst("市$", "") : null;
        requestedDay = single ? forecast.group(2) : null;
        boolean snapshot = selectedTrip && q.matches(".*(旧行程|原行程|行程里|行程中|当时|原来|快照).*")
                && !q.matches(".*(实时|现在|最新|今天|明天|当前).*");
        if (!snapshot && q.matches(".*(天气|气温|气象|预报|下雨|降雨|温度|weather|forecast|temperature).*")) required.add(Fact.WEATHER);
        if (!snapshot && q.matches(".*(价格|房价|票价|多少钱|几块钱|怎么收费|实时报价|price|howmuch).*")) required.add(Fact.PRICE);
        if (q.matches(".*(余房|库存|几间房|剩几间|还有房|空房|余票|有房吗|空余房间|售罄|availability|stock).*")) required.add(Fact.AVAILABILITY);
        if (q.contains("订单") || q.contains("order")) required.add(Fact.ORDER);
    }

    public boolean needsForecast() {
        return required.equals(EnumSet.of(Fact.WEATHER)) && verified.isEmpty();
    }

    private static int number(String value) {
        if (Character.isDigit(value.charAt(0))) return value.matches("\\d+") ? Integer.parseInt(value) : -1;
        String digits = "零一二三四五六七八九";
        int ten = value.indexOf('十');
        if (ten == -1) return digits.indexOf(value);
        if (ten > 1 || value.length() > ten + 2 || value.lastIndexOf('十') != ten) return -1;
        int tens = ten == 0 ? 1 : digits.indexOf(value.charAt(0));
        int units = value.length() == ten + 1 ? 0 : digits.indexOf(value.charAt(ten + 1));
        return tens > 0 && units >= 0 ? tens * 10 + units : -1;
    }

    /** 仅对能确定单一地点、日期的问题缩小证据范围，不让其他地点的成功查询放行。 */
    public boolean acceptsForecast(String city, String date, LocalDate today) {
        if (missingCity) return false;
        if (requestedCity == null) return true;
        if (!requestedCity.equals(city.replaceFirst("市$", ""))) return false;
        if (requestedDay.contains("月")) {
            var parts = requestedDay.substring(0, requestedDay.length() - 1).split("月");
            LocalDate actual = LocalDate.parse(date);
            return actual.getMonthValue() == number(parts[0]) && actual.getDayOfMonth() == number(parts[1]);
        }
        String expected = switch (requestedDay) {
            case "今天" -> today.toString();
            case "明天" -> today.plusDays(1).toString();
            case "后天" -> today.plusDays(2).toString();
            default -> requestedDay;
        };
        return expected.equals(date);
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
        return guard(output, () -> {});
    }

    public Flux<String> guard(Flux<String> output, Runnable onFallback) {
        var attributed = output.concatWith(Flux.defer(() -> credits.isEmpty() ? Flux.empty()
                : Flux.just("\n\n天气来源 · " + String.join(" · ", credits))));
        if (required.isEmpty()) return attributed;
        String fallback = required.contains(Fact.ORDER) ? "没有该订单的可核实信息，请在本人订单页查看。"
                : "暂时无法核实实时信息。请补充城市、日期或具体景点、房型后再试。";
        return attributed.filter(text -> !text.isEmpty() && verified.containsAll(required))
                .switchIfEmpty(Flux.defer(() -> {
                    onFallback.run();
                    return Flux.just(fallback);
                }));
    }
}
