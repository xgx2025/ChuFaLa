package com.hope.chufala.model.vo;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.List;

/**
 * 完整行程规划结果。
 *
 * <p>作为 PlanHistory.planResult 的 JSON 载体持久化，同时是规划接口的最终返回结构。
 *
 * @author 谢光湘
 */
@Data
@NoArgsConstructor
public class TravelItineraryVO implements Serializable {
    private static final long serialVersionUID = 1L;
    /** 逐日行程安排 */
    private List<DailyScheduleVO> dailySchedules;
    /** 预算汇总 */
    private BudgetSummaryVO budgetSummary;

    /** 由历史行补齐，雪花 ID 始终按字符串传输。 */
    private String planId;
    private String destination;
    private String startDate;
    private Integer dayNum;
    private Integer people;
    private Double budget;
    /** 旧行程没有保存的入住信息保持为空。 */
    private Integer roomCount;
    private String checkIn;
    private String checkOut;

    public TravelItineraryVO(List<DailyScheduleVO> dailySchedules, BudgetSummaryVO budgetSummary) {
        this.dailySchedules = dailySchedules;
        this.budgetSummary = budgetSummary;
    }

}
