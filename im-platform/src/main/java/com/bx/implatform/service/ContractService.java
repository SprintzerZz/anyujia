package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.ContractCreateDTO;
import com.bx.implatform.dto.ContractRejectDTO;
import com.bx.implatform.dto.ContractSignDTO;
import com.bx.implatform.entity.Contract;
import com.bx.implatform.vo.ContractCandidateVO;
import com.bx.implatform.vo.ContractVO;
import com.bx.implatform.vo.PageVO;

import java.util.List;

public interface ContractService extends IService<Contract> {

    /**
     * 可签约租客:咨询过或预约过该房源的用户
     *
     * @param houseId 房源id
     * @return 租客列表
     */
    List<ContractCandidateVO> findCandidates(Long houseId);

    /**
     * 房东发起合同并签名,租客收到合同卡片和通知
     *
     * @param dto 合同信息
     * @return 合同
     */
    ContractVO create(ContractCreateDTO dto);

    /**
     * 租客填写身份信息并签名,生成合同PDF
     *
     * @param dto 签署信息
     * @return 合同
     */
    ContractVO sign(ContractSignDTO dto);

    /**
     * 租客拒签
     *
     * @param dto 拒签原因
     */
    void reject(ContractRejectDTO dto);

    /**
     * 房东撤销待签署的合同
     *
     * @param id 合同id
     */
    void cancel(Long id);

    /**
     * 合同详情,仅合同双方和管理员可见
     *
     * @param id 合同id
     * @return 合同
     */
    ContractVO findById(Long id);

    /**
     * 下载合同PDF,仅合同双方和管理员可下载
     *
     * @param id 合同id
     * @return PDF内容
     */
    byte[] loadPdf(Long id);

    PageVO<ContractVO> findAsTenant(Integer status, Long pageNo, Long pageSize);

    PageVO<ContractVO> findAsLandlord(Integer status, Long pageNo, Long pageSize);
}
