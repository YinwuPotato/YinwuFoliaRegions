package io.yinwu.foliaregions;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** 在全局刷新任务中使用。每个区域每轮只采一次，按刷新轮次淘汰旧峰值和消失的区域。 */
final class RegionPeaks {
    private record Sample(long round, double value) {}
    private final Map<String, ArrayDeque<Sample>> history = new HashMap<>();
    private long round;
    private int window = 1;

    void beginRefresh(int samples) {
        window = Math.max(1, samples);
        round++;
        history.values().removeIf(q -> q.getLast().round() <= round - window);
    }

    double record(String region, double value) {
        ArrayDeque<Sample> q = history.computeIfAbsent(region, ignored -> new ArrayDeque<>());
        if (!q.isEmpty() && q.getLast().round() == round) return q.getFirst().value();
        double sample = Double.isFinite(value) ? Math.max(0, value) : 0;
        while (!q.isEmpty() && q.getFirst().round() <= round - window) q.removeFirst();
        // 之后的样本更大且更晚过期时，旧样本不再可能成为峰值。
        while (!q.isEmpty() && q.getLast().value() <= sample) q.removeLast();
        q.addLast(new Sample(round, sample));
        return q.getFirst().value();
    }

    int trackedRegions() {
        return history.size();
    }
}
