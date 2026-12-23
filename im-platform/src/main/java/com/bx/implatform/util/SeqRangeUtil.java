package com.bx.implatform.util;

import com.bx.implatform.vo.SeqRangeVO;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * 序号闭区间归一化与合并工具，将离散或相邻的跳过序号合并为紧凑区间列表
 */
public final class SeqRangeUtil {

    private SeqRangeUtil() {
    }

    public static List<SeqRangeVO> merge(Collection<SeqRangeVO> baseRanges, Collection<Long> singleSeqNos) {
        List<SeqRangeVO> all = new ArrayList<>();
        if (baseRanges != null) {
            for (SeqRangeVO range : baseRanges) {
                if (range != null && range.getStart() != null && range.getEnd() != null
                        && range.getStart() <= range.getEnd()) {
                    all.add(new SeqRangeVO(range.getStart(), range.getEnd()));
                }
            }
        }
        if (singleSeqNos != null) {
            for (Long seqNo : singleSeqNos) {
                if (seqNo != null && seqNo > 0) {
                    all.add(new SeqRangeVO(seqNo, seqNo));
                }
            }
        }
        if (all.isEmpty()) {
            return new ArrayList<>();
        }
        all.sort(Comparator.comparingLong(SeqRangeVO::getStart).thenComparingLong(SeqRangeVO::getEnd));
        List<SeqRangeVO> merged = new ArrayList<>();
        SeqRangeVO current = all.get(0);
        for (int i = 1; i < all.size(); i++) {
            SeqRangeVO next = all.get(i);
            if (next.getStart() <= current.getEnd() + 1) {
                current.setEnd(Math.max(current.getEnd(), next.getEnd()));
            } else {
                merged.add(current);
                current = next;
            }
        }
        merged.add(current);
        return merged;
    }
}
