package com.xdr.threat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xdr.threat.model.Detection;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface DetectionMapper extends BaseMapper<Detection> {
}
