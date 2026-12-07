package com.bx.implatform.vo;

import com.bx.imcommon.serializer.DateToLongSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

@Data
@Schema(description = "房东认证申请VO")
public class LandlordApplyVO {

    @Schema(description = "申请id")
    private Long id;

    @Schema(description = "申请用户id")
    private Long userId;

    @Schema(description = "申请用户昵称")
    private String nickName;

    @Schema(description = "真实姓名")
    private String realName;

    @Schema(description = "联系电话(脱敏)")
    private String phone;

    @Schema(description = "身份证号(脱敏)")
    private String idCardNo;

    @Schema(description = "房产证或租赁授权书图片")
    private String proofImage;

    @Schema(description = "状态 0:待审核 1:已通过 2:已驳回")
    private Integer status;

    @Schema(description = "驳回原因")
    private String rejectReason;

    @Schema(description = "申请时间")
    @JsonSerialize(using = DateToLongSerializer.class)
    private Date createdTime;
}
