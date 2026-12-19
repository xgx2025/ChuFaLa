package com.hope.chufala.agent.node;

import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import java.util.Collection;

/** 只选择候选编号和提示。行程编排、复核及保存仍由 Java 负责。 */
interface AttractionSelector {
    PlanItineraryNode.PlanVo select(String taskId, UserPlanDTO plan, Collection<AttractionInfoVO> candidates);
}
