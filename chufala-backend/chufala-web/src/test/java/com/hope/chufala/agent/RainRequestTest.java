package com.hope.chufala.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RainRequestTest {
    @Test
    void requiresExplicitMorningOutdoorScopeAndDay() {
        assertEquals(2, PythonChatEngine.rainDay("第二天下雨，只换上午的室外景点"));
        assertEquals(14, PythonChatEngine.rainDay("如果第十四天下雨，只替换上午户外景点"));
        for (int day = 1; day <= 14; day++) {
            assertEquals(day, PythonChatEngine.rainDay("如果第" + day + "天下雨，只换上午的室外景点"));
        }
        for (String input : new String[]{"第15天下雨，只换上午的室外景点", "第1天上午下雨怎么办？",
                "第3天下雨，只换下午的室外景点", "第2天下雨，只换上午的室外景点和酒店"}) {
            assertEquals(0, PythonChatEngine.rainDay(input));
        }
    }
}
