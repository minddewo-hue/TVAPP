package com.familytv.player;

import java.util.*;

public class HomeRowsSmoke {
    public static void main(String[] args) {
        HomeRows rows = new HomeRows();
        for (int n = 0; n < 24; n++) rows.add("v" + n, "topic", false, 0, 0, true);
        rows.add("v1", "topic", false, 0, 0, true);
        rows.add("old", "topic", false, 50, 12, true);
        rows.add("new", "topic", false, 40, 36, true);
        rows.add("done", "topic", true, 80, 40, true);
        rows.finish();
        if (!rows.recent.equals(Arrays.asList("new", "old")) || rows.picks.size() != 16
                || rows.topics.get("topic") != 27) throw new AssertionError();
        Map<String, List<String>> shelves = new LinkedHashMap<>();
        shelves.put("resume", rows.recent);
        shelves.put("featured", rows.picks);
        HomeRows.Position p = new HomeRows.Position();
        if (!"new".equals(p.target(shelves))) throw new AssertionError();
        p.row = "featured";
        p.tag = "v9";
        p.column = 9;
        if (!"v9".equals(p.target(shelves))) throw new AssertionError();
        rows.picks.remove("v9");
        if (!"v10".equals(p.target(shelves))) throw new AssertionError();
        shelves.remove("featured");
        if (!"new".equals(p.target(shelves))) throw new AssertionError();
        if (p.target(Collections.emptyMap()) != null) throw new AssertionError("empty guard");
        System.out.println("home rows ok");
    }
}
