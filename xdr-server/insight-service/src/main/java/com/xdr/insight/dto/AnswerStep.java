package com.xdr.insight.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 执行过程中的一步：调了哪个预置查询、命中多少、耗时多少 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AnswerStep {

    private int seq;
    private String label;
    private String queryRef;
    /** ok / empty / failed / skipped */
    private String status;
    private Integer hits;
    private Long costMs;
}
