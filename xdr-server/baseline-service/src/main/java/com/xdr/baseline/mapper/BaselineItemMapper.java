package com.xdr.baseline.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xdr.baseline.model.BaselineItem;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface BaselineItemMapper extends BaseMapper<BaselineItem> {

    /**
     * 物理清空某条基线的条目。
     *
     * 重新学习会反复覆盖同一批条目，逻辑删除只会让 deleted=1 的旧行无限累积
     * （每次成稿都是几百行），列表查询虽然过滤得到正确结果，但表会一路涨。
     */
    @Delete("DELETE FROM baseline_item WHERE baseline_id = #{baselineId}")
    int purgeByBaseline(@Param("baselineId") String baselineId);
}
