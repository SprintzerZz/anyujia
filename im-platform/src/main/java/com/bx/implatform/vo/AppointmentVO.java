package com.bx.implatform.vo;

import com.bx.imcommon.serializer.DateToLongSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

@Data
@Schema(description = "预约看房VO")
public class AppointmentVO {

    @Schema(description = "预约id")
    private Long id;

    @Schema(description = "房源id")
    private Long houseId;

    @Schema(description = "房源标题")
    private String houseTitle;

    @Schema(description = "房源封面")
    private String houseCover;

    @Schema(description = "小区")
    private String community;

    @Schema(description = "月租金")
    private Integer price;

    @Schema(description = "租客id")
    private Long tenantId;

    @Schema(description = "租客昵称")
    private String tenantNickName;

    @Schema(description = "租客头像")
    private String tenantHeadImage;

    @Schema(description = "房东id")
    private Long landlordId;

    @Schema(description = "房东昵称")
    private String landlordNickName;

    @Schema(description = "房东头像")
    private String landlordHeadImage;

    @Schema(description = "看房时间")
    @JsonSerialize(using = DateToLongSerializer.class)
    private Date appointTime;

    @Schema(description = "租客联系电话")
    private String phone;

    @Schema(description = "备注")
    private String remark;

    @Schema(description = "状态 0:待确认 1:已确认 2:已拒绝 3:已取消")
    private Integer status;

    @Schema(description = "拒绝原因")
    private String rejectReason;

    @Schema(description = "创建时间")
    @JsonSerialize(using = DateToLongSerializer.class)
    private Date createdTime;
}
