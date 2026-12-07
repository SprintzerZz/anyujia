package com.bx.implatform.vo;

import com.bx.imcommon.serializer.DateToLongSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;
import java.util.List;

@Data
@Schema(description = "房源举报VO")
public class HouseReportVO {

    @Schema(description = "举报id")
    private Long id;

    @Schema(description = "房源id")
    private Long houseId;

    @Schema(description = "房源标题")
    private String houseTitle;

    @Schema(description = "房源封面")
    private String houseCover;

    @Schema(description = "房源状态")
    private Integer houseStatus;

    @Schema(description = "房东id")
    private Long landlordId;

    @Schema(description = "房东昵称")
    private String landlordNickName;

    @Schema(description = "举报人id")
    private Long reporterId;

    @Schema(description = "举报人昵称")
    private String reporterNickName;

    @Schema(description = "举报原因")
    private Integer reasonType;

    @Schema(description = "举报原因描述")
    private String reasonText;

    @Schema(description = "补充说明")
    private String description;

    @Schema(description = "证据图片")
    private List<String> images;

    @Schema(description = "状态 0:待处理 1:已下架房源 2:举报不成立")
    private Integer status;

    @Schema(description = "处理说明")
    private String handleResult;

    @Schema(description = "举报时间")
    @JsonSerialize(using = DateToLongSerializer.class)
    private Date createdTime;
}
