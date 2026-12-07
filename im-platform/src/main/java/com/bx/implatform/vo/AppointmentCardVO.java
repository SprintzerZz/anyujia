package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Serialized as the content of an APPOINTMENT_CARD private message. It is a snapshot taken when the status
 * changed; the client re-loads the appointment list to see the current status.
 */
@Data
@Schema(description = "预约看房卡片消息内容")
public class AppointmentCardVO {

    @Schema(description = "预约id")
    private Long appointmentId;

    @Schema(description = "房源id")
    private Long houseId;

    @Schema(description = "租客id,前端据此判断自己是租客还是房东")
    private Long tenantId;

    @Schema(description = "房源标题")
    private String title;

    @Schema(description = "房源封面")
    private String coverImage;

    @Schema(description = "看房时间,毫秒时间戳")
    private Long appointTime;

    @Schema(description = "状态 0:待确认 1:已确认 2:已拒绝 3:已取消")
    private Integer status;

    @Schema(description = "状态描述")
    private String statusText;

    @Schema(description = "备注或拒绝原因")
    private String reason;
}
