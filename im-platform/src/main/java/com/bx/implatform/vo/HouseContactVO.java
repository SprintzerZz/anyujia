package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "联系房东结果")
public class HouseContactVO {

    @Schema(description = "房东信息")
    private FriendVO landlord;

    @Schema(description = "本次发送的房源卡片消息,未发送时为空")
    private PrivateMessageVO cardMessage;
}
