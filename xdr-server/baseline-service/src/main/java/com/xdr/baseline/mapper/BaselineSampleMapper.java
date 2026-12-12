package com.xdr.baseline.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xdr.baseline.model.BaselineSample;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface BaselineSampleMapper extends BaseMapper<BaselineSample> {

    /**
     * 物理清空某条基线的采样。
     *
     * 必须物理删：采样表有唯一键 (baseline_id, item_hash)，逻辑删除会留下 deleted=1 的旧行，
     * 重新学习时同 key 插入直接撞唯一索引，结果整轮样本一条都写不进去（只在日志里留 warn）。
     * 采样是学习期的中间数据，没有留存价值。
     */
    @Delete("DELETE FROM baseline_sample WHERE baseline_id = #{baselineId}")
    int purgeByBaseline(@Param("baselineId") String baselineId);
}
