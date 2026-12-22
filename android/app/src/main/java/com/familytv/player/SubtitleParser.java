package com.familytv.player;

import java.util.ArrayList;
import java.util.List;

final class SubtitleParser {
    static final class Cue {
        final long start;
        final long end;
        final String text;

        Cue(long start, long end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    private SubtitleParser() {
    }

    static List<Cue> parse(String text) {
        List<Cue> cues = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) {
            return cues;
        }
        String[] blocks = text.replace("\r\n", "\n").split("\n\n+");
        for (String block : blocks) {
            String[] lines = block.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                int arrow = line.indexOf("-->");
                if (arrow < 0) {
                    continue;
                }
                String rightRaw = line.substring(arrow + 3).trim();
                int spaceAfterTime = rightRaw.indexOf(' ');
                if (spaceAfterTime > 0) {
                    rightRaw = rightRaw.substring(0, spaceAfterTime).trim();
                }
                long start = parseTime(line.substring(0, arrow).trim());
                long end = parseTime(rightRaw);
                StringBuilder cueText = new StringBuilder();
                for (int j = i + 1; j < lines.length; j++) {
                    String part = lines[j].trim();
                    if (part.isEmpty()) {
                        break;
                    }
                    if (cueText.length() > 0) {
                        cueText.append('\n');
                    }
                    cueText.append(part);
                }
                if (start >= 0 && end > start && cueText.length() > 0) {
                    cues.add(new Cue(start, end, cueText.toString()));
                }
                break;
            }
        }
        if (cues.isEmpty() && !text.contains("-->")) {
            cues.add(new Cue(0, Long.MAX_VALUE, text.trim()));
        }
        return cues;
    }

    static long parseTime(String value) {
        try {
            String normalized = value.replace(',', '.');
            String[] parts = normalized.split(":");
            if (parts.length < 2 || parts.length > 3) {
                return -1;
            }
            long hours = parts.length == 3 ? Long.parseLong(parts[0].trim()) : 0;
            long minutes = Long.parseLong(parts[parts.length - 2].trim());
            String secondText = parts[parts.length - 1].trim();
            long seconds;
            long millis;
            int dot = secondText.indexOf('.');
            if (dot >= 0) {
                seconds = Long.parseLong(secondText.substring(0, dot));
                StringBuilder fraction = new StringBuilder(secondText.substring(dot + 1));
                while (fraction.length() < 3) {
                    fraction.append('0');
                }
                millis = Long.parseLong(fraction.substring(0, 3));
            } else {
                seconds = Long.parseLong(secondText);
                millis = 0;
            }
            return ((hours * 60 + minutes) * 60 + seconds) * 1000 + millis;
        } catch (RuntimeException error) {
            return -1;
        }
    }
}
