package com.xdr.insight.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** Skill 启停偏好：按用户维度，不影响其他人与全局默认 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("insight_skill_pref")
public class SkillPref extends BaseEntity {

    private String userId;
    private String skillId;
    private Integer enabled;
}
