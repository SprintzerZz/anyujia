package com.boxim.legal.api.domain.vo;

import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class LegalPassageVO {
    Long chunkId;
    Long sourceId;
    String title;
    String articleNumber;
    String text;
    String sourceUrl;
    Double score;
}
