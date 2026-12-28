package com.hope.chufala.agent;

import com.hope.chufala.agent.tool.AttractionTools.Place;
import com.hope.chufala.model.vo.AttractionPhotoVO;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AttractionPhotosTest {
    private static final String HOST = "https://chufala.oss-cn-shenzhen.aliyuncs.com/";
    private static final String KEY = "00000000-0000-4000-8000-000000000001.jpg";

    private Place place(int id, String name) {
        return new Place("" + id, name, "", "", null, HOST + KEY.replace("1.jpg", id + ".jpg"));
    }

    @Test
    void visualQuestionsAndExplicitRequestsOnly() {
        for (String question : List.of("张家界的路线亮点", "目的地推荐", "介绍一下天子山", "看看照片",
                "能不能展示图片", "请给我一张图", "给我图，不要图片网址", "图文并茂地讲讲张家界")) {
            var photos = new AttractionPhotos(question);
            photos.observe(place(1, "天子山"));
            assertEquals(1, photos.gallery("天子山").photos().size(), question);
        }
        for (String question : List.of("张家界推荐景点，不要图", "不用给我展示图片", "只要文字介绍天子山",
                "别配图，列出景点", "介绍景点，不需要照片", "介绍景点，图片就不用了", "纯文本推荐",
                "介绍景点门票规则", "去景点怎么坐公交", "张家界的交通路线", "天子山到景点多远",
                "景区的预算是多少", "景区预约", "订单", "周末好", "天气怎么样")) {
            var photos = new AttractionPhotos(question);
            photos.observe(place(1, "天子山"));
            assertTrue(photos.gallery("天子山").photos().isEmpty(), question);
        }
    }

    @Test
    void exactNamesNotToolOrderOrModelUrlsDeterminePhotos() {
        var photos = new AttractionPhotos("张家界有哪些景点？");
        var place = place(1, "天子山");
        assertTrue(photos.gallery("![天子山](" + place.image() + ")").photos().isEmpty());
        photos.observe(place);
        photos.observe(place);
        photos.observe(place(2, "袁家界"));
        photos.observe(place(3, "张家界国家森林公园"));
        photos.observe(place(4, "黄石寨"));
        assertEquals(List.of("张家界国家森林公园", "袁家界", "黄石寨"),
                photos.gallery("张家界国家森林公园、袁家界、袁家界、黄石寨、天子山").photos()
                        .stream().map(AttractionPhotoVO::name).toList());
        assertTrue(photos.gallery("金鞭溪").photos().isEmpty());
        var named = new AttractionPhotos("给我天子山的照片");
        named.observe(place);
        named.observe(place(2, "袁家界"));
        assertEquals(List.of(new AttractionPhotoVO("天子山", place.image())), named.gallery("这里可以看峰林。").photos());
        assertEquals(place.image(), named.gallery("天子山 " + place(2, "袁家界").image()).photos().get(0).url());
    }

    @Test
    void shortFollowupUsesPreviousNamesOnlyWithFreshEvidence() {
        var history = List.of(new ChatContext.Turn("assistant", "袁家界看石柱，再去天子山。"));
        var photos = new AttractionPhotos("展示一下图片", history);
        assertTrue(photos.gallery("请看下方。").photos().isEmpty());
        photos.observe(place(1, "天子山"));
        photos.observe(place(2, "金鞭溪"));
        assertEquals(List.of("天子山"), photos.gallery("请看下方。").photos().stream().map(AttractionPhotoVO::name).toList());
        var other = new AttractionPhotos("展示杭州图片", history);
        other.observe(place(1, "天子山"));
        assertTrue(other.gallery("请看下方。").photos().isEmpty());
    }

    @Test
    void skipsAmbiguousAndMissingObjectsWithoutBorrowing() {
        var photos = new AttractionPhotos("看图");
        assertNull(photos.observe(null));
        photos.observe(place(1, "森林公园"));
        photos.observe(new Place("2", "张家界国家森林公园", "", "", null, null));
        photos.observe(place(3, "古城"));
        photos.observe(place(4, "古城"));
        assertTrue(photos.gallery("张家界国家森林公园及古城").photos().isEmpty());
        assertTrue(new AttractionPhotos("展示图片").gallery("森林公园").photos().isEmpty());
    }

    @Test
    void explicitCountFollowupAndAvailability() {
        String names = "天子山、袁家界、黄石寨、天门山、金鞭溪、十里画廊、森林公园、大峡谷、杨家界";
        var history = List.of(new ChatContext.Turn("assistant", names));
        for (var q : List.of("展示一下张家界这七个景点的图片", "这7个景点分别配图", "展示所有图片", "展示十张照片",
                "展示天子山、袁家界、黄石寨、天门山的照片", "只给一张图", "请推荐景点，不要图")) {
            var photos = new AttractionPhotos(q, history);
            int id = 1;
            for (String name : names.split("、")) photos.observe(place(id++, name));
            var data = photos.gallery(q.startsWith("这") || q.contains("七") ? "天子山、袁家界" : names);
            int expected = q.contains("七") || q.contains("7") ? 7 : q.contains("只给") ? 1 :
                    q.contains("不要") ? 0 : q.contains("天门山") ? 4 : 8;
            assertEquals(expected, data.photos().size(), q);
            assertEquals(expected == 8, data.suffix().contains("最多提供 8 张"), q);
        }
        var missing = new AttractionPhotos("展示七张照片");
        assertTrue(missing.gallery(names).suffix().contains("没有匹配"));
        missing.observe(place(1, "天子山"));
        assertTrue(missing.gallery(names).suffix().contains("只匹配到 1 张"));
    }

    @Test
    void acceptsOnlyPlatformHttpsRasterObjectsWithoutUserInfoPortQueryOrFragment() {
        for (var url : List.of(HOST + KEY.replace(".jpg", ".SVG"), HOST + KEY + "?token=123",
                HOST + KEY + "#fragment", HOST + KEY + "\n", HOST + "other/" + KEY, HOST + "../" + KEY,
                HOST + "%2f" + KEY, HOST + "a.png", HOST.replace("https:", "http:") + KEY,
                HOST.replace(".com/", ".com.evil/") + KEY, HOST.replace(".com/", ".com@evil/") + KEY,
                HOST.replace(".com/", ".com:443/") + KEY, "data:image/png;base64,AAAA", "//evil/" + KEY,
                "https://127.0.0.1/" + KEY, "javascript:alert(1)")) {
            var photos = new AttractionPhotos("看图");
            photos.observe(new Place("1", "天子山", "", "", null, url));
            assertTrue(photos.gallery("天子山").photos().isEmpty(), url);
        }
    }
}
