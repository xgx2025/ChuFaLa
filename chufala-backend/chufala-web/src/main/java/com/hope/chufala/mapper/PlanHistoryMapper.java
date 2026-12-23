package com.hope.chufala.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hope.chufala.model.entity.PlanHistory;
import org.apache.ibatis.annotations.*;
import java.util.List;

/**
 * 行程规划历史 Mapper。
 *
 * <p>首版保留在 plan_history，按行程加锁后才允许提交后续版本。
 *
 * @author 谢光湘
 */
@Mapper
public interface PlanHistoryMapper extends BaseMapper<PlanHistory> {
    record Revision(int versionNo, String planResult) {}
    record Draft(String id, long planId, long messageId, int baseVersion, String status, String diff,
                 Integer appliedVersion, Integer undoneVersion) {}

    @Select("SELECT id FROM plan_history WHERE id=#{plan} AND user_id=#{user} FOR UPDATE")
    Long lockPlan(@Param("plan") long plan, @Param("user") long user);

    @Select("SELECT version_no AS versionNo,plan_result AS planResult FROM plan_version WHERE plan_id=#{plan} ORDER BY version_no DESC LIMIT 1")
    Revision latest(long plan);

    @Select("SELECT plan_result FROM plan_version WHERE plan_id=#{plan} AND version_no=#{version}")
    String snapshot(@Param("plan") long plan, @Param("version") int version);

    @Select("SELECT version_no FROM plan_version WHERE plan_id=#{plan} AND operation='edit' AND proposal_id=#{requestId}")
    Integer editedVersion(@Param("plan") long plan, @Param("requestId") String requestId);

    @Insert("""
            INSERT INTO plan_proposal(id,plan_id,user_id,message_id,base_version,diff,proposed_result)
            VALUES(#{id},#{plan},#{user},#{message},#{base},#{diff},#{result})
            """)
    int propose(@Param("id") String id, @Param("plan") long plan, @Param("user") long user,
                @Param("message") long message, @Param("base") int base, @Param("diff") String diff,
                @Param("result") String result);

    String CARD = "SELECT p.id,p.plan_id AS planId,p.message_id AS messageId,p.base_version AS baseVersion,"
            + "p.status,p.diff,p.applied_version AS appliedVersion,p.undone_version AS undoneVersion FROM plan_proposal p ";

    @Select(CARD + "WHERE p.id=#{id} AND p.plan_id=#{plan} AND p.user_id=#{user} FOR UPDATE")
    Draft lockDraft(@Param("id") String id, @Param("plan") long plan, @Param("user") long user);

    @Select(CARD + "JOIN ai_message m ON p.message_id=m.id WHERE m.conversation_id=#{conversation} AND p.user_id=#{user}")
    List<Draft> proposals(@Param("conversation") long conversation, @Param("user") long user);

    @Select("SELECT proposed_result FROM plan_proposal WHERE id=#{id}")
    String proposed(String id);

    @Update("UPDATE plan_proposal SET status=#{status},applied_version=#{applied},undone_version=#{undone} WHERE id=#{id}")
    int decide(@Param("id") String id, @Param("status") String status, @Param("applied") Integer applied,
               @Param("undone") Integer undone);

    @Insert("""
            INSERT INTO plan_version(plan_id,version_no,proposal_id,operation,source_version,plan_result)
            VALUES(#{plan},#{version},#{id},#{action},#{source},#{result})
            """)
    int append(@Param("plan") long plan, @Param("version") int version, @Param("id") String id,
               @Param("action") String action, @Param("source") int source, @Param("result") String result);
}
