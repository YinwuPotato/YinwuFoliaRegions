package io.yinwu.foliaregions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把一个「区块集合」描成闭合多边形（可以带洞）。
 *
 * <p>做法：把每个区块看成一格正方形，只保留"邻格不属于区域"的边，并按统一绕向串成闭环；
 * 然后把共线的中间点去掉、按带符号面积区分外环（正）与洞（负），最后把洞归到包含它的外环。</p>
 *
 * <p>这样画出来的框就是区域**实际所辖的区块**，而不是外接矩形。</p>
 */
final class RegionOutline {

    /** 一个区块集合描出的多边形：外环 + 若干洞（都已是方块坐标）。 */
    record Outline(double[] outer, List<double[]> holes) {
    }

    /** 网格坐标 → 打包键（与 MC 的 long 打包无关，这里只做本类内部的集合键）。 */
    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    private record Point(double x, double z) {
    }

    private RegionOutline() {
    }

    /**
     * @param packedChunks MC 打包格式的区块坐标数组（低 32 位 x、高 32 位 z）
     * @param blockSize   一个区块的边长（通常 16）
     */
    static List<Outline> trace(long[] packedChunks, double blockSize) {
        Set<Long> owned = new HashSet<>();
        for (long packed : packedChunks) {
            owned.add(key((int) packed, (int) (packed >>> 32)));
        }
        if (owned.isEmpty()) {
            return List.of();
        }

        // 保留"外部边界"的有向边：沿行进方向，区域始终在右手侧。
        // 注意：getOwnedPackedChunkPositions() 返回的数组可能有重复条目，
        // 必须按去重后的集合生成边，否则同一区块会被加多条边、串环时被拆成一堆小环。
        Map<Point, Deque<Point>> outgoing = new LinkedHashMap<>();
        for (long cell : owned) {
            int chunkX = (int) (cell >>> 32);
            int chunkZ = (int) cell;
            double x0 = chunkX * blockSize;
            double x1 = x0 + blockSize;
            double z0 = chunkZ * blockSize;
            double z1 = z0 + blockSize;
            if (!owned.contains(key(chunkX, chunkZ - 1))) edge(outgoing, new Point(x0, z0), new Point(x1, z0));
            if (!owned.contains(key(chunkX + 1, chunkZ))) edge(outgoing, new Point(x1, z0), new Point(x1, z1));
            if (!owned.contains(key(chunkX, chunkZ + 1))) edge(outgoing, new Point(x1, z1), new Point(x0, z1));
            if (!owned.contains(key(chunkX - 1, chunkZ))) edge(outgoing, new Point(x0, z1), new Point(x0, z0));
        }

        List<List<Point>> outerLoops = new ArrayList<>();
        List<List<Point>> holeLoops = new ArrayList<>();
        for (Point start : new ArrayList<>(outgoing.keySet())) {
            Deque<Point> queue = outgoing.get(start);
            while (queue != null && !queue.isEmpty()) {
                List<Point> loop = new ArrayList<>();
                Point current = start;
                Point next = queue.poll();
                loop.add(current);
                current = next;
                int guard = 0;
                while (current != null && !current.equals(start) && guard++ < 200_000) {
                    loop.add(current);
                    Deque<Point> following = outgoing.get(current);
                    current = (following == null || following.isEmpty()) ? null : following.poll();
                }
                if (current == null) {
                    break;   // 开链（只可能在数据被并发改动时出现），放弃这条
                }
                List<Point> simplified = simplify(loop);
                if (simplified.size() < 4) {
                    continue;
                }
                if (signedArea(simplified) >= 0) {
                    outerLoops.add(simplified);
                } else {
                    holeLoops.add(simplified);
                }
            }
        }

        List<Outline> outlines = new ArrayList<>();
        List<List<double[]>> assignedHoles = new ArrayList<>();
        for (List<Point> outer : outerLoops) {
            outlines.add(new Outline(toArray(outer), new ArrayList<>()));
            assignedHoles.add(new ArrayList<>());
        }
        for (List<Point> hole : holeLoops) {
            for (int index = 0; index < outerLoops.size(); index++) {
                if (contains(outerLoops.get(index), hole.get(0))) {
                    assignedHoles.get(index).add(toArray(hole));
                    break;
                }
            }
        }
        List<Outline> result = new ArrayList<>();
        for (int index = 0; index < outlines.size(); index++) {
            result.add(new Outline(outlines.get(index).outer(), assignedHoles.get(index)));
        }
        return result;
    }

    private static void edge(Map<Point, Deque<Point>> outgoing, Point from, Point to) {
        outgoing.computeIfAbsent(from, ignored -> new ArrayDeque<>()).add(to);
    }

    /** 去掉共线的中间点，减少顶点数量。 */
    private static List<Point> simplify(List<Point> loop) {
        List<Point> result = new ArrayList<>();
        int size = loop.size();
        for (int index = 0; index < size; index++) {
            Point previous = loop.get((index - 1 + size) % size);
            Point current = loop.get(index);
            Point next = loop.get((index + 1) % size);
            double cross = (current.x - previous.x) * (next.z - current.z)
                    - (current.z - previous.z) * (next.x - current.x);
            if (Math.abs(cross) > 1.0E-9) {
                result.add(current);
            }
        }
        return result;
    }

    /** 鞋带公式：正负表示绕向。 */
    private static double signedArea(List<Point> loop) {
        double sum = 0.0D;
        for (int index = 0; index < loop.size(); index++) {
            Point a = loop.get(index);
            Point b = loop.get((index + 1) % loop.size());
            sum += a.x * b.z - b.x * a.z;
        }
        return sum / 2.0D;
    }

    /** 射线法判断点是否在多边形内。 */
    private static boolean contains(List<Point> loop, Point point) {
        boolean inside = false;
        for (int index = 0, previous = loop.size() - 1; index < loop.size(); previous = index++) {
            Point a = loop.get(index);
            Point b = loop.get(previous);
            if ((a.z > point.z) != (b.z > point.z)
                    && point.x < (b.x - a.x) * (point.z - a.z) / (b.z - a.z) + a.x) {
                inside = !inside;
            }
        }
        return inside;
    }

    private static double[] toArray(List<Point> loop) {
        double[] flat = new double[loop.size() * 2];
        for (int index = 0; index < loop.size(); index++) {
            flat[index * 2] = loop.get(index).x;
            flat[index * 2 + 1] = loop.get(index).z;
        }
        return flat;
    }
}
