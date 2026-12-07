package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;
import java.util.Date;

/**
 * 电子租赁合同。房东发起并签名,租客填写身份信息并签名后生成PDF
 */
@Data
@TableName("rent_contract")
public class Contract {

    @TableId
    private Long id;

    /**
     * 合同编号
     */
    private String contractNo;

    private Long houseId;

    private Long landlordId;

    private Long tenantId;

    /**
     * 房屋地址,签约时快照,房源后续修改不影响合同
     */
    private String houseAddress;

    /**
     * 户型面积,签约时快照
     */
    private String houseLayout;

    /**
     * 月租金(元)
     */
    private Integer rentPrice;

    /**
     * 押金(元)
     */
    private Integer deposit;

    private String payType;

    private LocalDate startDate;

    private LocalDate endDate;

    /**
     * 补充条款
     */
    private String terms;

    private String landlordName;

    private String landlordIdCard;

    private String landlordPhone;

    private String landlordSignUrl;

    private String tenantName;

    private String tenantIdCard;

    private String tenantPhone;

    private String tenantSignUrl;

    /**
     * 合同PDF在对象存储中的key。合同含身份证号,不对外暴露URL,只能通过鉴权接口下载
     */
    private String pdfKey;

    /**
     * 状态 ContractStatus
     */
    private Integer status;

    private String rejectReason;

    private Date signedTime;

    private Date createdTime;

    private Date updatedTime;
}
