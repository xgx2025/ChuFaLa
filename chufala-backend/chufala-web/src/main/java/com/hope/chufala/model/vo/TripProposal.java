package com.hope.chufala.model.vo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hope.chufala.mapper.PlanHistoryMapper;
import java.util.List;

/** 返回前端的差异摘要，不接受客户端回传的行程或金额。 */
public record TripProposal(String proposalId, String planId, int baseVersion, String status,
                           Integer appliedVersion, Integer undoneVersion, Diff diff) {
    public record Stop(String id, String name, String start, String end, String distance, Integer transitMinutes,
                       int restMinutes, Double price) {}
    public record View(List<Stop> stops, List<String> hotels, Double total, List<String> missing) {}
    public record Diff(int day, View before, View after) {}

    public static TripProposal from(PlanHistoryMapper.Draft draft, ObjectMapper json) {
        try {
            return new TripProposal(draft.id(), String.valueOf(draft.planId()), draft.baseVersion(), draft.status(),
                    draft.appliedVersion(), draft.undoneVersion(), json.readValue(draft.diff(), Diff.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("行程差异无法解析", e);
        }
    }
}
