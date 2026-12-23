package com.bx.implatform.util;

import com.bx.implatform.vo.SeqRangeVO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeqRangeUtilTest {

    @Test
    void merge_combinesAdjacentOverlappingAndDiscreteSeqNos() {
        List<SeqRangeVO> result = SeqRangeUtil.merge(
                List.of(new SeqRangeVO(1L, 5000L), new SeqRangeVO(5005L, 5007L)),
                List.of(5001L, 5004L, 5008L, 5012L, 5012L)
        );
        assertEquals(3, result.size());
        assertEquals(new SeqRangeVO(1L, 5001L), result.get(0));
        assertEquals(new SeqRangeVO(5004L, 5008L), result.get(1));
        assertEquals(new SeqRangeVO(5012L, 5012L), result.get(2));
    }

    @Test
    void merge_ignoresInvalidInputsAndReturnsEmpty() {
        List<SeqRangeVO> result = SeqRangeUtil.merge(
                List.of(new SeqRangeVO(10L, 5L)),
                List.of(0L, -1L)
        );
        assertTrue(result.isEmpty());
    }
}
