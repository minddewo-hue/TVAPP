package com.familytv.player;

import java.util.*;

final class HomeRows {
    final List<String> recent = new ArrayList<>();
    final List<String> picks = new ArrayList<>();
    final Map<String,Integer> topics = new LinkedHashMap<>();
    private final Map<String,Long> times = new HashMap<>();
    private final Set<String> seen = new HashSet<>();

    void add(String id, String topic, boolean played, long position, long updated, boolean featured) {
        if (!seen.add(id)) return;
        Integer count = topics.get(topic);
        topics.put(topic, count == null ? 1 : count + 1);
        if (played) return;
        if (position > 0) {
            times.put(id, updated);
            recent.add(id);
        } else if (featured && picks.size() < 16) picks.add(id);
    }

    void finish() {
        Collections.sort(recent, (a,b) -> Long.compare(times.get(b), times.get(a)));
        if (recent.size() > 10) recent.subList(10, recent.size()).clear();
    }

    static final class Position {
        String row, tag;
        int column, y;
        final Map<String,Integer> offsets = new HashMap<>();

        String target(Map<String,List<String>> rows) {
            for (List<String> tags : rows.values()) if (tags.contains(tag)) return tag;
            List<String> near = rows.get(row);
            if (near == null || near.isEmpty()) near = rows.values().iterator().next();
            return near.get(near == rows.get(row) ? Math.min(column, near.size()-1) : 0);
        }
    }
}
