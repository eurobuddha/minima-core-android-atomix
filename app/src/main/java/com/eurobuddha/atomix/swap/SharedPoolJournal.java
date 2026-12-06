package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;
import com.eurobuddha.atomix.Handover;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** The last native swap for each pinned market and Trading Account, committed before the node is asked to post. */
public final class SharedPoolJournal {
    private static final String PREFIX = "shared_pool_swap_";
    private final SharedPreferences preferences;
    private final String key;

    SharedPoolJournal(SharedPreferences preferences, String scope) {
        this.preferences = preferences;
        key = PREFIX + scope;
    }

    public JSONObject latest() throws Exception {
        String saved = preferences.getString(key, "");
        return saved.isEmpty() ? null : new JSONObject(saved);
    }

    void requireReady(SharedPoolTrade.Quote next) throws Exception {
        if (Handover.active()) throw new IOException("AtomiX is handing over to Dexicon.");
        JSONObject saved = latest();
        if (pending(saved) && !next.replaces(saved)) throw new IOException("Check your previous PandaPools swap first.");
    }

    void save(SharedPoolTrade.Quote quote, JSONObject signed) throws Exception {
        synchronized (Handover.LOCK) {
            synchronized (SharedPoolJournal.class) {
                requireReady(quote);
                signed.put("state", "pending").put("buy", quote.buy).put("combine", quote.combine).put("claims", quote.claims)
                        .put("pay", SharedPoolTrade.plain(quote.pay)).put("receive", SharedPoolTrade.plain(quote.receive));
                if (!preferences.edit().putString(key, signed.toString()).commit())
                    throw new IOException("Could not save the signed swap.");
            }
        }
    }

    void update(JSONObject row) throws Exception {
        synchronized (SharedPoolJournal.class) {
            JSONObject current = latest();
            if (current == null || !row.getString("transaction").equals(current.getString("transaction"))) return;
            String value = row.toString();
            if (!value.equals(current.toString()) && !preferences.edit().putString(key, value).commit())
                throw new IOException("Could not save the swap status.");
        }
    }

    public static boolean pending(JSONObject row) {
        return row != null && !"confirmed".equals(row.optString("state")) && !"superseded".equals(row.optString("state"));
    }

    public static List<String> unfinished(SharedPreferences preferences) {
        List<String> open = new ArrayList<>();
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
            if (!entry.getKey().startsWith(PREFIX)) continue;
            try {
                JSONObject row = new JSONObject((String) entry.getValue());
                if (pending(row)) open.add("PandaPools swap in flight: " + row.getString("transaction"));
            } catch (Exception unreadable) {
                open.add("Saved PandaPools swap is unreadable");
            }
        }
        return open;
    }
}
