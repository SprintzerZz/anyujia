package com.bx.implatform.vo;

import com.bx.imcommon.serializer.DateToLongSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

@Data
@Schema(description = "租后评价VO")
public class HouseReviewVO {

    private Long id;

    private Long houseId;

    private Long tenantId;

    private String tenantNickName;

    private String tenantHeadImage;

    @Schema(description = "评分 1-5")
    private Integer rating;

    @Schema(description = "标签,逗号分隔")
    private String tags;

    private String content;

    @JsonSerialize(using = DateToLongSerializer.class)
    private Date createdTime;
}
