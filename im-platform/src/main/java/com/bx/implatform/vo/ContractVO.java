package com.bx.implatform.vo;

import com.bx.imcommon.serializer.DateToLongSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

@Data
@Schema(description = "电子合同VO,身份证号已脱敏")
public class ContractVO {

    private Long id;

    @Schema(description = "合同编号")
    private String contractNo;

    private Long houseId;

    private String houseTitle;

    private String houseCover;

    @Schema(description = "房屋地址")
    private String houseAddress;

    @Schema(description = "户型面积")
    private String houseLayout;

    private Long landlordId;

    private String landlordNickName;

    private String landlordName;

    private String landlordPhone;

    @Schema(description = "房东身份证号(脱敏)")
    private String landlordIdCard;

    private String landlordSignUrl;

    private Long tenantId;

    private String tenantNickName;

    private String tenantName;

    private String tenantPhone;

    @Schema(description = "租客身份证号(脱敏)")
    private String tenantIdCard;

    private String tenantSignUrl;

    private Integer rentPrice;

    private Integer deposit;

    private String payType;

    @Schema(description = "起租日期 yyyy-MM-dd")
    private String startDate;

    @Schema(description = "到期日期 yyyy-MM-dd")
    private String endDate;

    private String terms;

    @Schema(description = "状态 0:待租客签署 1:已签署 2:租客已拒绝 3:房东已撤销")
    private Integer status;

    private String statusText;

    private String rejectReason;

    @Schema(description = "是否已生成PDF")
    private Boolean hasPdf;

    @Schema(description = "租客是否已评价")
    private Boolean reviewed;

    @JsonSerialize(using = DateToLongSerializer.class)
    private Date signedTime;

    @JsonSerialize(using = DateToLongSerializer.class)
    private Date createdTime;
}
