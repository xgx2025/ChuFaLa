package com.hope.chufala.agent.node;

import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

final class HotelAssignment {
    private HotelAssignment() {}

    static void assign(List<DailyScheduleVO> nights, Map<String, HotelInfoVO> candidates, HotelList response) {
        if (response == null || response.getDailyHotels() == null || response.getDailyHotels().size() != nights.size()) {
            throw new PlanConstraintException("酒店推荐与入住晚数不符");
        }
        for (int i = 0; i < nights.size(); i++) {
            var selection = response.getDailyHotels().get(i);
            if (selection == null || selection.getIds() == null || selection.getIds().isEmpty()
                    || selection.getIds().size() > 5) throw new PlanConstraintException("酒店推荐数量无效");
            var hotels = new ArrayList<HotelInfoVO>();
            for (String id : selection.getIds()) {
                var hotel = candidates.get(id);
                if (hotel == null || hotels.contains(hotel)) {
                    throw new PlanConstraintException("酒店重复或不在本次候选内");
                }
                hotels.add(hotel);
            }
            nights.get(i).setRecommendHotels(hotels);
        }
    }

    /** 大模型返回的酒店推荐结果 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HotelList {
        /** 逐日推荐酒店 */
        private List<DailyHotel> dailyHotels;
    }

    /** 单日推荐酒店（候选 ID 和选择理由） */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    static class DailyHotel {
        /** 酒店 ID 列表 */
        private List<String> ids;
        /** 选择理由 */
        private List<String> reasons;
    }
}
