package com.hope.chufala.model.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDate;
import java.util.List;

/**
 * AI 行程规划入参。
 *
 * <p>作为 LangGraph4j 规划流程的初始输入，贯穿各规划节点。
 *
 * @author 谢光湘
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UserPlanDTO implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;
    /** 目的地 */
    private String destination;
    /** 出行人数 */
    private Integer people;
    /** 出发日期 */
    private LocalDate startDate;
    /** 行程天数 */
    private Integer dayNum;
    /** 偏好标签列表 */
    private List<String> preferences;
    /** 预算（元） */
    private Double budget;
    private Integer roomCount = 1;
    private LocalDate checkIn;
    private LocalDate checkOut;
    private TripConstraints constraints;

    public TripConstraints rules() {
        return constraints == null ? TripConstraints.DEFAULT : constraints;
    }

    public UserPlanDTO(String destination, Integer people, LocalDate startDate, Integer dayNum,
                       List<String> preferences, Double budget) {
        this(destination, people, startDate, dayNum, preferences, budget, 1, null, null, null);
    }

    public void validate() {
        if (destination == null || destination.isBlank() || destination.length() > 50 || startDate == null
                || people == null || people < 1 || people > 30 || dayNum == null || dayNum < 1 || dayNum > 14
                || roomCount == null || roomCount < 1 || roomCount > people
                || budget == null || !Double.isFinite(budget) || budget < 0 || budget > 99999999) {
            throw new IllegalArgumentException("请检查目的地、日期、天数（1–14）、人数（1–30）、房间数和预算");
        }
        destination = destination.strip();
        if (preferences == null) preferences = List.of();
        if (preferences.size() > 12 || preferences.stream().anyMatch(s -> s == null || s.isBlank() || s.length() > 32)) {
            throw new IllegalArgumentException("最多提供12项偏好，每项不超过32字");
        }
        LocalDate last = startDate.plusDays(dayNum - 1);
        if (checkIn == null) checkIn = startDate;
        if (checkOut == null) checkOut = last;
        if (checkIn.isBefore(startDate) || checkOut.isAfter(last) || checkOut.isBefore(checkIn)) {
            throw new IllegalArgumentException("入住和退房日期必须在行程内，退房不能早于入住");
        }
    }

    public boolean needsRoom(int day) {
        LocalDate date = startDate.plusDays(day - 1);
        return !date.isBefore(checkIn == null ? startDate : checkIn)
                && date.isBefore(checkOut == null ? startDate.plusDays(dayNum - 1) : checkOut);
    }
}
