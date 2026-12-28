package com.hope.chufala.mapper;

import com.hope.chufala.model.dto.budget.BudgetProtocol.Plan;
import com.hope.chufala.model.dto.budget.BudgetProtocol.RoomPrice;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 交互核价专用只读投影。每家候选限一个覆盖全部入住日的房型。 */
@Mapper
public interface BudgetRoomMapper {
    List<RoomPrice> sample(@Param("plan") Plan plan, @Param("ids") List<Long> hotelIds);
}
