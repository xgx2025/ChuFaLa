package com.hope.chufala.agent.node;

import com.hope.chufala.agent.ModelPolicy;
import com.hope.chufala.agent.node.PlanItineraryNode.PlanVo;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.vo.AttractionInfoVO;
import java.util.Collection;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 默认使用原 Spring AI 提示词和规划模型。 */
@Component
@ConditionalOnProperty(name = "ai.planning.selector", havingValue = "java", matchIfMissing = true)
final class JavaAttractionSelector implements AttractionSelector {
    private final ChatClient chatClient;

    JavaAttractionSelector(@Qualifier(ModelPolicy.STRUCTURED_PLANNING) ChatClient chatClient) {
        this.chatClient = chatClient;
    }

    @Override
    public PlanVo select(String taskId, UserPlanDTO userPlan, Collection<AttractionInfoVO> candidates) {
        var options = candidates.stream().map(a -> "%s|%s|%s|%s|%s|%s".formatted(
                a.getId(), a.getName(), a.getAddress(), a.getOpenTime(), a.getTags(), a.getPrice())).toList();
        String prompt = """
                为%s的%d人从%s起规划%d天，每天1至6个景点，全程不重复，按开放时间排序。
                仅返回每天的候选ID attractionIds 和一一对应的选择理由 tips。
                候选（ID|名称|地址|开放时间|标签|票价）%s。偏好%s，总预算%s元。
                """.formatted(userPlan.getDestination(), userPlan.getPeople(), userPlan.getStartDate(),
                userPlan.getDayNum(), options, userPlan.getPreferences(), userPlan.getBudget());
        var call = chatClient.prompt().system("你是一位旅游行程规划师。").user(prompt).call();
        return PlanModelUsage.read(call, PlanVo.class, taskId);
    }
}
