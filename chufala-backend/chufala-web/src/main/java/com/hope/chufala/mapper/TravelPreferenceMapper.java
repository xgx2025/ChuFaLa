package com.hope.chufala.mapper;

import org.apache.ibatis.annotations.*;

/** 授权仅由本人创建。修改只更新已有版本，撤回后旧页面不能重新授权。 */
@Mapper
public interface TravelPreferenceMapper {
    record Saved(String tags, String revision) {}

    @Select("SELECT tags, revision FROM travel_preference WHERE user_id=#{user}")
    Saved find(long user);

    @Insert("INSERT INTO travel_preference(user_id,tags,revision) VALUES(#{user},#{tags},#{revision})")
    void authorize(@Param("user") long user, @Param("tags") String tags, @Param("revision") String revision);

    @Update("""
            UPDATE travel_preference SET tags=#{tags}, revision=#{next}
            WHERE user_id=#{user} AND revision=#{current}
            """)
    int replace(@Param("user") long user, @Param("tags") String tags, @Param("current") String current,
                @Param("next") String next);

    @Delete("DELETE FROM travel_preference WHERE user_id=#{user}")
    void revoke(long user);
}
