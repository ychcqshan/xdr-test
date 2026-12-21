package com.xdr.asset.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xdr.asset.model.HostAssetRecord;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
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

        /**
         * 追加型事件（TRAFFIC / DNS）批量写。
         *
         * 为什么需要：一次采集上报就有几百条会话，原先逐条 select + insert/update，
         * 550 条要 1100 次往返，探针 15s 超时后重试、缓存、丢数据，页面上就是"没有数据"。
         * 这里靠 (agent_id, asset_type, asset_fingerprint) 唯一键 + INSERT IGNORE 做幂等：
         * 重传同一条直接被忽略，一次往返写 200 条。
         */
        @Insert("<script>" +
                        "INSERT IGNORE INTO host_asset_record " +
                        "(id, agent_id, asset_type, asset_fingerprint, asset_data, status, first_seen, last_updated, deleted, created_at, updated_at) VALUES " +
                        "<foreach collection='rows' item='r' separator=','>" +
                        "(#{r.id}, #{r.agentId}, #{r.assetType}, #{r.assetFingerprint}, #{r.assetData}, #{r.status}, #{r.firstSeen}, #{r.lastUpdated}, 0, #{r.firstSeen}, #{r.lastUpdated})" +
                        "</foreach>" +
                        "</script>")
        int batchInsertIgnore(@Param("rows") List<HostAssetRecord> rows);

        /**
         * 追加型事件的保留期清理：一次最多删 limit 行，由调用方循环，避免长事务锁表。
         *
         * 只清 TRAFFIC，不清 DNS：
         *   DNS 单机每天只有几十到几百条（域名去重后），即使保留全量也远小于流量会话，
         *   而 DNS 恰恰是"某台机器长期解析过哪些域名"这类回溯分析的唯一来源——
         *   按天滚掉就再也查不回来了。TRAFFIC 则是单机每分钟几百条、
         *   只在"最近是否外联、外联到谁"这个时间尺度上有价值，必须滚动清理。
         *   两者的数据量与用途正好相反，所以保留策略也不同，不要把 DNS 合并进来。
         *
         * 判据用 last_updated 而不是 first_seen：会话是被反复刷新同一行的，
         * 用 first_seen 会把"上周建立、今天仍在通信"的长连接当成过期数据删掉。
         */
        @Delete("DELETE FROM host_asset_record WHERE asset_type = 'TRAFFIC' " +
                        "AND last_updated < #{threshold} LIMIT #{limit}")
        int purgeExpiredEvents(@Param("threshold") LocalDateTime threshold, @Param("limit") int limit);

        /**
         * 外联对端聚合（周期外联/心跳分析用）。
         *
         * 为什么要 SQL 聚合而不是拉明细：单机 TRAFFIC 有 20 万条，接口一次只能回 300 条抽样，
         * 抽样全落在同一采集批次里 —— 只看得见"连过谁"，看不见"连着几个批次"，
         * 而"是否按固定周期反复外联"恰恰只能靠跨批次的出现次数来判断。
         * 这里用 JSON_TABLE 直接在库内按对端聚合，只回几十行统计结果。
         *
         * batches = 该对端出现在几个采集批次；totalBatches 由调用方另查，二者之比即覆盖率。
         */
        @Select("SELECT jt.dstIp AS dstIp, COUNT(*) AS hits, COUNT(DISTINCT jt.ts) AS batches, " +
                        "MIN(jt.ts) AS firstTs, MAX(jt.ts) AS lastTs, " +
                        "COUNT(DISTINCT jt.dstPort) AS portCount, MIN(jt.port) AS minPort, MAX(jt.port) AS maxPort, " +
                        "MIN(jt.cnt) AS minCount, MAX(jt.cnt) AS maxCount, MAX(jt.proto) AS protocol " +
                        "FROM host_asset_record r FORCE INDEX (idx_agent_type_time), JSON_TABLE(r.asset_data, '$' COLUMNS (" +
                        "dstIp VARCHAR(64) PATH '$.dstIp', dstPort VARCHAR(16) PATH '$.dstPort', " +
                        "port INT PATH '$.dstPort', cnt INT PATH '$.count', " +
                        "proto VARCHAR(8) PATH '$.protocol', ts VARCHAR(32) PATH '$.timestamp')) jt " +
                        "WHERE r.agent_id = #{agentId} AND r.asset_type = 'TRAFFIC' AND r.deleted = 0 " +
                        "AND r.last_updated >= #{since} AND jt.dstIp IS NOT NULL " +
                        "GROUP BY jt.dstIp HAVING batches >= #{minBatches} ORDER BY batches DESC, hits DESC " +
                        "LIMIT #{limit}")
        List<Map<String, Object>> aggregateTrafficPeers(@Param("agentId") String agentId,
                        @Param("since") LocalDateTime since,
                        @Param("minBatches") int minBatches,
                        @Param("limit") int limit);

        /** 时间窗内的采集批次数（分母），用来算覆盖率 */
        @Select("SELECT COUNT(DISTINCT jt.ts) FROM host_asset_record r FORCE INDEX (idx_agent_type_time), JSON_TABLE(r.asset_data, '$' COLUMNS (" +
                        "ts VARCHAR(32) PATH '$.timestamp')) jt " +
                        "WHERE r.agent_id = #{agentId} AND r.asset_type = 'TRAFFIC' AND r.deleted = 0 " +
                        "AND r.last_updated >= #{since}")
        int countTrafficBatches(@Param("agentId") String agentId, @Param("since") LocalDateTime since);

}
