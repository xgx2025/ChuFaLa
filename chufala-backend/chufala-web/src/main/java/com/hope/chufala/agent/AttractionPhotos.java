package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.AttractionTools.Place;
import com.hope.chufala.model.vo.AttractionPhotoVO;

import java.util.*;
import java.util.regex.Pattern;

/** 每次回复独立收集授权工具返回的景点。模型只能看到是否有图，不能提供或选择图片地址。 */
final class AttractionPhotos {
    private static final Pattern TEXT_ONLY = Pattern.compile(
            "纯文字|纯文本|(?:仅|只)(?:要|用|看|需|发|给我?|有)?(?:文字|文本)|文字即可|文字就好|"
            + "(?:不要|不需要|不用|不必|不想|(?<!分)别|无需|禁止|取消|去掉|省略|关闭|不|无)"
            + "(?:再|给我|给|看|展示|显示|提供|插入|包含|附上|附|加|带|发|配|放|加载|任何|的){0,5}"
            + "(?:图片|图像|照片|相片|图(?!片|像))(?!地址|链接|网址|URL)|"
            + "(?:图[片像]?|照片|相片)(?:就)?(?:不必|不要|不用|免了)(?:了|[，。！？,!?]|$)|"
            + "textonly|no(?:images?|photos?|pictures?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLICIT = Pattern.compile(
            "图文|配图|图片|照片|相片|实景图|风景图|景点图|美图|看图|上图|发图|有图|带图|多图|"
            + "(?:来|给|发|看|展示).{0,6}张图|展示图|给我图|photos?|pictures?|images?");
    private static final Pattern PRACTICAL = Pattern.compile(
            "交通|换乘|怎么去|怎么到|怎么走|怎么坐|多久|多远|路线图|地图|高铁|公交|地铁|打车|车票|票价|门票|预算|费用|"
            + "价格|多少钱|收费|规则|规定|政策|预约|预订|退票|开放时间|几点|天气|气温|订单|余房|酒店|签证|证件|身份证");
    private static final Pattern VISUAL = Pattern.compile(
            "推荐|介绍|景点|景区|目的地|亮点|路线|线路|游玩|怎么玩|好玩|好看|去哪|值得去|必去|必看|"
            + "风景|景色|景观|看点|打卡|拍照|攻略|日游|长什么样|有什么美|有什么特色|值得逛|哪里玩|适合玩|行程|游览|旅游计划");

    private final String question;
    private final String previous;
    private final int count;
    private final boolean multiple;
    private static final Pattern COUNT = Pattern.compile("([0-9]+|[一二两三四五六七八九十百]+)(?:张|幅|个景点|处景点|个景区|大景点)");

    private static int requestedCount(String question) {
        var match = COUNT.matcher(question);
        if (!match.find()) return 0;
        String n = match.group(1).replace('两', '二');
        if (Character.isDigit(n.charAt(0))) return n.length() > 2 ? 100 : Integer.parseInt(n);
        int value = "零一二三四五六七八九".indexOf(n);
        return value > 0 ? value : 10; // 十及以上只需判断超限
    }
    private final boolean explicit;
    private final boolean enabled;
    private final Map<String, Place> places = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();

    AttractionPhotos(String question) {
        this(question, List.of());
    }

    AttractionPhotos(String question, List<ChatContext.Turn> history) {
        this.question = question;
        String q = question.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        explicit = EXPLICIT.matcher(q).find();
        count = explicit ? requestedCount(q) : 0;
        multiple = explicit && (count > 1 || q.matches(".*(全部|所有|逐个|每个|各个|这些|上述|多张|多图|几张|都要|都展示|分别).*"));
        enabled = !TEXT_ONLY.matcher(q).find() && (explicit
                || VISUAL.matcher(q).find() && !PRACTICAL.matcher(q).find());
        // “展示一下图片”可能只得到“请看下方”。历史仅用于确定所指名称，图仍须由本轮工具返回。
        var last = history.isEmpty() ? null : history.get(history.size() - 1);
        previous = enabled && explicit && q.length() <= 64 && last != null && "assistant".equals(last.role())
                && (q.matches("(?:请|给我|帮我|想|看|展示|一下|这些|刚才|上面|景点|的|发|配|图[文片]?|照片|[。！!？?])+")
                    || multiple && q.matches(".*(这|上述|刚才|上面|前面|刚刚).*"))
                ? last.content() : "";
    }

    record Summary(String id, String name, String address, String openTime, Long priceCents) {}

    Summary observe(Place place) {
        if (place == null) return null;
        var photo = new AttractionPhotoVO(place.name(), place.image());
        boolean available = enabled && photo.valid() && place.id() != null && place.id().matches("[1-9]\\d{0,18}");
        if (enabled && place.name() != null && !place.name().isBlank()) {
            var previous = places.putIfAbsent(place.name(), place);
            if (!available || previous != null && (!Objects.equals(previous.id(), place.id())
                    || !Objects.equals(previous.image(), place.image()))) ambiguous.add(place.name());
        }
        return new Summary(place.id(), place.name(), place.address(), place.openTime(), place.priceCents());
    }

    // 先匹配完整长名称，即使该景点没有图也不借用名称较短的另一个景点的图。
    private List<Place> mentions(String text) {
        var matches = new TreeMap<Integer, Place>();
        for (var place : places.values()) {
            int at = text.indexOf(place.name());
            if (at >= 0) matches.merge(at, place, (a, b) -> a.name().length() > b.name().length() ? a : b);
        }
        var result = new ArrayList<Place>();
        int end = 0;
        for (var match : matches.entrySet()) {
            if (match.getKey() < end) continue;
            end = match.getKey() + match.getValue().name().length();
            result.add(match.getValue());
        }
        return result;
    }

    record Gallery(List<AttractionPhotoVO> photos, String suffix) {}

    Gallery gallery(String answer) {
        if (!enabled) return new Gallery(List.of(), "");
        var requested = explicit ? mentions(question) : List.<Place>of();
        var selected = requested.isEmpty() ? mentions(answer) : requested;
        if (requested.isEmpty() && !previous.isEmpty()) {
            var prior = mentions(previous);
            if (selected.isEmpty() || multiple && prior.size() > selected.size() && prior.containsAll(selected)) selected = prior;
        }
        boolean all = multiple || explicit && (requested.size() > 1 || selected.size() > AttractionPhotoVO.PREVIEW);
        int limit = count > 0 ? Math.min(count, AttractionPhotoVO.LIMIT)
                : all ? AttractionPhotoVO.LIMIT : AttractionPhotoVO.PREVIEW;
        var urls = new HashSet<String>();
        var result = new ArrayList<AttractionPhotoVO>();
        for (var place : selected) {
            var photo = new AttractionPhotoVO(place.name(), place.image());
            if (photo.valid() && !ambiguous.contains(place.name()) && urls.add(photo.url())) result.add(photo);
        }
        var picked = result.stream().limit(limit).toList();
        String note = "";
        if (explicit) {
            if (count > AttractionPhotoVO.LIMIT || count == 0 && selected.size() > AttractionPhotoVO.LIMIT) {
                note = "每次最多提供 " + AttractionPhotoVO.LIMIT + " 张景点图片。";
            }
            if (picked.isEmpty()) {
                if (!answer.matches("(?s).*(?:暂无|没有|找不到|未找到|未查到|无法).{0,16}(?:图|照片).*")) {
                    note += "暂时没有匹配到可展示的景点图片。";
                }
            } else if (picked.size() < Math.min(limit, Math.max(count, selected.size()))) {
                note += "本次只匹配到 " + picked.size() + " 张，其他图片暂不可用。";
            }
        }
        return new Gallery(picked, note.isEmpty() || answer.length() + note.length() + 2 > 32000 ? "" : "\n\n" + note);
    }
}
