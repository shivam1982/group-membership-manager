package com.crawler.membership;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ScaleGroupMembershipTest extends BaseGroupMembershipTest {
    private static final int NUM_USERS = 1_000_000;
    private static final int NUM_GROUPS = 100_000;
    private static final int MEMBERS_PER_GROUP = 15;
    private static final int NESTING_PROBABILITY_PCT = 20;
    private static final int BATCH_SIZE = 1000;
    private final Map<String, List<String>> parentToChildren = new HashMap<>();

    @Test @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void testScaleInsertionAndRetrieval() {
        System.out.println("=== Scale Test: " + NUM_USERS + " users, " + NUM_GROUPS + " groups ===\n");
        System.out.println("--- Phase 1: User-to-Group Insertion ---");
        long t0 = System.currentTimeMillis();
        int userEdges = insertUserMemberships();
        long userMs = System.currentTimeMillis() - t0;
        System.out.printf("  Inserted %,d user edges in %,d ms (%.1f edges/sec)%n", userEdges, userMs, (userEdges * 1000.0) / userMs);
        System.out.println("\n--- Phase 2: Group-to-Group Nesting ---");
        long t1 = System.currentTimeMillis();
        int nestEdges = insertGroupNesting();
        long nestMs = System.currentTimeMillis() - t1;
        System.out.printf("  Inserted %,d nesting edges in %,d ms (%.1f edges/sec)%n", nestEdges, nestMs, (nestEdges * 1000.0) / Math.max(nestMs, 1));
        int totalEdges = userEdges + nestEdges;
        long totalMs = userMs + nestMs;
        System.out.printf("\n  TOTAL: %,d edges in %,d ms (%.1f edges/sec)%n", totalEdges, totalMs, (totalEdges * 1000.0) / totalMs);
        long rowCount = dao.getRowCount();
        System.out.printf("  Row count: %,d (expected up to %,d, diff due to upsert dedup)%n", rowCount, totalEdges);
        assertTrue(rowCount > 0 && rowCount <= totalEdges, "Row count should be positive and <= inserted edges");
        System.out.println("\n--- Phase 3: Nesting Depth Analysis ---");
        analyzeNestingDepth();
        measureRetrievalLatency();
        measureDepthCorrelatedLatency();
    }

    private int insertUserMemberships() {
        Random rng = new Random(42);
        List<MembershipEdge> batch = new ArrayList<>(BATCH_SIZE);
        int total = 0;
        long phaseStart = System.currentTimeMillis();
        List<Long> batchMs = new ArrayList<>();
        for (int g = 0; g < NUM_GROUPS; g++) {
            String group = "group_" + g;
            for (int m = 0; m < MEMBERS_PER_GROUP; m++) {
                batch.add(new MembershipEdge(group, "user_" + rng.nextInt(NUM_USERS), MemberType.USER));
                if (batch.size() >= BATCH_SIZE) {
                    long t = System.nanoTime();
                    dao.addMemberships(batch);
                    batchMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t));
                    total += batch.size();
                    batch.clear();
                    if (total % 100_000 == 0) {
                        long elapsed = System.currentTimeMillis() - phaseStart;
                        System.out.printf("    %,d edges (%,d ms, %.1f edges/sec)%n", total, elapsed, (total * 1000.0) / elapsed);
                    }
                }
            }
        }
        if (!batch.isEmpty()) { dao.addMemberships(batch); total += batch.size(); }
        long[] arr = batchMs.stream().mapToLong(Long::longValue).toArray();
        System.out.println("  Batch write latency (per " + BATCH_SIZE + " edges):");
        printLatencyStats("Batch write", arr);
        return total;
    }

    private int insertGroupNesting() {
        Random rng = new Random(42);
        List<MembershipEdge> batch = new ArrayList<>(BATCH_SIZE);
        int total = 0;
        for (int g = 0; g < NUM_GROUPS; g++) {
            if (rng.nextInt(100) < NESTING_PROBABILITY_PCT) {
                int pid = rng.nextInt(NUM_GROUPS);
                if (pid != g) {
                    String parent = "group_" + pid, child = "group_" + g;
                    batch.add(new MembershipEdge(parent, child, MemberType.GROUP));
                    parentToChildren.computeIfAbsent(parent, k -> new ArrayList<>()).add(child);
                }
            }
            if (batch.size() >= BATCH_SIZE) { dao.addMemberships(batch); total += batch.size(); batch.clear(); }
        }
        if (!batch.isEmpty()) { dao.addMemberships(batch); total += batch.size(); }
        return total;
    }

    private void analyzeNestingDepth() {
        Set<String> allChildren = new HashSet<>();
        for (List<String> ch : parentToChildren.values()) allChildren.addAll(ch);
        Set<String> roots = new HashSet<>(parentToChildren.keySet());
        roots.removeAll(allChildren);
        int maxDepth = 0; String deepestChain = "";
        Map<Integer, Integer> depthHist = new TreeMap<>();
        for (String root : roots) {
            Deque<Object[]> stack = new ArrayDeque<>();
            stack.push(new Object[]{root, root, 1});
            Set<String> visited = new HashSet<>();
            while (!stack.isEmpty()) {
                Object[] cur = stack.pop();
                String node = (String) cur[0]; String path = (String) cur[1]; int depth = (int) cur[2];
                if (!visited.add(node)) continue;
                depthHist.merge(depth, 1, Integer::sum);
                if (depth > maxDepth) { maxDepth = depth; deepestChain = path; }
                for (String child : parentToChildren.getOrDefault(node, List.of()))
                    if (!visited.contains(child)) stack.push(new Object[]{child, path + " -> " + child, depth + 1});
            }
        }
        System.out.printf("  Groups with children: %,d | Root groups: %,d | Max depth: %d%n", parentToChildren.size(), roots.size(), maxDepth);
        System.out.printf("  Deepest chain: %s%n", deepestChain.length() > 200 ? deepestChain.substring(0, 200) + "..." : deepestChain);
        System.out.println("  Depth distribution:");
        for (var e : depthHist.entrySet()) System.out.printf("    Depth %2d: %,d groups%n", e.getKey(), e.getValue());
    }

    private void measureRetrievalLatency() {
        Random rng = new Random(123); int n = 100;
        System.out.println("\n--- Direct Membership Lookup Latency ---");
        long[] dLat = new long[n]; int[] dCnt = new int[n];
        for (int i = 0; i < n; i++) {
            String uid = "user_" + rng.nextInt(NUM_USERS);
            long t = System.nanoTime();
            List<String> groups = dao.getDirectGroupsForMember(uid);
            dLat[i] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t); dCnt[i] = groups.size();
        }
        printLatencyStats("Direct lookup", dLat);
        System.out.printf("    Avg direct groups: %.1f%n", IntStream.of(dCnt).average().orElse(0));
        System.out.println("\n--- Transitive Membership Resolution Latency ---");
        long[] tLat = new long[n]; int[] tCnt = new int[n];
        for (int i = 0; i < n; i++) {
            String uid = "user_" + rng.nextInt(NUM_USERS);
            long t = System.nanoTime();
            Set<String> m = dao.resolveTransitiveMemberships(uid);
            tLat[i] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t); tCnt[i] = m.size();
        }
        printLatencyStats("Transitive resolution", tLat);
        System.out.printf("    Avg memberships resolved: %.1f%n", IntStream.of(tCnt).average().orElse(0));
        System.out.println("\n--- Resolve All Users in Group Latency ---");
        long[] gLat = new long[n]; int[] gCnt = new int[n];
        for (int i = 0; i < n; i++) {
            String gid = "group_" + rng.nextInt(NUM_GROUPS);
            long t = System.nanoTime();
            Set<String> users = dao.resolveAllUsersInGroup(gid);
            gLat[i] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t); gCnt[i] = users.size();
        }
        printLatencyStats("Group user resolution", gLat);
        System.out.printf("    Avg users per group: %.1f%n", IntStream.of(gCnt).average().orElse(0));
    }

    private void measureDepthCorrelatedLatency() {
        System.out.println("\n--- Depth-Correlated Transitive Resolution Latency ---");
        Set<String> allChildren = new HashSet<>();
        for (List<String> ch : parentToChildren.values()) allChildren.addAll(ch);
        Set<String> roots = new HashSet<>(parentToChildren.keySet());
        roots.removeAll(allChildren);
        Map<Integer, List<String>> groupsByDepth = new HashMap<>();
        for (String root : roots) {
            Deque<Object[]> q = new ArrayDeque<>();
            q.add(new Object[]{root, 1});
            Set<String> visited = new HashSet<>();
            while (!q.isEmpty()) {
                Object[] cur = q.poll();
                String node = (String) cur[0]; int depth = (int) cur[1];
                if (!visited.add(node)) continue;
                groupsByDepth.computeIfAbsent(depth, k -> new ArrayList<>()).add(node);
                for (String child : parentToChildren.getOrDefault(node, List.of()))
                    if (!visited.contains(child)) q.add(new Object[]{child, depth + 1});
            }
        }
        int samplesPerDepth = 10; Random rng = new Random(999);
        for (var entry : new TreeMap<>(groupsByDepth).entrySet()) {
            int depth = entry.getKey(); List<String> groups = entry.getValue();
            long[] lat = new long[samplesPerDepth]; int[] cnt = new int[samplesPerDepth]; int measured = 0;
            for (int i = 0; i < samplesPerDepth * 3 && measured < samplesPerDepth; i++) {
                String group = groups.get(rng.nextInt(groups.size()));
                List<MembershipEdge> members = dao.getDirectMembers(group);
                Optional<String> user = members.stream().filter(e -> e.memberType() == MemberType.USER).map(MembershipEdge::member).findFirst();
                if (user.isEmpty()) continue;
                long t = System.nanoTime();
                Set<String> m = dao.resolveTransitiveMemberships(user.get());
                lat[measured] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t); cnt[measured] = m.size(); measured++;
            }
            if (measured > 0) {
                long[] trimmed = Arrays.copyOf(lat, measured); Arrays.sort(trimmed);
                long sum = 0; for (long l : trimmed) sum += l;
                double avgGrp = IntStream.of(Arrays.copyOf(cnt, measured)).average().orElse(0);
                System.out.printf("  Depth %2d: avg %,4d ms | p50 %,4d ms | p99 %,4d ms | avg groups: %.1f (n=%d)%n",
                    depth, sum / measured, trimmed[measured / 2], trimmed[Math.min((int)(measured * 0.99), measured - 1)], avgGrp, measured);
            }
        }
    }

    private void printLatencyStats(String label, long[] latencies) {
        Arrays.sort(latencies);
        long sum = 0; for (long l : latencies) sum += l;
        System.out.printf("    %s (n=%d):%n", label, latencies.length);
        System.out.printf("      Min: %,d ms | P50: %,d ms | P90: %,d ms | P99: %,d ms | Max: %,d ms | Avg: %,d ms%n",
            latencies[0], latencies[latencies.length / 2], latencies[(int)(latencies.length * 0.9)],
            latencies[(int)(latencies.length * 0.99)], latencies[latencies.length - 1], sum / latencies.length);
    }
}
