package com.eurobuddha.atomix.swap;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Best fill across independent pools: a port of pandapools-htlc best-fill.cjs, which defines correct.
 * Same inputs give the same strings, ids, order and exclusion reasons. Each part is an ordinary single-pool
 * swap quoted by PoolReview/PoolCurve, the app's own curve. The router itself uses IEEE doubles exactly as
 * the JavaScript does (only + - * / and sqrt, which are correctly rounded everywhere), and only the exact quotes decide what is paid.
 * Pure: no chain, board or clock access. Freshness is checked upstream.
 */
public final class BestFill {
    public static final String MAKE_FLOOR_USD = "5", TAKE_MIN_USD = "1";
    public static final int MAX_PARTS = 6;
    private static final BigInteger MAKE_FLOOR = new BigInteger("5000000"), TAKE_MIN = new BigInteger("1000000");
    private static final double GAMMA = 0.995, NOTICE = 0.0001;
    private static final BigInteger NOTICE_ATOMS = BigInteger.TEN.pow(14);
    private static final BigDecimal NOTICE_BD = new BigDecimal("0.0001");
    private static final int POOL_LIMIT = 12, EXACT_CANDIDATES = 8;

    /** id is the caller's pool key; snapshot the signature-verified one (null when it failed verification);
     *  allowance (sell only) the maker's USDT approved to its adapter, a decimal string, or null. */
    public static final class Pool {
        final String id; final PoolReview.Snapshot snapshot; final String allowance;
        public Pool(String id, PoolReview.Snapshot snapshot, String allowance) {
            this.id = id == null ? "" : id; this.snapshot = snapshot; this.allowance = allowance;
        }
    }
    public static final class Profile {
        final String chainId, nativeGenesis, token, vault;
        public Profile(String chainId, String nativeGenesis, String token, String vault) {
            this.chainId = chainId; this.nativeGenesis = nativeGenesis; this.token = token; this.vault = vault;
        }
    }
    public static final class Excluded {
        public final String id, reason;
        Excluded(String id, String reason) { this.id = id; this.reason = reason; }
    }
    public static final class Reference {
        public final String minima, usdt, price; final BigInteger m, u;
        Reference(String minima, String usdt, String price, BigInteger m, BigInteger u) {
            this.minima = minima; this.usdt = usdt; this.price = price; this.m = m; this.u = u;
        }
        JSONObject json() throws JSONException { return new JSONObject().put("minima", minima).put("usdt", usdt).put("price", price); }
    }
    public static final class Part {
        public final String id, pay, receive, usdt, priceUsdtPerMinima; public final long revision; public final JSONObject quote;
        final BigInteger receiveAtoms, priceAtoms;
        Part(String id, long revision, JSONObject quote, BigInteger receiveAtoms, BigInteger priceAtoms) throws JSONException {
            this.id = id; this.revision = revision; this.quote = quote; this.receiveAtoms = receiveAtoms; this.priceAtoms = priceAtoms;
            pay = quote.getString("pay"); receive = quote.getString("receive"); usdt = quote.getString("usdt");
            priceUsdtPerMinima = quote.getString("priceUsdtPerMinima");
        }
    }
    /** ok: parts fill the order. Otherwise reason says why not (and maxPay the most that could fill, when known). */
    public static final class Fill {
        public boolean ok;
        public String reason, direction, pay, receive, netReceive, gasUsdt, maxPay;
        public List<Part> parts = new ArrayList<>();
        public List<Excluded> excluded = new ArrayList<>();
        public Reference reference;
        public JSONObject json() throws JSONException {
            JSONObject o = new JSONObject().put("ok", ok);
            if (!ok) o.put("reason", reason);
            if (ok) o.put("direction", direction).put("pay", pay).put("receive", receive).put("netReceive", netReceive).put("gasUsdt", gasUsdt);
            if (ok) {
                JSONArray a = new JSONArray();
                for (Part p : parts) a.put(new JSONObject().put("id", p.id).put("revision", p.revision).put("pay", p.pay).put("receive", p.receive)
                        .put("usdt", p.usdt).put("priceUsdtPerMinima", p.priceUsdtPerMinima).put("quote", p.quote));
                o.put("parts", a);
            }
            if (maxPay != null) o.put("maxPay", maxPay);
            JSONArray ex = new JSONArray();
            for (Excluded x : excluded) ex.put(new JSONObject().put("id", x.id).put("reason", x.reason));
            o.put("excluded", ex);
            if (reference != null) o.put("reference", reference.json());
            return o;
        }
    }

    private BestFill() {}

    // ---- decimal helpers (ethers parseUnits / formatUnits)
    static BigInteger parseUnits(String value, int dp) {
        return new BigDecimal(value).movePointRight(dp).toBigIntegerExact();
    }
    static String formatUnits(BigInteger value, int dp) {
        String digits = value.abs().toString();
        while (digits.length() <= dp) digits = "0" + digits;
        String whole = digits.substring(0, digits.length() - dp), frac = digits.substring(digits.length() - dp).replaceAll("0+$", "");
        return (value.signum() < 0 ? "-" : "") + whole + "." + (frac.isEmpty() ? "0" : frac);
    }
    private static BigInteger usdtAtoms(String value, String label) {
        if (value == null || !value.matches("[0-9]{1,20}(\\.[0-9]{1,6})?")) throw new IllegalArgumentException("Invalid " + label + ".");
        return parseUnits(value, 6);
    }
    private static BigInteger atoms(BigDecimal value, int dp) { return value.movePointRight(dp).toBigIntegerExact(); }
    private static double num(BigDecimal value) { return Double.parseDouble(value.toPlainString()); }
    private static double num(BigInteger atoms, int dp) { return Double.parseDouble(new BigDecimal(atoms, dp).toPlainString()); }
    private static BigInteger bigOf(double whole) { return new BigDecimal(whole).toBigIntegerExact(); }   // BigInt(x): throws on NaN / Infinity

    private static final class Dir {
        final boolean buy; final int inDp, outDp; final double cin, cout;
        Dir(String direction) {
            if (!"buy-minima".equals(direction) && !"sell-minima".equals(direction)) throw new IllegalArgumentException("Choose buy-minima or sell-minima.");
            buy = "buy-minima".equals(direction); inDp = buy ? 6 : 18; outDp = buy ? 18 : 6; cin = buy ? 0 : NOTICE; cout = buy ? NOTICE : 0;
        }
    }

    /** Reserve-weighted average: sum(USDT)/sum(MINIMA), 18 decimal places, rounded down. */
    public static Reference referencePrice(List<PoolReview.Snapshot> snapshots) {
        BigInteger m = BigInteger.ZERO, u = BigInteger.ZERO;
        for (PoolReview.Snapshot s : snapshots) { m = m.add(atoms(s.minima, 44)); u = u.add(atoms(s.usdt, 6)); }
        if (m.signum() == 0 || u.signum() == 0) throw new IllegalArgumentException("No live pool. An explicit launch reference is required.");
        return new Reference(formatUnits(m, 44), formatUnits(u, 6), formatUnits(u.multiply(BigInteger.TEN.pow(56)).divide(m), 18), m, u);
    }

    private static final class Live {
        final String id; final PoolReview.Snapshot snapshot; final String allowance; BigInteger limit;
        Live(String id, PoolReview.Snapshot snapshot, String allowance) { this.id = id; this.snapshot = snapshot; this.allowance = allowance; }
    }

    private static List<Live> livePools(List<Pool> pools, Dir d, Profile profile, List<Excluded> excluded) {
        Map<String, Live> live = new LinkedHashMap<>();
        for (Pool p : pools) {
            String id = p == null ? "" : p.id;
            PoolReview.Snapshot s = p == null || id.isEmpty() ? null : p.snapshot;
            if (s == null) { excluded.add(new Excluded(id, "invalid snapshot")); continue; }
            if (profile != null && (!s.chain.equals(profile.chainId) || !s.genesis.toLowerCase(Locale.ROOT).equals(profile.nativeGenesis.toLowerCase(Locale.ROOT))
                    || !s.token.toLowerCase(Locale.ROOT).equals(profile.token.toLowerCase(Locale.ROOT))
                    || !s.vault.toLowerCase(Locale.ROOT).equals(profile.vault.toLowerCase(Locale.ROOT)))) {
                excluded.add(new Excluded(id, "other network")); continue;
            }
            Live prior = live.get(id);
            if (prior != null) {
                if (prior.snapshot.revision == s.revision) { live.remove(id); excluded.add(new Excluded(id, "conflicting listings")); continue; }
                Live next = new Live(id, s, p.allowance);
                boolean keepPrior = prior.snapshot.revision > s.revision;
                excluded.add(new Excluded(id, "superseded revision " + (keepPrior ? s.revision : prior.snapshot.revision)));
                live.put(id, keepPrior ? prior : next);
                continue;
            }
            live.put(id, new Live(id, s, p.allowance));
        }
        List<Live> eligible = new ArrayList<>();
        for (Live p : live.values()) {
            PoolReview.Snapshot s = p.snapshot;
            BigInteger u = atoms(s.usdt, 6), cap = s.cap == null ? null : atoms(s.cap, 6);
            BigInteger allowance = d.buy || p.allowance == null ? null : usdtAtoms(p.allowance, "allowance");
            if (u.compareTo(MAKE_FLOOR) < 0) { excluded.add(new Excluded(p.id, "reserve below the $" + MAKE_FLOOR_USD + " maker floor")); continue; }
            if (allowance != null && allowance.compareTo(MAKE_FLOOR) < 0) { excluded.add(new Excluded(p.id, "allowance below the $" + MAKE_FLOOR_USD + " maker floor")); continue; }
            if (cap != null && cap.compareTo(TAKE_MIN) < 0) { excluded.add(new Excluded(p.id, "cap below the $" + TAKE_MIN_USD + " minimum swap")); continue; }
            // Largest USDT side one swap may carry: the provider's cap and, when selling, its USDT allowance.
            p.limit = cap == null ? allowance : allowance == null || cap.compareTo(allowance) < 0 ? cap : allowance;
            eligible.add(p);
        }
        return eligible;
    }

    /** Continuous model of one pool on the effective input e (sell: gross MINIMA less the notice). */
    private static final class Model {
        final double a, b, lo, hi, cout;
        Model(Live p, Dir d) {
            double M = num(p.snapshot.minima), U = num(p.snapshot.usdt);
            a = d.buy ? U : M; b = d.buy ? M : U; cout = d.cout;
            double L = p.limit == null ? Double.POSITIVE_INFINITY : num(p.limit, 6);
            lo = d.buy ? 1 : inverse(1) * (1 + 1e-9);
            hi = d.buy ? L : (L == Double.POSITIVE_INFINITY ? Double.POSITIVE_INFINITY : inverse(L) * (1 - 1e-9));
        }
        double inverse(double usdt) { return usdt >= b ? Double.POSITIVE_INFINITY : usdt * a / (GAMMA * (b - usdt)); }
        double out(double e) { return b * GAMMA * e / (a + GAMMA * e) - cout; }
    }

    /**
     * Maximise sum(out) subject to sum(e)=T and lo<=e<=hi (concave; KKT: equal marginals, clamped).
     * Bisection on t=1/sqrt(marginal), as best-fill.cjs: each allocation is linear in t, so only + - * / and
     * sqrt are used. Those are correctly rounded IEEE operations, so Java and JavaScript compute the same doubles.
     */
    private static double[] waterFill(List<Model> ms, double T) {
        double lo = 0, hi = 0;
        for (Model m : ms) { lo += m.lo; hi += m.hi; }
        for (Model m : ms) if (m.lo > m.hi) return null;
        if (!(lo <= T && T <= hi)) return null;
        double l = 0, h = 0;
        for (Model m : ms) h = Math.max(h, (GAMMA * Math.min(m.hi, T) + m.a) / Math.sqrt(m.a * m.b * GAMMA));
        for (int i = 0; i < 200; i++) {
            double mid = (l + h) / 2, sum = 0;
            for (double e : at(ms, mid)) sum += e;
            if (sum < T) l = mid; else h = mid;
        }
        return at(ms, l);
    }
    private static double[] at(List<Model> ms, double t) {
        double[] r = new double[ms.size()];
        for (int i = 0; i < r.length; i++) {
            Model m = ms.get(i);
            r[i] = Math.min(m.hi, Math.max(m.lo, (t * Math.sqrt(m.a * m.b * GAMMA) - m.a) / GAMMA));
        }
        return r;
    }
    private static void subsets(int n, int k, int start, int[] prefix, int len, List<int[]> out) {
        if (len == k) { out.add(prefix.clone()); return; }
        for (int i = start; i <= n - (k - len); i++) { prefix[len] = i; subsets(n, k, i + 1, prefix, len + 1, out); }
    }

    // ---- the exact quote of one part: online-quote.cjs onlineQuote(), on the app's own PoolReview/PoolCurve
    private static BigInteger units(BigDecimal value, int scale) {
        if (value.stripTrailingZeros().scale() > scale) throw new ArithmeticException("Quote exceeds native precision.");
        return atoms(value, scale);
    }
    private static String plain(BigDecimal value) { return PoolReview.plain(value); }
    private static String shown(BigDecimal value) { return plain(value.round(new MathContext(40, RoundingMode.DOWN))); }

    static JSONObject onlineQuote(PoolReview.Snapshot s, boolean buy, String pay) throws Exception {
        PoolReview review = new PoolReview(s, buy, pay);
        PoolCurve.Quote q = review.curve;
        // The same exactness and fee-adjusted invariant checks as curve-quote.cjs.
        BigInteger x = atoms(s.minima, 44), y = atoms(s.usdt, 6);
        BigInteger dx = units(q.newX, 44).subtract(x), dy = units(q.newY, 6).subtract(y);
        if (!dx.equals(buy ? units(q.outAmount, 44).negate() : units(q.inAmount, 44))
                || !dy.equals(buy ? units(q.inAmount, 6) : units(q.outAmount, 6).negate()))
            throw new ArithmeticException("Reserve deltas cannot be represented exactly.");
        BigInteger thousand = BigInteger.valueOf(1000), five = BigInteger.valueOf(5);
        BigInteger left = x.add(dx).multiply(thousand).subtract(dx.signum() > 0 ? five.multiply(dx) : BigInteger.ZERO);
        BigInteger right = y.add(dy).multiply(thousand).subtract(dy.signum() > 0 ? five.multiply(dy) : BigInteger.ZERO);
        if (left.multiply(right).compareTo(x.multiply(y).multiply(BigInteger.valueOf(1000000))) < 0)
            throw new ArithmeticException("Quote violates the fee-adjusted reserve invariant.");
        JSONObject curve = new JSONObject().put("direction", buy ? "buy-minima" : "sell-minima").put("input", plain(q.inAmount))
                .put("output", plain(q.outAmount)).put("priceUsdtPerMinima", shown(q.effPrice))
                .put("spotBefore", shown(s.usdt.divide(s.minima, new MathContext(40, RoundingMode.DOWN)))).put("spotAfter", shown(q.spotAfter))
                .put("minimaAfter", plain(q.newX)).put("usdtAfter", plain(q.newY));
        BigInteger gross = buy ? BigInteger.ZERO : parseUnits(pay, 18);
        BigInteger nativeAtoms = buy ? atoms(q.outAmount, 18) : gross;
        BigInteger delivered = buy ? nativeAtoms.subtract(NOTICE_ATOMS) : gross;
        String usdt = plain(buy ? q.inAmount : q.outAmount);
        BigInteger price = parseUnits(usdt, 6).multiply(BigInteger.TEN.pow(30)).divide(delivered);
        int inputScale = buy ? 6 : 18;
        return new JSONObject().put("curve", curve).put("pay", pay)
                .put("receive", buy ? formatUnits(nativeAtoms.subtract(NOTICE_ATOMS), 18) : plain(q.outAmount))
                .put("nativeLock", formatUnits(nativeAtoms, 18)).put("nativeReceived", formatUnits(nativeAtoms.subtract(NOTICE_ATOMS), 18))
                .put("noticeMinima", "0.0001").put("usdt", usdt).put("priceUsdtPerMinima", formatUnits(price, 18))
                .put("poolFee", formatUnits(five.multiply(atoms(q.inAmount, inputScale)), inputScale + 3))
                .put("poolFeeAsset", buy ? "USDT" : "MINIMA");
    }

    /** Round a continuous allocation to whole input grains summing exactly to total, then quote each part. Null when a part cannot be paid. */
    private static List<Part> exactParts(List<Live> group, double[] shares, BigInteger total, Dir d) throws JSONException {
        double scaleD = Math.pow(10, d.inDp);   // 1e6 or 1e18: exactly representable
        BigInteger cin = d.buy ? BigInteger.ZERO : NOTICE_ATOMS;
        int n = group.size();
        BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            Model m = new Model(group.get(i), d);
            BigInteger low = bigOf(Math.ceil((m.lo + d.cin) * scaleD));
            hi[i] = m.hi == Double.POSITIVE_INFINITY ? total : (d.buy ? group.get(i).limit : bigOf(Math.floor((m.hi + d.cin) * scaleD)));
            lo[i] = low.compareTo(cin) > 0 ? low : cin.add(BigInteger.ONE);
        }
        double sum = 0;
        for (double x : shares) sum += x;
        BigInteger[] grains = new BigInteger[n];
        BigInteger quintillion = BigInteger.TEN.pow(15), left = total;
        for (int i = 0; i < n; i++) {
            BigInteger g = total.multiply(BigInteger.valueOf(Math.round(shares[i] / sum * 1e15))).divide(quintillion);
            if (g.compareTo(lo[i]) < 0) g = lo[i];
            if (g.compareTo(hi[i]) > 0) g = hi[i];
            grains[i] = g; left = left.subtract(g);
        }
        BigInteger diff = left;
        for (int i = 0; i < n && diff.signum() != 0; i++) {
            BigInteger room = diff.signum() > 0 ? hi[i].subtract(grains[i]) : lo[i].subtract(grains[i]);
            BigInteger step = diff.signum() > 0 ? room.min(diff) : room.max(diff);
            grains[i] = grains[i].add(step); diff = diff.subtract(step);
        }
        if (diff.signum() != 0) return null;
        List<Part> parts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Live p = group.get(i);
            JSONObject q;
            try { q = onlineQuote(p.snapshot, d.buy, formatUnits(grains[i], d.inDp)); }
            catch (Exception rejected) { return null; }
            BigInteger usdt = parseUnits(q.getString("usdt"), 6);
            if (usdt.compareTo(TAKE_MIN) < 0 || (p.limit != null && usdt.compareTo(p.limit) > 0)) return null;
            parts.add(new Part(p.id, p.snapshot.revision, q, parseUnits(q.getString("receive"), d.outDp), parseUnits(q.getString("priceUsdtPerMinima"), 18)));
        }
        return parts;
    }

    private static final class Candidate {
        final List<Live> group; final double[] shares; final double score; final int k;
        Candidate(List<Live> group, double[] shares, double score, int k) { this.group = group; this.shares = shares; this.score = score; this.k = k; }
    }

    private static String toFixed(double x, int dp) {
        if (Double.isNaN(x) || Double.isInfinite(x)) return Double.isNaN(x) ? "NaN" : x > 0 ? "Infinity" : "-Infinity";
        return new BigDecimal(x).setScale(dp, RoundingMode.HALF_UP).toPlainString();   // exact value, ties up, as Number.toFixed (below 1e21)
    }

    /**
     * direction "buy-minima" (pay USDT) or "sell-minima" (pay MINIMA); pay a decimal string in the paying asset.
     * partCost: the trader's expected Ethereum cost of one independent swap, in USDT. Splits are chosen only
     * when strictly better net of it. profile (may be null) excludes pools of another network.
     * Throws IllegalArgumentException with the JavaScript's message for an invalid order.
     */
    public static Fill bestFill(List<Pool> pools, String direction, String pay, String partCost, Profile profile, int maxParts) throws JSONException {
        Dir d = new Dir(direction);
        String precision = "Enter a positive amount at the paying asset's precision.";
        if (pay == null || !pay.matches("[0-9]+(\\.[0-9]+)?") || (pay.contains(".") ? pay.length() - pay.indexOf('.') - 1 : 0) > d.inDp)
            throw new IllegalArgumentException(precision);
        BigInteger total = parseUnits(pay, d.inDp);
        if (total.signum() <= 0) throw new IllegalArgumentException(precision);
        BigInteger cost = usdtAtoms(partCost == null ? "0" : partCost, "per-part gas cost");
        if (maxParts < 1 || maxParts > MAX_PARTS) throw new IllegalArgumentException("Invalid part limit.");
        Fill fill = new Fill();
        List<Live> eligible = livePools(pools, d, profile, fill.excluded);
        if (eligible.isEmpty()) { fill.reason = "no live pool"; return fill; }
        List<PoolReview.Snapshot> snapshots = new ArrayList<>();
        for (Live p : eligible) snapshots.add(p.snapshot);
        Reference reference = referencePrice(snapshots);
        fill.reference = reference;
        // Gas in output units: USDT on a sale, MINIMA at the reference price on a purchase (18 places).
        BigInteger costOut = d.buy ? cost.multiply(reference.m).divide(reference.u).divide(BigInteger.TEN.pow(26)) : cost;
        double costOutNum = num(costOut, d.outDp), T = Double.parseDouble(pay);

        final double[] alone = new double[eligible.size()];
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < alone.length; i++) {
            Model m = new Model(eligible.get(i), d);
            double e = Math.min(T - d.cin, m.hi);
            alone[i] = e >= m.lo ? m.out(e) : Double.NEGATIVE_INFINITY;
            order.add(i);
        }
        order.sort((x, y) -> {
            double diff = alone[y] - alone[x];
            if (diff > 0) return 1;
            if (diff < 0) return -1;
            return eligible.get(x).id.compareTo(eligible.get(y).id);
        });
        List<Live> ranked = new ArrayList<>();
        for (int i = 0; i < Math.min(POOL_LIMIT, order.size()); i++) ranked.add(eligible.get(order.get(i)));

        List<Candidate> candidates = new ArrayList<>();
        for (int k = 1; k <= Math.min(maxParts, ranked.size()); k++) {
            List<int[]> subs = new ArrayList<>();
            subsets(ranked.size(), k, 0, new int[k], 0, subs);
            for (int[] idx : subs) {
                List<Live> group = new ArrayList<>(); List<Model> ms = new ArrayList<>();
                for (int i : idx) { group.add(ranked.get(i)); ms.add(new Model(ranked.get(i), d)); }
                double[] shares = waterFill(ms, T - k * d.cin);
                if (shares == null) continue;
                double score = 0;
                for (int i = 0; i < k; i++) score += ms.get(i).out(shares[i]);
                score -= k * costOutNum;
                double[] gross = new double[k];
                for (int i = 0; i < k; i++) gross[i] = shares[i] + d.cin;
                candidates.add(new Candidate(group, gross, score, k));
            }
        }
        if (candidates.isEmpty()) {
            List<Model> ms = new ArrayList<>();
            for (Live p : ranked) ms.add(new Model(p, d));
            double minLo = Double.NaN;
            for (int i = 0; i < ms.size(); i++) minLo = i == 0 ? ms.get(i).lo : Math.min(minLo, ms.get(i).lo);
            if (T - d.cin < minLo) { fill.reason = "below the $" + TAKE_MIN_USD + " minimum swap"; return fill; }
            List<Double> his = new ArrayList<>();
            for (Model m : ms) his.add(m.hi + d.cin);
            his.sort((x, y) -> { double diff = y - x; return diff > 0 ? 1 : diff < 0 ? -1 : 0; });
            double most = 0;
            for (int i = 0; i < Math.min(maxParts, his.size()); i++) most += his.get(i);
            fill.reason = "exceeds live liquidity"; fill.maxPay = toFixed(most, d.inDp == 6 ? 6 : 12);
            return fill;
        }
        List<Candidate> pick = new ArrayList<>(), splits = new ArrayList<>();
        for (Candidate c : candidates) if (c.k == 1) pick.add(c); else splits.add(c);
        splits.sort((x, y) -> { double diff = y.score - x.score; return diff > 0 ? 1 : diff < 0 ? -1 : 0; });
        pick.addAll(splits.subList(0, Math.min(EXACT_CANDIDATES, splits.size())));

        List<Part> bestParts = null; BigInteger bestReceive = null, bestNet = null; String bestKey = null;
        for (Candidate c : pick) {
            List<Part> parts = exactParts(c.group, c.shares, total, d);
            if (parts == null) continue;
            BigInteger receive = BigInteger.ZERO;
            for (Part p : parts) receive = receive.add(p.receiveAtoms);
            BigInteger net = receive.subtract(BigInteger.valueOf(parts.size()).multiply(costOut));
            List<String> ids = new ArrayList<>();
            for (Part p : parts) ids.add(p.id);
            ids.sort(null);
            String key = String.join("/", ids);
            if (bestParts == null || net.compareTo(bestNet) > 0 || (net.equals(bestNet) && (parts.size() < bestParts.size()
                    || (parts.size() == bestParts.size() && key.compareTo(bestKey) < 0)))) {
                bestParts = parts; bestReceive = receive; bestNet = net; bestKey = key;
            }
        }
        if (bestParts == null) { fill.reason = "no payable fill at pool precision"; return fill; }
        // Parts ordered best price first; each locks independently.
        final boolean buy = d.buy;
        bestParts.sort((x, y) -> {
            int c = x.priceAtoms.compareTo(y.priceAtoms);
            if (buy ? c < 0 : c > 0) return -1;
            return c == 0 ? (x.id.compareTo(y.id) < 0 ? -1 : 1) : 1;
        });
        fill.ok = true; fill.direction = direction; fill.pay = pay; fill.receive = formatUnits(bestReceive, d.outDp);
        fill.netReceive = formatUnits(bestNet, d.outDp); fill.gasUsdt = formatUnits(cost.multiply(BigInteger.valueOf(bestParts.size())), 6);
        fill.parts = bestParts;
        return fill;
    }
}
