package com.equipops.wp1;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

@Mapper
public interface Wp1ProbeMapper extends BaseMapper<Wp1ProbeRecord> {

    String selectLabelById(@Param("id") long id);

    List<Wp1ProbeRecord> selectLimited(@Param("limit") int limit);
}