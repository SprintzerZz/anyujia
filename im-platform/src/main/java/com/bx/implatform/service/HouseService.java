package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.HouseDTO;
import com.bx.implatform.dto.HouseMapQueryDTO;
import com.bx.implatform.dto.HouseQueryDTO;
import com.bx.implatform.dto.ReviewDTO;
import com.bx.implatform.entity.House;
import com.bx.implatform.vo.HouseContactVO;
import com.bx.implatform.vo.HouseMapVO;
import com.bx.implatform.vo.HouseVO;
import com.bx.implatform.vo.PageVO;

import java.util.List;

public interface HouseService extends IService<House> {

    /**
     * 发布房源,发布后进入待审核状态
     *
     * @param dto 房源信息
     * @return 房源id
     */
    Long publish(HouseDTO dto);

    /**
     * 编辑房源,编辑后重新进入待审核状态
     *
     * @param dto 房源信息
     */
    void modify(HouseDTO dto);

    /**
     * 下架房源
     *
     * @param id 房源id
     */
    void offline(Long id);

    /**
     * 重新上架已下架的房源
     *
     * @param id 房源id
     */
    void online(Long id);

    /**
     * 删除房源
     *
     * @param id 房源id
     */
    void delete(Long id);

    /**
     * 查询我发布的房源
     *
     * @param pageNo   页码
     * @param pageSize 每页条数
     * @return 房源列表
     */
    PageVO<HouseVO> findMine(Long pageNo, Long pageSize, Integer status);

    /**
     * 搜索已上架的房源
     *
     * @param dto 查询条件
     * @return 房源列表
     */
    PageVO<HouseVO> search(HouseQueryDTO dto);

    /**
     * 地图找房:查询可视区域内已上架的房源
     *
     * @param dto 地图范围和筛选条件
     * @return 房源标记,最多200条
     */
    List<HouseMapVO> findForMap(HouseMapQueryDTO dto);

    /**
     * 房源详情。已上架房源所有人可见,其他状态仅房东本人和管理员可见
     *
     * @param id 房源id
     * @return 房源详情
     */
    HouseVO findById(Long id);

    HouseVO chatSummary(Long id);

    /**
     * 管理员查询待审核房源
     *
     * @param pageNo   页码
     * @param pageSize 每页条数
     * @return 房源列表
     */
    PageVO<HouseVO> findPending(Long pageNo, Long pageSize);

    /**
     * 管理员审核房源
     *
     * @param dto 审核结果
     */
    void review(ReviewDTO dto);

    /**
     * 联系房东:自动与房东成为好友,记录咨询,并向房东发送房源卡片
     *
     * @param id 房源id
     * @return 房东信息和房源卡片消息
     */
    HouseContactVO contact(Long id);

    /**
     * 转换为VO并填充房东昵称和头像,保持传入顺序
     *
     * @param houses 房源列表
     * @return VO列表
     */
    List<HouseVO> buildVOs(List<House> houses);
}
