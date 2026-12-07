package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "可签约租客")
public class ContractCandidateVO {

    private Long id;

    private String nickName;

    private String headImage;
}
