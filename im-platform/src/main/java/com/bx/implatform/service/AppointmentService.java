package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.AppointmentDTO;
import com.bx.implatform.dto.AppointmentRejectDTO;
import com.bx.implatform.entity.Appointment;
import com.bx.implatform.vo.AppointmentVO;
import com.bx.implatform.vo.PageVO;

public interface AppointmentService extends IService<Appointment> {

    /**
     * 租客预约看房。会自动与房东成为好友,并在聊天中发送预约卡片
     */
    AppointmentVO create(AppointmentDTO dto);

    /**
     * 房东确认预约
     */
    void confirm(Long id);

    /**
     * 房东拒绝预约
     */
    void reject(AppointmentRejectDTO dto);

    /**
     * 租客取消预约
     */
    void cancel(Long id);

    /**
     * 我发起的预约(租客视角)
     *
     * @param status 状态,为空查全部
     */
    PageVO<AppointmentVO> findAsTenant(Integer status, Long pageNo, Long pageSize);

    /**
     * 我收到的预约(房东视角)
     *
     * @param status 状态,为空查全部
     */
    PageVO<AppointmentVO> findAsLandlord(Integer status, Long pageNo, Long pageSize,
        Long startTime, Long endTime, Long appointmentId);
}
