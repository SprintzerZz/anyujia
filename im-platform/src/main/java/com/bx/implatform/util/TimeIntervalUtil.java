package com.bx.implatform.util;

import com.bx.implatform.entity.GroupMemberInterval;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.List;

/**
 * 群成员多段进退群可见时间区间的裁剪、归一化与合并工具。
 *
 * <p>每个区间表示为闭区间 {@code [start, end]}，其中 {@code end == null} 表示成员当前仍在群中（右无界）。
 */
public final class TimeIntervalUtil {

    public record TimeInterval(Date start, Date end) {
        public boolean contains(Date ts) {
            if (ts == null) {
                return false;
            }
            if (start != null && ts.before(start)) {
                return false;
            }
            return end == null || !ts.after(end);
        }
    }

    private TimeIntervalUtil() {
    }

    /**
     * 将原始进退群记录按保留期下界 {@code retentionMinDate} 裁剪，并按时间排序合并重叠/相邻区间。
     */
    public static List<TimeInterval> mergeAndClip(Collection<GroupMemberInterval> rawIntervals, Date retentionMinDate) {
        List<TimeInterval> clipped = new ArrayList<>();
        if (rawIntervals != null) {
            for (GroupMemberInterval raw : rawIntervals) {
                if (raw == null) {
                    continue;
                }
                Date start = raw.getJoinTime();
                Date end = raw.getQuitTime();
                if (start == null) {
                    start = retentionMinDate;
                } else if (retentionMinDate != null && start.before(retentionMinDate)) {
                    start = retentionMinDate;
                }
                if (end != null && start != null && end.before(start)) {
                    // 整个在群区间已早于历史保留期，丢弃
                    continue;
                }
                clipped.add(new TimeInterval(start, end));
            }
        }
        return merge(clipped);
    }

    public static List<TimeInterval> merge(List<TimeInterval> intervals) {
        if (intervals == null || intervals.isEmpty()) {
            return new ArrayList<>();
        }
        List<TimeInterval> sorted = new ArrayList<>(intervals);
        sorted.sort(Comparator.comparing(
                TimeInterval::start,
                Comparator.nullsFirst(Comparator.naturalOrder())
        ).thenComparing(
                TimeInterval::end,
                Comparator.nullsLast(Comparator.naturalOrder())
        ));

        List<TimeInterval> merged = new ArrayList<>();
        TimeInterval current = sorted.get(0);
        for (int i = 1; i < sorted.size(); i++) {
            TimeInterval next = sorted.get(i);
            if (current.end() == null) {
                // 当前区间已右无界，吸收所有后续区间
                continue;
            }
            if (next.start() == null || !next.start().after(current.end())) {
                Date newEnd = (next.end() == null)
                        ? null
                        : (next.end().after(current.end()) ? next.end() : current.end());
                current = new TimeInterval(current.start(), newEnd);
            } else {
                merged.add(current);
                current = next;
            }
        }
        merged.add(current);
        return merged;
    }

    public static boolean contains(List<TimeInterval> mergedIntervals, Date sendTime) {
        if (mergedIntervals == null || mergedIntervals.isEmpty() || sendTime == null) {
            return false;
        }
        for (TimeInterval iv : mergedIntervals) {
            if (iv.contains(sendTime)) {
                return true;
            }
        }
        return false;
    }

    public static Date earliestJoin(List<TimeInterval> mergedIntervals) {
        if (mergedIntervals == null || mergedIntervals.isEmpty()) {
            return null;
        }
        return mergedIntervals.get(0).start();
    }

    /** 返回成员所有区间均已退群时的最晚退群时间；若当前仍在群（末区间 end==null）则返回 null */
    public static Date latestQuit(List<TimeInterval> mergedIntervals) {
        if (mergedIntervals == null || mergedIntervals.isEmpty()) {
            return null;
        }
        return mergedIntervals.get(mergedIntervals.size() - 1).end();
    }
}
