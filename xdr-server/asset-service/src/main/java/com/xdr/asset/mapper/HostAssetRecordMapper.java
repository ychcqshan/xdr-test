package com.xdr.asset.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xdr.asset.model.HostAssetRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Mapper
public interface HostAssetRecordMapper extends BaseMapper<HostAssetRecord> {

        /**
         * 按类型统计 ACTIVE 记录数。
         * 不能先 selectList 再在内存里数：单台终端的 ACTIVE 记录实测可达 17 万条
         * （TRAFFIC 15.5 万 + DNS 1.5 万），拉回本地要 3.7 秒，而这条聚合 SQL 约 30ms。
         */
        @Select("SELECT asset_type AS assetType, COUNT(*) AS cnt FROM host_asset_record " +
                        "WHERE agent_id = #{agentId} AND status = 'ACTIVE' AND deleted = 0 " +
                        "GROUP BY asset_type")
        List<Map<String, Object>> countActiveByType(@Param("agentId") String agentId);

        @Update("UPDATE host_asset_record SET status = 'INACTIVE' WHERE agent_id = #{agentId} AND asset_type = #{assetType} AND status = 'ACTIVE' AND last_updated < #{threshold}")
        int markInactiveBefore(@Param("agentId") String agentId, @Param("assetType") String assetType,
                        @Param("threshold") LocalDateTime threshold);

        @Update("DELETE FROM host_asset_record WHERE status = 'INACTIVE' AND last_updated < #{threshold}")
        int deleteInactiveBefore(@Param("threshold") LocalDateTime threshold);

}
