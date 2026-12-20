package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import com.hope.chufala.service.IAttractionService;
import com.hope.chufala.service.IHotelService;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 候选数据获取节点（流水线首节点）。
 *
 * <p>按目的地城市取出候选景点与候选酒店，写入状态供后续节点使用。
 *
 * @author 谢光湘
 */
@Slf4j
@Component
public class FetchCandidatesNode implements NodeAction<TravelPlanState> {
    @Autowired
    private IAttractionService attractionService;
    @Autowired
    private IHotelService hotelService;

    /**
     * 查询目的地的候选景点与酒店。
     *
     * @param state 规划状态（需含 userPlan.destination）
     * @return 含候选景点与候选酒店的状态增量
     * @throws Exception 节点执行异常
     */
    @Override
    public Map<String, Object> apply(TravelPlanState state) throws Exception {
        log.info("===FetchCandidatesNode节点===");
        log.info("获取候选景点和酒店");
        state.userPlan().validate();
        String destination = state.userPlan().getDestination();
        List<AttractionInfoVO> attractions = attractionService.queryAttractionByCity(destination);
        List<HotelInfoVO> hotels = hotelService.findHotelSimpleByCity(destination);
        return filter(attractions, hotels, state.userPlan().getPreferences());
    }

    static Map<String, Object> filter(List<AttractionInfoVO> attractions, List<HotelInfoVO> hotels,
                                      List<String> preferences) {
        return filter(attractions, hotels, preferences, List.of());
    }

    static Map<String, Object> filter(List<AttractionInfoVO> attractions, List<HotelInfoVO> hotels,
                                      List<String> preferences, List<String> mustVisit) {
        attractions = attractions.stream()
                .filter(a -> a.getId() != null && a.getName() != null && !a.getName().isBlank())
                .filter(a -> {
                    try {
                        PlanItineraryNode.nextSlot(a.getOpenTime(), 0);
                        return true;
                    } catch (PlanConstraintException unavailable) {
                        return false;
                    }
                })
                .sorted(Comparator.comparingLong((AttractionInfoVO a) ->
                        preferences.stream().filter(p -> matches(p, a.getName() + a.getTags())).count()).reversed())
                .sorted(Comparator.comparing(a -> !mustVisit.contains(a.getName())))
                .limit(50).toList();
        for (var attraction : attractions) {
            if (attraction.getLongitude() != null && attraction.getLatitude() != null) {
                attraction.setPosition(new Double[]{attraction.getLongitude(), attraction.getLatitude()});
            }
        }
        hotels = hotels.stream().filter(h -> h.getId() != null && h.getName() != null && !h.getName().isBlank())
                .sorted(Comparator.comparing((HotelInfoVO h) ->
                        preferences.stream().noneMatch(p -> matches(p, h.getName()))))
                .limit(20).toList();
        return Map.of(TravelPlanState.CANDIDATE_ATTRACTIONS, attractions, TravelPlanState.CANDIDATE_HOTELS, hotels);
    }

    private static boolean matches(String preference, String text) {
        return text.contains(preference.substring(0, Math.min(2, preference.length())));
    }
}
