package com.anlandnext.awl;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

final class CameraPolicy {
    private CameraPolicy() {}

    static boolean supports(String[] ids, Set<Set<String>> groups) {
        Set<String> requested = new HashSet<>(Arrays.asList(ids));
        if (requested.isEmpty() || requested.contains(null) || requested.size() != ids.length) return false;
        if (requested.size() == 1) return true;
        if (groups != null) {
            for (Set<String> group : groups)
                if (group.containsAll(requested)) return true;
        }
        return false;
    }
}
