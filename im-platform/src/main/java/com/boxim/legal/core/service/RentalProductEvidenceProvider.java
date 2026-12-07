package com.boxim.legal.core.service;

import com.boxim.legal.house.domain.vo.HousePublishVO;
import java.util.Optional;

public interface RentalProductEvidenceProvider {
    Optional<HousePublishVO> snapshot(Long tenantId, Long conversationId);
}
