package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "合同卡片消息内容")
public class ContractCardVO {

    private Long contractId;

    private Long houseId;

    private Long landlordId;

    private Long tenantId;

    private String title;

    private String coverImage;

    private Integer rentPrice;

    private String startDate;

    private String endDate;

    private Integer status;

    private String statusText;

    @Schema(description = "拒绝原因等附加说明")
    private String reason;
}
