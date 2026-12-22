package com.familytv.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class HomeRows {
    final List<String> recent = new ArrayList<>();
    final List<String> picks = new ArrayList<>();
    final Map<String, Integer> topics = new LinkedHashMap<>();
    private final Map<String, Long> times = new HashMap<>();
    private final Set<String> seen = new HashSet<>();

    void add(String id, String topic, boolean played, long position, long updated, boolean featured) {
        if (id == null || id.isEmpty() || !seen.add(id)) return;
        String safeTopic = topic == null || topic.isEmpty() ? "更多发现" : topic;
        Integer count = topics.get(safeTopic);
        topics.put(safeTopic, count == null ? 1 : count + 1);
        if (played) return;
        if (position > 0) {
            times.put(id, updated);
            recent.add(id);
        } else if (featured && picks.size() < 16) {
            picks.add(id);
        }
    }

    void finish() {
        Collections.sort(recent, (a, b) -> Long.compare(times.get(b), times.get(a)));
        if (recent.size() > 10) recent.subList(10, recent.size()).clear();
    }

    static final class Position {
        String row, tag;
        int column, y;
        final Map<String, Integer> offsets = new HashMap<>();

        String target(Map<String, List<String>> rows) {
            if (rows == null || rows.isEmpty()) return null;
            if (tag != null) {
                for (List<String> tags : rows.values()) {
                    if (tags != null && tags.contains(tag)) return tag;
                }
            }
            List<String> near = row == null ? null : rows.get(row);
            if (near != null && !near.isEmpty()) {
                int idx = Math.max(0, Math.min(column, near.size() - 1));
                return near.get(idx);
            }
            for (List<String> candidate : rows.values()) {
                if (candidate != null && !candidate.isEmpty()) {
                    return candidate.get(0);
                }
            }
            return null;
        }
    }
}
