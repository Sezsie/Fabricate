package com.sabbs.fabricate.planner;

import net.minecraft.resources.ResourceLocation;

import java.util.List;

/**
 * Matching for the id-list config options. An entry is one of:
 * <ul>
 *   <li>{@code "*"} - matches everything;</li>
 *   <li>{@code "namespace:*"} - matches every id in that namespace;</li>
 *   <li>{@code "namespace:path"} - matches that exact id.</li>
 * </ul>
 * Entries are trimmed and compared case-insensitively, since ids are always
 * lowercase and a stray capital in a hand-edited config shouldn't silently
 * disable the entry.
 */
public final class IdPatterns {

    private IdPatterns() {}

    public static boolean matchesAny(List<? extends String> patterns, ResourceLocation id) {
        if (patterns == null || patterns.isEmpty() || id == null) {
            return false;
        }
        String full = id.toString();
        String namespace = id.getNamespace();
        for (String raw : patterns) {
            if (raw == null) continue;
            String p = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (p.isEmpty()) continue;
            if (p.equals("*")) return true;
            if (p.endsWith(":*")) {
                if (p.substring(0, p.length() - 2).equals(namespace)) return true;
            } else if (p.equals(full)) {
                return true;
            }
        }
        return false;
    }
}
