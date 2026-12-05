package com.anland.consumer;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Lists the running containers that publish an Anland socket. */
final class DroidspacesAnland {
    private static final String HOME = "/data/local/Droidspaces";
    private static final String CLI = HOME + "/bin/droidspaces";
    private static final Pattern SOCKET = Pattern.compile(HOME + "/Net/anland-[0-9a-fA-F]{32}\\.sock");
    private static final SuCommand.SuRunner ROOT = new SuCommand.SuRunner(64 * 1024);

    // The CLI runs as root. Its executable and every parent must be trusted.
    private static final String SHOW = "for entry in /data /data/local " + HOME + " " + HOME + "/bin " + CLI
            + "; do [ ! -L \"$entry\" ] || exit 1;"
            + " if [ ! -e \"$entry\" ]; then printf '%s\\n' '{\"running\":[]}'; exit 0; fi;"
            + " info=$(/system/bin/stat -c '%u %g %a' \"$entry\") || exit 1;"
            + " set -- $info; [ \"$#\" -eq 3 ] || exit 1;"
            + " mode=$((8#$3)); [ $((mode & 8#2)) -eq 0 ] || exit 1;"
            + " if [ \"$entry\" = /data ]; then"
            + "   [ \"$1\" = 0 ] || [ \"$1\" = 1000 ] || exit 1;"
            + "   [ $((mode & 8#20)) -eq 0 ] || [ \"$2\" = 0 ] || [ \"$2\" = 1000 ] || exit 1;"
            + " else [ \"$1\" = 0 ] && [ $((mode & 8#20)) -eq 0 ] || exit 1; fi;"
            + " done; [ -f " + CLI + " ] && [ -x " + CLI + " ] && exec " + CLI + " --json show";

    private DroidspacesAnland() {}

    /**
     * Runs one containment-checked discovery pass. The raw result is kept so a caller
     * can tell a broken {@code su} apart from a CLI that ran and reported a failure.
     */
    static SuCommand.CommandResult show() {
        return ROOT.run(SHOW, 5000);
    }

    /** Keys are socket paths. A null result means the probe itself failed. */
    static Map<String, String> runningSessions(SuCommand.CommandResult probe) {
        return probe.isClean() ? parseSessions(probe.stdout) : null;
    }

    /** Keys are socket paths. A null result means the output was not a container list. */
    static Map<String, String> parseSessions(String json) {
        Map<String, String> sessions = new LinkedHashMap<>();
        try {
            Object running = new JSONObject(json).get("running");
            if (running == JSONObject.NULL)
                return sessions;
            if (!(running instanceof JSONArray))
                return null;
            JSONArray containers = (JSONArray) running;
            for (int i = 0; i < containers.length(); i++) {
                JSONObject container = containers.optJSONObject(i);
                if (container == null)
                    continue;
                Object name = container.opt("name");
                Object socket = container.opt("anland_sock");
                if (name instanceof String && socket instanceof String
                        && !((String) name).trim().isEmpty() && SOCKET.matcher((String) socket).matches())
                    sessions.putIfAbsent((String) socket, ((String) name).trim());
            }
            return sessions;
        } catch (JSONException error) {
            return null;
        }
    }
}
