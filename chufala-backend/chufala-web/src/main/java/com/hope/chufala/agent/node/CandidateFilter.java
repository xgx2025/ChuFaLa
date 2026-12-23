package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.model.vo.AttractionInfoVO;
import com.hope.chufala.model.vo.HotelInfoVO;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class CandidateFilter {
    private CandidateFilter() {}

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
                        ItineraryAssembler.nextSlot(a.getOpenTime(), 0);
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
