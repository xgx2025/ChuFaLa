package com.hope.chufala.agent.node;

import com.hope.chufala.agent.TravelPlanState;
import com.hope.chufala.common.util.Gcj02DistanceCalculator;
import com.hope.chufala.infra.stream.PlanProgressStreamManager;
import com.hope.chufala.model.vo.DailyScheduleVO;
import com.hope.chufala.model.vo.TravelItineraryVO;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.action.NodeAction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 景点距离与驾车耗时计算节点。
 *
 * <p>使用候选快照的坐标计算「相邻景点」之间的距离与驾车时间；结果写在
 * <b>前一个</b>景点上，表示「由此前往下一个景点」的行程段。
 * 驾车时间按固定 10km/h 估算，不足 1 分钟时显示为 1 分钟。
 *
 * @author 谢光湘
 */
@Slf4j
@Component
public class DistanceCalculationNode implements NodeAction<TravelPlanState> {

    @Autowired
    private PlanProgressStreamManager planProgressStreamManager;

    /**
     * 计算每日相邻景点间的距离与驾车耗时，并写回行程骨架。
     *
     * @param state 规划状态（需含 itinerarySkeleton）
     * @return 含更新后 itinerarySkeleton 的状态
     * @throws Exception 节点执行异常
     */
    @Override
    public Map<String, Object> apply(TravelPlanState state) throws Exception {
        log.info("===DistanceCalculateNode节点===");
        log.info("开始计算景点之间的距离和耗时");
        //获取景点列表
        TravelItineraryVO travelItinerary = state.itinerarySkeleton();
        List<DailyScheduleVO> dailyScheduleList = travelItinerary.getDailySchedules();
        long weatherDays = dailyScheduleList.stream()
                .filter(day -> day.getTemperature() != null)
                .count();
        planProgressStreamManager.stageUpdated(state.taskId(), "logistics", "正在计算景点间距离和路程时间",
                weatherDays > 0 ? "已核对 " + weatherDays + " 天的天气" : "天气信息暂未取得");
        //填充地理信息
        for (var day : dailyScheduleList) {
            var activities = day.getActivities();
            for (int j = 1; j < activities.size(); j++) {
                var from = activities.get(j - 1);
                var to = activities.get(j);
                if (from.getPosition() == null || to.getPosition() == null) {
                    from.setDistance("暂无坐标");
                    continue;
                }
                double km = Gcj02DistanceCalculator.calculateDistance(from.getPosition(), to.getPosition());
                from.setDistance(String.format(Locale.ROOT, "%.2fkm（直线估算）", km));
                from.setDrivingTime(estimateTime(km));
            }
        }
        planProgressStreamManager.stageCompleted(state.taskId(), "logistics", "景点间路线已核对",
                weatherDays > 0
                        ? "已核对 " + weatherDays + " 天的天气，并完善 " + dailyScheduleList.size() + " 天的景点间路线"
                        : "已完善 " + dailyScheduleList.size() + " 天的景点间路线，天气信息暂缺");
        return Map.of(TravelPlanState.ITINERARY_SKELETON, travelItinerary);
    }

    static String estimateTime(double km) {
        long minutes = Math.max(1, Math.round(km * 60 / 10));
        return (minutes >= 60 ? minutes / 60 + "小时" : "")
                + (minutes % 60 == 0 ? "" : minutes % 60 + "分钟");
    }
}
