package com.hope.chufala.service.impl;

import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hope.chufala.common.exception.ResourceNotFoundException;
import com.hope.chufala.mapper.PlanHistoryMapper;
import com.hope.chufala.model.dto.UserPlanDTO;
import com.hope.chufala.model.entity.PlanHistory;
import com.hope.chufala.model.vo.TravelItineraryVO;
import com.hope.chufala.service.IPlanHistoryService;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * 行程规划历史服务实现。
 *
 * <p>planResult 以 JSON 落库（见 PlanHistory 的 JacksonTypeHandler）。列表查询
 * 只 select 摘要字段并限制 10 条，避免把整份大 JSON 一并查出；详情类查询一律带
 * userId 条件做归属校验。
 *
 * @author 谢光湘
 */
@Slf4j
@Service
public class PlanHistoryServiceImpl implements IPlanHistoryService {
    @Autowired
    private PlanHistoryMapper planHistoryMapper;
    /**
     * 保存一条行程规划历史（ID 由 Snowflake 生成）。
     *
     * @param userId      用户 ID
     * @param createTime  创建时间
     * @param userPlan    本次规划入参
     * @param planContent 规划内容摘要
     * @param plan        完整行程结果
     */
    @Override
    public TravelItineraryVO addHistory(String taskId, Long userId, LocalDateTime createTime, UserPlanDTO userPlan,
                                        String planContent, TravelItineraryVO plan) {
        //1. 获取雪花算法实例（<默认>机房ID=0，机器ID=0）
        Snowflake snowFlake = IdUtil.getSnowflake(1,1);
        PlanHistory history = new PlanHistory();
        history.setTaskId(taskId);
        history.setId(snowFlake.nextId());
        history.setUserId(userId);
        history.setDestination(userPlan.getDestination());
        history.setStartDate(userPlan.getStartDate());
        history.setPeople(userPlan.getPeople());
        history.setDayNum(userPlan.getDayNum());
        history.setBudget(userPlan.getBudget());
        history.setPlanContent(planContent);
        history.setPlanResult(plan);
        history.setCreateTime(createTime);
        plan.setRoomCount(userPlan.getRoomCount());
        if (userPlan.getCheckIn() != null) plan.setCheckIn(userPlan.getCheckIn().toString());
        if (userPlan.getCheckOut() != null) plan.setCheckOut(userPlan.getCheckOut().toString());
        try {
            planHistoryMapper.insert(history);
            var committed = findByTaskId(taskId, userId);
            if (committed == null) throw new IllegalStateException("未能读回已提交的行程");
            return committed;
        } catch (DuplicateKeyException duplicate) {
            var committed = findByTaskId(taskId, userId);
            if (committed == null) throw duplicate;
            return committed;
        }
    }

    @Override
    public TravelItineraryVO findByTaskId(String taskId, Long userId) {
        var history = planHistoryMapper.selectOne(new QueryWrapper<PlanHistory>().eq("task_id", taskId).eq("user_id", userId));
        return history == null ? null : resultOf(history);
    }

    // 以数据库行的身份和请求字段为准，兼容没有 planId 和 task_id 的历史 JSON。
    private TravelItineraryVO resultOf(PlanHistory history) {
        return resultOf(history, planHistoryMapper.latest(history.getId()));
    }

    @Override
    public TravelItineraryVO queryVersion(Long id, Long userId, int version) {
        var history = requireHistory(id, userId);
        if (version == 1) return resultOf(history, null);
        String snapshot = version > 1 ? planHistoryMapper.snapshot(id, version) : null;
        if (snapshot == null) throw new ResourceNotFoundException("行程版本不存在");
        return resultOf(history, new PlanHistoryMapper.Revision(version, snapshot));
    }

    private TravelItineraryVO resultOf(PlanHistory history, PlanHistoryMapper.Revision latest) {
        var result = history.getPlanResult();
        if (latest != null) {
            try {
                result = com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler.getObjectMapper()
                        .readValue(latest.planResult(), TravelItineraryVO.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("无法读取行程版本", e);
            }
        }
        result.setVersion(latest == null ? 1 : latest.versionNo());
        result.setPlanId(history.getId().toString());
        result.setDestination(history.getDestination());
        if (history.getStartDate() != null) result.setStartDate(history.getStartDate().toString());
        result.setDayNum(history.getDayNum());
        result.setPeople(history.getPeople());
        result.setBudget(history.getBudget());
        return result;
    }

    /**
     * 查询用户的规划历史（仅摘要字段，最多 10 条，按创建时间倒序）。
     *
     * @param userId 用户 ID
     * @return 历史列表
     */
    @Override
    public List<PlanHistory> queryHistory(Long userId) {
        QueryWrapper<PlanHistory> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("user_id", userId);
        //设置要查询的字段
        queryWrapper.select("id","destination","people","start_date","day_num","budget","create_time").orderByDesc("create_time");
        //查询10条数据
        queryWrapper.last("limit 10");
        return planHistoryMapper.selectList(queryWrapper);
    }

    /**
     * 查询指定 ID 的规划结果（校验归属）。
     *
     * @param id     历史记录 ID
     * @param userId 用户 ID
     * @return 完整行程结果
     */
    @Override
    public TravelItineraryVO queryPlanResult(Long id, Long userId) {
        return resultOf(requireHistory(id, userId));
    }

    private PlanHistory requireHistory(Long id, Long userId) {
        PlanHistory planHistory = planHistoryMapper.selectOne(new QueryWrapper<PlanHistory>()
                .eq("id", id).eq("user_id", userId));
        if (planHistory == null) {
            throw new ResourceNotFoundException("行程不存在");
        }
        return planHistory;
    }

    /**
     * 查询指定 ID 的规划内容摘要（校验归属）。
     *
     * @param id     历史记录 ID
     * @param userId 用户 ID
     * @return 规划内容摘要
     */
    @Override
    public String getPlanContentById(Long id, Long userId, String question) {
        var history = requireHistory(id, userId);
        var result = resultOf(history);
        boolean details = question.isEmpty() || question.matches("(?s).*(开放|几点|时间|开门|关门|地址|在哪|位置|怎么走).*");
        boolean prices = question.isEmpty() || question.matches("(?s).*(费用|预算|票|钱|价格|花费|多少|超支).*");
        var text = new StringBuilder().append(history.getDestination()).append("，")
                .append(history.getStartDate()).append(" 出发，同行 ").append(history.getPeople())
                .append(" 人，预算 ").append(history.getBudget()).append(" 元\n");
        if (history.getPlanContent() != null && (result.getDailySchedules() == null
                || result.getDailySchedules().stream().allMatch(d -> d.getActivities() == null || d.getActivities().isEmpty()))) {
            text.append(history.getPlanContent()).append('\n');
        }
        text.append("行程版本 ").append(result.getVersion()).append("。");
        if (result.getPlanning() == null) text.append("偏好未知。");
        else {
            var rules = result.getPlanning().constraints();
            text.append("偏好 ").append(result.getPlanning().preferences()).append("。");
            if ("python-v2".equals(result.getPlanning().workflow())) {
                text.append("必去 ").append(rules.mustVisit()).append("，避开 ").append(rules.avoid())
                        .append("，交通 ").append(rules.transport()).append("，节奏 ").append(rules.pace())
                        .append("，同行 ").append(rules.group()).append("。");
                if (rules.maxWalkKm() != null) text.append("每日站间步行最多 ").append(rules.maxWalkKm()).append(" 公里。");
                if (rules.continuousStay()) text.append("尽量连住。");
            }
        }
        if (result.getRoomCount() == null) text.append("房间数未知。\n");
        if (result.getRoomCount() != null) {
            text.append("住宿 ").append(result.getRoomCount()).append(" 间，")
                    .append(result.getCheckIn()).append(" 至 ").append(result.getCheckOut()).append('\n');
        }
        if (result.getDailySchedules() != null) {
            for (var day : result.getDailySchedules()) {
                text.append("第").append(day.getDay()).append("天 天气 ")
                        .append(day.getWeather() == null ? "未知" : day.getWeather());
                if (day.getTemperature() != null) text.append(" ").append(day.getTemperature());
                if (day.getActivities() != null) {
                    for (var activity : day.getActivities()) {
                        text.append(" ").append(activity.getName());
                        if (activity.getVisit() != null) text.append(" ").append(activity.getVisit().start())
                                .append("–").append(activity.getVisit().end());
                        if (details && activity.getAddress() != null) text.append(" 地址 ").append(activity.getAddress());
                        if (details && activity.getOpenTime() != null) text.append(" 开放 ").append(activity.getOpenTime());
                        if (prices && activity.getPrice() != null) text.append(" 票价 ").append(activity.getPrice()).append("元");
                    }
                }
                text.append('\n');
                if (day.getRecommendHotels() == null || day.getRecommendHotels().isEmpty()) continue;
                text.append("第").append(day.getDay()).append("晚推荐酒店（首选在前，尚未预订）");
                for (var hotel : day.getRecommendHotels()) {
                    text.append(" ").append(hotel.getName()).append("（")
                            .append(hotel.getPrice() == null ? "房价未知" : hotel.getPrice() + "元/间夜").append("）");
                }
                text.append('\n');
            }
        }
        var summary = result.getBudgetSummary();
        if (summary != null) {
            text.append("已知费用小计 ").append(summary.getTotal()).append(" 元\n");
            if (prices && summary.getBreakdown() != null) {
                for (var item : summary.getBreakdown()) {
                    text.append(item.getCategory()).append(" ").append(item.getAmount()).append(" 元\n");
                }
            }
            if (summary.getMissing() != null && !summary.getMissing().isEmpty()) {
                text.append("未计入 ").append(String.join("、", summary.getMissing())).append("，不能据此推断结余。\n");
            }
            if (summary.getEstimateNote() != null) text.append(summary.getEstimateNote()).append('\n');
        }
        return text.append("未记录的费用或住宿信息按未知处理。").toString();
    }

}
