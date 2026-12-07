package com.eurobuddha.atomix.swap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Every vector in best-fill-vectors.json was produced by the JavaScript core (pandapools-htlc best-fill.cjs,
 * regenerate with node test/best-fill-vectors.cjs). BestFill must return exactly the same strings, part order,
 * ids and exclusion reasons. Nothing is compared loosely: every value is a string, a boolean or an integer.
 */
public class BestFillVectorsTest {
    private static JSONObject load() throws Exception {
        try (InputStream in = BestFillVectorsTest.class.getResourceAsStream("/best-fill-vectors.json")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    private static String text(JSONObject o, String key) { Object v = o.opt(key); return v instanceof String ? (String) v : null; }

    private static JSONObject run(JSONObject vector) throws Exception {
        JSONObject in = vector.getJSONObject("input");
        try {
            if ("referencePrice".equals(vector.getString("kind"))) {
                List<PoolReview.Snapshot> snapshots = new ArrayList<>();
                JSONArray list = in.getJSONArray("snapshots");
                for (int i = 0; i < list.length(); i++) {
                    JSONObject s = list.getJSONObject(i);
                    JSONObject full = new JSONObject().put("version", 1).put("revision", 0).put("m", s.getString("m")).put("u", s.getString("u"))
                            .put("nativeGenesis", "0x" + "00".repeat(32)).put("chainId", "1")
                            .put("token", "0x" + "11".repeat(20)).put("vault", "0x" + "22".repeat(20));
                    snapshots.add(PoolReview.Snapshot.parse(full));
                }
                return BestFill.referencePrice(snapshots).json();
            }
            List<BestFill.Pool> pools = new ArrayList<>();
            JSONArray list = in.getJSONArray("pools");
            for (int i = 0; i < list.length(); i++) {
                JSONObject p = list.optJSONObject(i);
                if (p == null) { pools.add(null); continue; }
                pools.add(new BestFill.Pool(text(p, "id"), PoolReview.Snapshot.parse(p.optJSONObject("snapshot")), text(p, "allowance")));
            }
            BestFill.Profile profile = null;
            if (in.has("profile")) {
                JSONObject p = in.getJSONObject("profile");
                profile = new BestFill.Profile(String.valueOf(p.get("chainId")), p.getString("nativeGenesis"), p.getString("token"), p.getString("vault"));
            }
            // A value that is not a string cannot be a valid amount; the JavaScript rejects it the same way.
            String cost = !in.has("partCost") ? null : text(in, "partCost") != null ? text(in, "partCost") : "<invalid>";
            return BestFill.bestFill(pools, text(in, "direction"), text(in, "pay"), cost, profile, in.has("maxParts") ? in.getInt("maxParts") : BestFill.MAX_PARTS).json();
        } catch (IllegalArgumentException e) {
            return new JSONObject().put("error", e.getMessage());
        }
    }

    private static void same(Object want, Object got, String path, List<String> diffs) throws Exception {
        if (diffs.size() >= 25) return;
        if (want instanceof JSONObject && got instanceof JSONObject) {
            JSONObject w = (JSONObject) want, g = (JSONObject) got;
            TreeSet<String> keys = new TreeSet<>();
            for (Iterator<String> it = w.keys(); it.hasNext();) keys.add(it.next());
            for (Iterator<String> it = g.keys(); it.hasNext();) keys.add(it.next());
            for (String k : keys) {
                if (!w.has(k)) diffs.add(path + "." + k + ": unexpected " + g.get(k));
                else if (!g.has(k)) diffs.add(path + "." + k + ": missing, want " + w.get(k));
                else same(w.get(k), g.get(k), path + "." + k, diffs);
            }
        } else if (want instanceof JSONArray && got instanceof JSONArray) {
            JSONArray w = (JSONArray) want, g = (JSONArray) got;
            if (w.length() != g.length()) diffs.add(path + ": " + g.length() + " items, want " + w.length());
            for (int i = 0; i < Math.min(w.length(), g.length()); i++) same(w.get(i), g.get(i), path + "[" + i + "]", diffs);
        } else if (want instanceof Number && got instanceof Number) {
            if (((Number) want).longValue() != ((Number) got).longValue()) diffs.add(path + ": " + got + ", want " + want);
        } else if (!want.equals(got)) {
            diffs.add(path + ": " + got + ", want " + want);
        }
    }

    @Test
    public void everyVectorMatchesTheJavaScriptCore() throws Exception {
        JSONArray vectors = load().getJSONArray("vectors");
        assertTrue("at least 200 vectors", vectors.length() >= 200);
        List<String> failures = new ArrayList<>();
        int ok = 0, splits = 0;
        for (int i = 0; i < vectors.length(); i++) {
            JSONObject v = vectors.getJSONObject(i);
            List<String> diffs = new ArrayList<>();
            JSONObject want = v.getJSONObject("expected");
            same(want, run(v), "", diffs);
            if (!diffs.isEmpty()) failures.add(v.getString("name") + " " + diffs.subList(0, Math.min(3, diffs.size())));
            if (want.optBoolean("ok")) { ok++; if (want.getJSONArray("parts").length() > 1) splits++; }
        }
        assertTrue(ok > 100 && splits > 50);
        assertEquals(vectors.length() + " vectors, failures:\n" + String.join("\n", failures.subList(0, Math.min(40, failures.size()))), 0, failures.size());
    }
}
