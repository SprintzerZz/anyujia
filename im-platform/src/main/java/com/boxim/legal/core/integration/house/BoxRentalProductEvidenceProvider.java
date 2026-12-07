package com.boxim.legal.core.integration.house;

import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.house.domain.vo.HousePublishVO;
import com.boxim.legal.core.service.RentalProductEvidenceProvider;
import com.bx.implatform.mapper.HouseMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
public class BoxRentalProductEvidenceProvider implements RentalProductEvidenceProvider {
    private final LegalChatGateway chat;
    private final HouseMapper houses;
    @Override
    public Optional<HousePublishVO> snapshot(Long tenantId, Long conversationId) {
        var scope = chat.requireScope(tenantId, conversationId);
        if (scope.houseId() == null) return Optional.empty();
        var house = houses.selectById(scope.houseId());
        if (house == null) return Optional.empty();
        HousePublishVO vo = new HousePublishVO();
        vo.setPublishId(house.getId());
        vo.setHouseId(house.getId());
        vo.setTitle(house.getTitle());
        vo.setMonthlyRent(house.getPrice() == null ? null : BigDecimal.valueOf(house.getPrice()));
        vo.setDescription(house.getDescription());
        var matcher = Pattern.compile("押([一二三四五六七八九十\\d]+)付([一二三四五六七八九十\\d]+)")
                .matcher(house.getPayType() == null ? "" : house.getPayType());
        if (matcher.find()) {
            vo.setDepositMonths(months(matcher.group(1)));
            vo.setPaymentCycleMonths(months(matcher.group(2)));
        }
        return Optional.of(vo);
    }
    private Integer months(String value) {
        int index = "一二三四五六七八九十".indexOf(value);
        return index >= 0 ? index + 1 : Integer.valueOf(value);
    }
}
