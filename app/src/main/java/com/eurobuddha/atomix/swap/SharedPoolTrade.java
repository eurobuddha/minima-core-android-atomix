package com.eurobuddha.atomix.swap;

import com.eurobuddha.comms.NodeApi;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.minima.objects.ScriptProof;
import org.minima.objects.Transaction;
import org.minima.objects.base.MiniData;

/** Builds an ordinary PandaPools swap with the handset's existing Trading Account commands. */
public final class SharedPoolTrade {
    private static final String NATIVE = "0x00";
    private static final BigDecimal FEE = new BigDecimal("0.005");
    @FunctionalInterface interface Commands { Object read(String command) throws Exception; }
    @FunctionalInterface interface Signer {
        void sign(String id, String key, BooleanSupplier active, MinimaHtlc.PostCb callback);
    }
    @FunctionalInterface public interface Journal { void save(JSONObject signed) throws Exception; }
    private final Commands commands;
    private final Profile profile;
    private final BooleanSupplier active;
    private final Signer signer;

    public static final class Deployment {
        final String genesis, market, markerToken, custody, token, domain, escrow, definition;
        final String marketScript, custodyScript;
        final int version;

        public Deployment(JSONObject json) throws Exception {
            genesis = hex(json.getString("networkGenesis"), 32);
            market = hex(json.getString("marketAddress"), 32);
            markerToken = hex(json.getString("marketToken"), 32);
            custody = hex(json.getString("custody"), 32);
            token = hex(json.getString("token"), 32);
            domain = hex(json.getString("domain"), 32);
            escrow = hex(json.getString("escrow"), 20);
            definition = json.getString("marketDefinition");
            require(definition.length()>2 && definition.length()<=65538 && definition.length()%2==0
                    && definition.matches("0x[0-9a-fA-F]+"), "Invalid market marker definition.");
            version = json.optInt("claimFundingVersion", 2);
            require(version == 2 || version == 3, "Unknown native market funding version.");
            JSONArray scripts = json.getJSONArray("scripts");
            require(scripts.length() == 2, "Missing native market scripts.");
            marketScript = script(scripts.getString(0), market);
            custodyScript = script(scripts.getString(1), custody);
        }

        JSONObject pins() throws Exception {
            return new JSONObject().put("networkGenesis", genesis).put("marketAddress", market)
                    .put("marketToken", markerToken).put("custody", custody).put("token", token)
                    .put("domain", domain).put("escrow", escrow).put("marketDefinition", definition)
                    .put("claimFundingVersion", version)
                    .put("scripts", new JSONArray().put(marketScript).put(custodyScript));
        }

        private static String script(String text, String expected) {
            require(text.length() < 32768 && text.matches("[A-Za-z0-9 @()*><=+./-]+")
                    && same(new ScriptProof(text).getAddressData().to0xString(), expected), "Native market script differs from its pin.");
            return text;
        }
    }

    public static final class Profile {
        final Deployment deployment;
        final String address, key;

        public Profile(JSONObject json, String address, String key) throws Exception {
            this(new Deployment(json), address, key);
        }

        Profile(Deployment deployment, String address, String key) {
            this.deployment = deployment;
            this.address = hex(address, 32);
            this.key = hex(key, 32);
        }

        String scope() {
            return (deployment.genesis + "_" + deployment.markerToken + "_" + address).toLowerCase(Locale.ROOT);
        }
    }

    public static SharedPoolTrade open(NodeApi node, MinimaHtlc minima, BooleanSupplier active,
                                       Deployment deployment) throws Exception {
        PoolBuyNative chain = new PoolBuyNative(node, minima, active);
        JSONObject primary = (JSONObject) chain.read("getaddress");
        return new SharedPoolTrade(chain::read, active,
                new Profile(deployment, primary.getString("address"), primary.getString("publickey")),
                minima::signSharedPoolRow);
    }

    public SharedPoolTrade(NodeApi node, MinimaHtlc minima, BooleanSupplier active, Profile profile) {
        this(new PoolBuyNative(node, minima, active)::read, active, profile, minima::signSharedPoolRow);
    }

    SharedPoolTrade(Commands commands, BooleanSupplier active, Profile profile, Signer signer) {
        this.signer = signer;
        this.commands = commands;
        this.active = active;
        this.profile = profile;
    }

    public static final class Quote {
        public final boolean buy;
        /** True when this row only combines the holder's claims. Then claims is their count and pay equals receive. */
        public final boolean combine;
        public final int claims;
        /** How many of the holder's coins fund a swap. A buy that does not fit can only be helped by combining when this is two or more. */
        public final int fundingCount;
        private final List<String> inputs;
        public final BigDecimal pay, receive, price, fee;
        private final SharedPoolTrade owner;
        private final String marker;
        private final List<String> build;
        private final int receiveIndex;

        Quote(SharedPoolTrade owner, boolean buy, PoolCurve.Quote quote, String marker, List<String> build, int receiveIndex, int fundingCount) {
            this.owner = owner;
            this.buy = buy;
            combine = false;
            claims = 0;
            this.fundingCount = fundingCount;
            inputs = List.of(marker);
            pay = quote.inAmount;
            receive = quote.outAmount;
            price = quote.effPrice;
            fee = pay.multiply(FEE);
            this.marker = marker;
            this.build = new ArrayList<>(build);
            this.receiveIndex = receiveIndex;
        }

        /** A new combine that spends one of a stuck combine's claims makes the old one impossible, whichever is mined.
         *  Either way the holder ends with combined claims, so it may take the journal's place. */
        boolean replaces(JSONObject saved) {
            JSONArray old = saved == null ? null : saved.optJSONArray("inputs");
            if (!combine || old == null || !saved.optBoolean("combine")) return false;
            for (int i = 0; i < old.length(); i++)
                for (String mine : inputs) if (same(mine, old.optString(i))) return true;
            return false;
        }

        // The first combined claim stands in for the market marker: once it is spent this row is stale.
        Quote(SharedPoolTrade owner, BigDecimal total, List<String> spent, List<String> build) {
            this.owner = owner;
            buy = false;
            combine = true;
            claims = spent.size();
            fundingCount = spent.size();
            inputs = List.copyOf(spent);
            String first = spent.get(0);
            pay = total;
            receive = total;
            price = null;
            fee = BigDecimal.ZERO;
            marker = first;
            this.build = new ArrayList<>(build);
            receiveIndex = 0;
        }
    }

    public static final class Prepared {
        public final Quote quote;
        public final int unsignedHexChars, linkHexLimit;
        private final String id, transaction, receiveCoin, successor;
        private final java.util.concurrent.atomic.AtomicBoolean used = new java.util.concurrent.atomic.AtomicBoolean();

        Prepared(Quote quote, int chars, int linkHexLimit, String id, JSONObject txn) throws Exception {
            this.quote = quote;
            unsignedHexChars = chars;
            this.linkHexLimit = linkHexLimit;
            this.id = id;
            transaction = hex(txn.getString("transactionid"), 32);
            JSONArray outputs = txn.getJSONArray("outputs");
            receiveCoin = hex(outputs.getJSONObject(quote.receiveIndex).getString("coinid"), 32);
            successor = hex(outputs.getJSONObject(0).getString("coinid"), 32);
        }

        /** Within the node link and the stock 65,536-byte transaction limit once the signature and header are added. The signed row is what crosses the link. */
        // The mined TxPoW was 4,534 to 4,608 bytes larger than the unsigned row with a default key; 8,192 leaves room for larger trees.
        // ponytail: fixed stock limit and allowance; read the tip's magic and measure per key shape if either ever changes.
        public boolean fits() { return unsignedHexChars + 2 * 8192 <= Math.min(linkHexLimit, 2 * 65536); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private static boolean same(String a, String b) { return a != null && a.equalsIgnoreCase(b); }

    private static String hex(String value, int bytes) {
        require(value.matches("0x[0-9a-fA-F]{" + bytes * 2 + "}"), "Invalid native identity.");
        return value;
    }

    private static String child(String parent, int offset) {
        return new Transaction().calculateCoinID(new MiniData(hex(parent, 32)), offset).to0xString();
    }

    private static String state(JSONObject coin, int port) { return MinimaHtlc.stateAt(coin, port); }

    private Object read(String command) throws Exception {
        require(active.getAsBoolean(), "The trading session changed.");
        return commands.read(command);
    }

    private JSONObject object(String command) throws Exception { return (JSONObject) read(command); }
    private JSONArray coins(String query) throws Exception { return (JSONArray) read("coins " + query); }

    private void verify() throws Exception {
        require(object("status").getString("version").contains("-TEST")
                && same(object("txpow block:1").getString("txpowid"), profile.deployment.genesis), "Connect the private Minima market node.");
        JSONObject wallet = object("scripts address:" + profile.address);
        require(wallet.optBoolean("simple") && same(wallet.optString("publickey"), profile.key), "Connect the account that owns this balance.");
    }

    private static boolean matches(JSONObject coin, String address, String token) {
        return same(coin.optString("address"), address) && same(coin.optString("tokenid"), token);
    }

    private JSONObject coin(String id, String address, String token) throws Exception {
        JSONArray rows = coins("coinid:" + id + " checkmempool:true");
        require(rows.length() == 1, "Pool inputs changed. Request a fresh quote.");
        JSONObject coin = rows.getJSONObject(0);
        require(same(coin.getString("coinid"), id) && matches(coin, address, token), "The pool input identity differs.");
        return coin;
    }

    private boolean holderCoin(JSONObject coin, String id) {
        if (!matches(coin, profile.deployment.custody, profile.deployment.token) || !"1".equals(state(coin, 1))
                || !same(state(coin, 2), profile.key) || !same(state(coin, 0), profile.deployment.domain)
                || !same(state(coin, 6), profile.deployment.escrow)) return false;
        String origin = state(coin, 7);
        return origin != null && origin.matches("0x[0-9a-fA-F]{64}")
                && (same(id, child(origin, 1)) || profile.deployment.version == 3 && "10".equals(state(coin, 20)) && same(id, child(origin, 0)));
    }

    private static BigDecimal positive(String value, int scale) {
        require(value != null && value.matches("[0-9]{1,20}(\\.[0-9]{1," + scale + "})?"), "Enter an amount within the asset precision.");
        BigDecimal amount = new BigDecimal(value);
        require(amount.signum() > 0, "Enter a positive amount.");
        return amount;
    }

    public Quote preview(boolean buy, String input) throws Exception {
        BigDecimal pay = positive(input, buy ? 6 : 44);
        verify();
        JSONArray markers = coins("tokenid:" + profile.deployment.markerToken + " address:" + profile.deployment.market);
        require(markers.length() == 1, "The shared market is unavailable.");
        JSONObject marker = markers.getJSONObject(0);
        String id = hex(marker.getString("coinid"), 32), parent = state(marker, 7);
        require(matches(marker, profile.deployment.market, profile.deployment.markerToken) && same(id, child(parent, 0))
                && "1".equals(marker.getString("tokenamount")) && same(state(marker, 35), profile.deployment.custody)
                && same(state(marker, 36), profile.deployment.token) && same(state(marker, 0), profile.deployment.domain)
                && same(state(marker, 6), profile.deployment.escrow), "Invalid confirmed market marker.");
        int offset = Integer.parseInt(state(marker, 38));
        require(offset >= 1 && offset <= 3, "Invalid market reserve index.");
        String minimaId = child(parent, offset), dollarId = child(parent, offset + 1);
        BigDecimal x = positive(coin(minimaId, profile.deployment.custody, NATIVE).getString("amount"), 44);
        BigDecimal y = positive(coin(dollarId, profile.deployment.custody, profile.deployment.token).getString("tokenamount"), 6);
        require(x.compareTo(positive(state(marker, 33), 44)) == 0 && y.compareTo(positive(state(marker, 34), 6)) == 0,
                "Confirmed reserves differ from the market marker.");
        PoolCurve.Pool pool = new PoolCurve.Pool(x, y);
        PoolCurve.Quote quote = buy ? PoolCurve.quoteTtoM(pool, pay) : PoolCurve.quoteMtoT(pool, pay);
        require(quote.ok, "This amount is below the payable pool minimum.");

        JSONArray candidates = buy ? coins("tokenid:" + profile.deployment.token + " address:" + profile.deployment.custody
                + " state:" + profile.key + " checkmempool:true")
                : coins("tokenid:" + NATIVE + " address:" + profile.address + " relevant:true sendable:true checkmempool:true");
        Set<String> unique = new HashSet<>();
        for (String spent : new String[]{id, minimaId, dollarId}) unique.add(spent.toLowerCase(Locale.ROOT));
        List<Funding> available = new ArrayList<>();
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject coin = candidates.getJSONObject(i);
            String candidate = hex(coin.getString("coinid"), 32);
            if (buy ? !holderCoin(coin, candidate) : !matches(coin, profile.address, NATIVE)) continue;
            BigDecimal amount = positive(coin.getString(buy ? "tokenamount" : "amount"), buy ? 6 : 44);
            if ((buy || amount.compareTo(pay) >= 0) && unique.add(candidate.toLowerCase(Locale.ROOT))) available.add(new Funding(candidate, amount));
        }
        available.sort(Comparator.comparing((Funding funding) -> funding.amount).reversed().thenComparing(funding -> funding.id));
        List<String> build = new ArrayList<>();
        for (String fixed : new String[]{id, minimaId, dollarId}) build.add("txninput id:%s coinid:" + fixed);
        BigDecimal funded = BigDecimal.ZERO;
        int fundingCount = 0;
        for (Funding funding : available) {
            build.add("txninput id:%s coinid:" + funding.id);
            funded = funded.add(funding.amount);
            fundingCount++;
            if (funded.compareTo(pay) >= 0) break;
        }
        require(funded.compareTo(pay) >= 0, "Insufficient spendable funding.");
        BigDecimal change = funded.subtract(pay);
        boolean hasChange = change.signum() > 0;
        output(build, profile.deployment.market, profile.deployment.markerToken, BigDecimal.ONE, true);
        if (buy && hasChange) output(build, profile.deployment.custody, profile.deployment.token, change, true);
        output(build, buy ? profile.address : profile.deployment.custody, buy ? NATIVE : profile.deployment.token, quote.outAmount, !buy);
        if (!buy && hasChange) output(build, profile.address, NATIVE, change, false);
        output(build, profile.deployment.custody, NATIVE, quote.newX, false);
        output(build, profile.deployment.custody, profile.deployment.token, quote.newY, true);

        String count = state(marker, 31), weight = state(marker, 32), span = state(marker, 56);
        for (String value : new String[]{count, weight, span}) require(value.matches("[1-9][0-9]*"), "Malformed market ownership state.");
        field(build, 0, profile.deployment.domain); field(build, 1, buy && !hasChange ? "6" : "1"); field(build, 2, profile.key);
        field(build, 6, profile.deployment.escrow); field(build, 7, id); field(build, 20, buy ? "1" : "2");
        field(build, 31, count); field(build, 32, weight); field(build, 33, plain(quote.newX)); field(build, 34, plain(quote.newY));
        field(build, 35, profile.deployment.custody); field(build, 36, profile.deployment.token); field(build, 37, profile.address);
        field(build, 38, hasChange ? "3" : "2"); field(build, 39, profile.deployment.definition);
        field(build, 40, hex(state(marker, 40), 32)); field(build, 56, span);
        if (!buy || hasChange) {
            // Pin the wallet's claim tracking state before review, so signing cannot change the transaction ID.
            field(build, com.eurobuddha.account.VirtualWallet.OWNER_PORT, profile.address);
        }
        return new Quote(this, buy, quote, id, build, buy && hasChange ? 2 : 1, fundingCount);
    }

    public boolean canCombine() { return profile.deployment.version == 3; }

    public Quote previewCombine() throws Exception { return previewCombine(8); }

    /** Combines up to the given number of this account's claims into one before a quote. No pool coin is spent and no price is locked. */
    public Quote previewCombine(int maximum) throws Exception {
        require(canCombine(), "This market cannot combine claims.");
        require(maximum >= 2 && maximum <= 8, "Invalid claim count.");
        verify();
        JSONArray candidates = coins("tokenid:" + profile.deployment.token + " address:" + profile.deployment.custody
                + " state:" + profile.key + " checkmempool:true");
        Set<String> unique = new HashSet<>();
        List<Funding> owned = new ArrayList<>();
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject coin = candidates.getJSONObject(i);
            String candidate = hex(coin.getString("coinid"), 32);
            if (holderCoin(coin, candidate) && unique.add(candidate.toLowerCase(Locale.ROOT)))
                owned.add(new Funding(candidate, positive(coin.getString("tokenamount"), 6)));
        }
        require(owned.size() >= 2, "There is nothing to combine.");
        owned.sort(Comparator.comparing((Funding funding) -> funding.amount).reversed().thenComparing(funding -> funding.id));
        List<Funding> chosen = owned.subList(0, Math.min(maximum, owned.size()));
        List<String> build = new ArrayList<>();
        List<String> spent = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Funding claim : chosen) {
            build.add("txninput id:%s coinid:" + claim.id);
            spent.add(claim.id);
            total = total.add(claim.amount);
        }
        output(build, profile.deployment.custody, profile.deployment.token, total, true);
        field(build, 0, profile.deployment.domain); field(build, 1, "1"); field(build, 2, profile.key);
        field(build, 6, profile.deployment.escrow); field(build, 7, chosen.get(0).id); field(build, 20, "10");
        field(build, com.eurobuddha.account.VirtualWallet.OWNER_PORT, profile.address);
        return new Quote(this, total, spent, build);
    }

    private static final class Funding {
        final String id;
        final BigDecimal amount;
        Funding(String id, BigDecimal amount) { this.id = id; this.amount = amount; }
    }

    public SharedPoolJournal journal(android.content.SharedPreferences preferences) {
        return new SharedPoolJournal(preferences, profile.scope());
    }

    public static String plain(BigDecimal amount) { return amount.stripTrailingZeros().toPlainString(); }

    private static void output(List<String> commands, String address, String token, BigDecimal amount, boolean keep) {
        commands.add("txnoutput id:%s address:" + address + " tokenid:" + token + " amount:" + plain(amount) + " storestate:" + keep);
    }

    private static void field(List<String> commands, int port, String value) {
        commands.add("txnstate id:%s port:" + port + " value:" + value);
    }

    public Prepared prepare(Quote quote) throws Exception {
        require(quote.owner == this, "Review the current quote on this wallet.");
        String id = "shared_" + UUID.randomUUID().toString().replace("-", "");
        try {
            read("newscript script:\"" + profile.deployment.marketScript + "\" trackall:false");
            read("newscript script:\"" + profile.deployment.custodyScript + "\" trackall:false");
            read("txncreate id:" + id);
            for (String step : quote.build) read(String.format(Locale.ROOT, step, id));
            read("txnbasics id:" + id);
            JSONObject exported = object("txnexport id:" + id + " showtxn:true");
            return new Prepared(quote, exported.getString("data").length(),
                    exported.optInt("maxLinkHex", com.eurobuddha.account.VirtualWallet.MAX_POST_HEX),
                    id, exported.getJSONObject("txn").getJSONObject("transaction"));
        } catch (Exception error) {
            discard(id);
            throw error;
        }
    }

    public void discard(Prepared row) { if (row != null && row.quote.owner == this) discard(row.id); }

    // Deleting a prepared row is always safe, so it must not depend on the session still being active.
    private void discard(String id) {
        try { commands.read("txndelete id:" + id); } catch (Exception ignored) {}
    }

    private void available(Prepared row) throws Exception {
        require(row.fits(), "This swap exceeds the Android node link before signing.");
        if (row.quote.combine) requireUnspentClaims(row.quote.inputs);
        else requireUnspentMarker(row.quote.marker);
    }

    // Only the holder can spend these. If any is gone the combine can never settle.
    private void requireUnspentClaims(Iterable<String> claims) throws Exception {
        for (String claim : claims)
            require(coins("coinid:" + hex(claim, 32) + " checkmempool:true").length() == 1, "A claim changed. Review again.");
    }

    private static List<String> spentBy(JSONObject saved) throws Exception {
        List<String> all = new ArrayList<>();
        JSONArray inputs = saved.optJSONArray("inputs");
        if (saved.optBoolean("combine") && inputs != null)
            for (int i = 0; i < inputs.length(); i++) all.add(hex(inputs.getString(i), 32));
        else all.add(hex(saved.getString("marker"), 32));
        return all;
    }

    private void requireUnspentMarker(String marker) throws Exception {
        require(coins("coinid:" + hex(marker, 32) + " checkmempool:true").length() == 1,
                "Pool price changed or this swap is already being settled.");
    }

    public JSONObject confirm(Prepared row, SharedPoolJournal journal) throws Exception {
        journal.requireReady(row.quote);
        try {
            submit(row, signed -> journal.save(row.quote, signed));
        } catch (Exception error) {
            JSONObject saved = journal.latest();
            if (saved == null || !same(saved.optString("transaction"), row.transaction)) throw error;
        }
        return journal.latest();
    }

    // After an interruption, send only the previously approved transaction. The normal write guard still applies.
    public void retry(SharedPoolJournal journal) throws Exception {
        JSONObject row = status(journal);
        require(row != null && "pending".equals(row.optString("state")), "There is no pending swap to submit.");
        if (row.optBoolean("combine")) requireUnspentClaims(spentBy(row));
        else requireUnspentMarker(row.getString("marker"));
        String id = "shared_" + UUID.randomUUID().toString().replace("-", "");
        String data = row.getString("data");
        require(data.length() <= 132096 && data.matches("0x[0-9a-fA-F]+"), "Invalid saved swap data.");
        try {
            JSONObject restored = object("txnimport id:" + id + " data:" + data);
            require(same(restored.getJSONObject("transaction").getString("transactionid"), row.getString("transaction"))
                    && restored.getJSONObject("witness").getJSONArray("signatures").length() == 1,
                    "Saved swap differs from the approved transaction.");
            object("txnpost id:" + id + " auto:false mine:false");
        } finally {
            discard(id);
        }
    }

    public JSONObject status(SharedPoolJournal journal) throws Exception {
        JSONObject saved = journal.latest();
        if (saved == null) return null;
        verify();
        // A swap row is settled or superseded by whoever spends the market marker. A combine row is decided by
        // the first spend of any of its claims: ours, or a different transaction that makes ours impossible.
        List<String> original = spentBy(saved);
        String transaction = hex(saved.getString("transaction"), 32);
        long start = saved.getLong("height");
        long tip = object("block").getLong("block");
        long cursor = Math.max(start, saved.optLong("cursor", start));
        if (cursor > start) {
            JSONObject anchor = object("txpow block:" + (cursor - 1));
            if (!same(anchor.optString("txpowid"), saved.optString("cursorHash"))) {
                cursor = start;
                saved.remove("cursor");
                saved.remove("cursorHash");
            }
        }
        Set<Long> candidates = new java.util.LinkedHashSet<>();
        if (saved.has("seenAt")) candidates.add(saved.getLong("seenAt"));
        for (String field : new String[]{"receiveCoin", "successor"}) {
            JSONArray unspent = coins("coinid:" + hex(saved.getString(field), 32));
            if (unspent.length() == 1) candidates.add(unspent.getJSONObject(0).getLong("created"));
        }
        String state = "pending";
        saved.remove("seenAt");
        boolean scannedCandidate = false;
        for (long height : candidates) {
            if (height < start || height > tip) continue;
            BlockSpend found = blockSpend(height, original, transaction);
            if (found.spent) {
                state = found.state;
                saved.put("seenAt", height);
                scannedCandidate = true;
                break;
            }
        }
        // The two output IDs can already have been spent. Walk the original revision's history in bounded pages.
        if (!scannedCandidate) {
            long stop = Math.min(tip, cursor + 5);
            for (long height = cursor; height <= stop; height++) {
                BlockSpend found = blockSpend(height, original, transaction);
                if (found.spent) {
                    state = found.state;
                    saved.put("seenAt", height);
                    break;
                }
                if (!found.complete || height > tip - 3) break;
                saved.put("cursor", height + 1).put("cursorHash", found.block);
            }
        }
        saved.put("state", state);
        journal.update(saved);
        return saved;
    }

    private static final class BlockSpend {
        final String block, state;
        final boolean complete, spent;
        BlockSpend(String block, String state, boolean complete, boolean spent) {
            this.block = block;
            this.state = state;
            this.complete = complete;
            this.spent = spent;
        }
    }

    private BlockSpend blockSpend(long height, List<String> markers, String transaction) throws Exception {
        JSONObject block = object("txpow block:" + height);
        String blockId = hex(block.getString("txpowid"), 32);
        JSONObject body = block.getJSONObject("body");
        JSONArray others = body.getJSONArray("txnlist");
        boolean complete = true;
        for (int i = -1; i < others.length(); i++) {
            String id = i < 0 ? blockId : hex(others.getString(i), 32);
            JSONObject txn;
            try {
                txn = (i < 0 ? body : object("txpow txpowid:" + id).getJSONObject("body")).getJSONObject("txn");
            } catch (Exception missing) {
                if (!active.getAsBoolean()) throw missing;
                complete = false;
                continue;
            }
            JSONArray inputs = txn.getJSONArray("inputs");
            for (int j = 0; j < inputs.length(); j++) {
                String spent = inputs.getJSONObject(j).optString("coinid");
                boolean watched = false;
                for (String marker : markers) watched |= same(spent, marker);
                if (!watched) continue;
                JSONObject inclusion = object("txpow onchain:" + id);
                if (!inclusion.optBoolean("found") || !same(inclusion.optString("blockid"), blockId))
                    return new BlockSpend(blockId, "pending", false, false);
                boolean ours = same(txn.optString("transactionid"), transaction);
                String state = inclusion.optLong("confirmations") >= 3
                        ? (ours ? "confirmed" : "superseded") : "pending";
                return new BlockSpend(blockId, state, true, true);
            }
        }
        return new BlockSpend(blockId, "pending", complete, false);
    }

    public JSONObject submit(Prepared row, Journal journal) throws Exception {
        require(row.quote.owner == this && row.used.compareAndSet(false, true), "Review a fresh swap.");
        try {
            available(row);
            require(signer != null, "The Trading Account signer is unavailable.");
            CompletableFuture<Void> signed = new CompletableFuture<>();
            signer.sign(row.id, profile.key, () -> !signed.isDone() && active.getAsBoolean(), new MinimaHtlc.PostCb() {
                public void ok(String id) { signed.complete(null); }
                public void err(String error) { signed.completeExceptionally(new java.io.IOException(error)); }
            });
            try { signed.get(120, TimeUnit.SECONDS); }
            finally { signed.cancel(false); }
            JSONObject export = object("txnexport id:" + row.id + " showtxn:true");
            JSONObject signedRow = export.getJSONObject("txn");
            require(same(signedRow.getJSONObject("transaction").getString("transactionid"), row.transaction)
                    && signedRow.getJSONObject("witness").getJSONArray("signatures").length() == 1, "The signed trade differs from the reviewed trade.");
            JSONObject checked = object("txncheck id:" + row.id);
            String invalid = MinimaHtlc.transactionCheckFailure(new JSONObject().put("status", true).put("response", checked));
            require(invalid == null && "0".equals(checked.optString("burn")), invalid == null ? "Unexpected swap burn." : invalid);
            long height = object("block").getLong("block");
            journal.save(new JSONObject().put("transaction", row.transaction).put("receiveCoin", row.receiveCoin)
                    .put("successor", row.successor).put("marker", row.quote.marker).put("inputs", new JSONArray(row.quote.inputs))
                    .put("height", height).put("data", export.getString("data")));
            return object("txnpost id:" + row.id + " auto:false mine:false");
        } finally {
            discard(row);
        }
    }
}
