package com.bx.implatform.vo;

import com.bx.imcommon.serializer.DateToLongSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

@Data
@Schema(description = "黑名单用户")
public class BlacklistVO {

    @Schema(description = "被拉黑的用户id")
    private Long userId;

    @Schema(description = "昵称")
    private String nickName;

    @Schema(description = "头像缩略图")
    private String headImage;

    @Schema(description = "拉黑时间")
    @JsonSerialize(using = DateToLongSerializer.class)
    private Date createdTime;

}
