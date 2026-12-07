package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 房东认证申请
 */
@Data
@TableName("rent_landlord_apply")
public class LandlordApply {

    @TableId
    private Long id;

    /**
     * 申请用户id
     */
    private Long userId;

    /**
     * 真实姓名
     */
    private String realName;

    /**
     * 联系电话
     */
    private String phone;

    /**
     * 身份证号
     */
    private String idCardNo;

    /**
     * 房产证或租赁授权书图片
     */
    private String proofImage;

    /**
     * 状态 ReviewStatus
     */
    private Integer status;

    /**
     * 驳回原因
     */
    private String rejectReason;

    /**
     * 审核管理员id
     */
    private Long reviewerId;

    /**
     * 审核时间
     */
    private Date reviewTime;

    /**
     * 申请时间
     */
    private Date createdTime;

}
