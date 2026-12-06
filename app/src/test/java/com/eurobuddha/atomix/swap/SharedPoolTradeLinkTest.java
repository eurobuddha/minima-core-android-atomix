package com.eurobuddha.atomix.swap;

import com.eurobuddha.account.AccountKeys;
import com.eurobuddha.account.KeyUses;
import com.eurobuddha.account.VirtualWallet;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.minima.objects.base.MiniData;
import static org.junit.Assert.*;

/** Real handset Trading Account, with only its transport connected to the private stock node over loopback. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
public final class SharedPoolTradeLinkTest {
    @Test public void privateMarketSettlesBothWaysOnTheLargerLink() throws Exception {
        String env = System.getenv("PANDAPOOLS_ANDROID_NATIVE");
        Assume.assumeNotNull(env);
        Path directory = Path.of(env);
        Map<Integer, Integer> used = new HashMap<>();
        int[] reservedLeaves = {0};
        KeyUses uses = new KeyUses() {
            public int currentUses(int index) { return used.getOrDefault(index, 0); }
            public int reserveNextUse(int index) {
                int next = currentUses(index);
                used.put(index, next + 1);
                reservedLeaves[0]++;
                return next;
            }
            public void recordExternalUses(int index, int count) { used.merge(index, count, Math::max); }
            public Map<Integer, Integer> snapshotAllUses() { return Map.copyOf(used); }
        };
        byte[] seed = new byte[64];
        new SecureRandom().nextBytes(seed);
        AccountKeys account = AccountKeys.fromBase(new MiniData(seed).to0xString(), uses, null);
        account.setLeafSlot(AccountKeys.SLOT_ATOMIX);
        String key = account.publicKey(0), address = account.address(0);
        PoolBuyJobTest.report(directory, "native-identity.json", new JSONObject().put("key", key).put("address", address));
        Path ready = directory.resolve("native-ready.json");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
        while (!Files.exists(ready) && System.nanoTime() < deadline) Thread.sleep(400);
        JSONObject input = new JSONObject(new String(Files.readAllBytes(ready), StandardCharsets.UTF_8));
        String container = input.getString("container");
        assertTrue(container.matches("pandapools-archive-wallet-[0-9a-f-]{36}"));
        int[] sends = {0};
        boolean[] losePostReply = {false};
        JSONObject[] acceptedPost = {null};
        SharedPoolJournal[] pendingJournal = {null};
        int[] payloadLimit = {VirtualWallet.MAX_POST_HEX};
        Map<String, Integer> commandChars = new HashMap<>();
        Map<String, Integer> replyChars = new HashMap<>();
        VirtualWallet.Node node = new VirtualWallet.Node() {
            public int transactionLinkHexLimit() { return payloadLimit[0]; }
            public JSONObject call(String command) throws Exception {
                String verb = command.split(" ", 2)[0];
                if ("postfrom".equals(verb)) {
                    JSONObject saved = pendingJournal[0].latest();
                    assertTrue("The swap must be committed before posting", SharedPoolJournal.pending(saved));
                    assertTrue(saved.getString("data").length() > 40000);
                    sends[0]++;
                }
                String url = "http://127.0.0.1:41105/" + URLEncoder.encode(command, StandardCharsets.UTF_8).replace("+", "%20");
                Process child = new ProcessBuilder("docker", "exec", container, "wget", "-q", "-T", "90", "-O", "-", url).start();
                String reply = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (child.waitFor() != 0) throw new IllegalStateException("Private RPC failed for " + verb);
                if ("txnimport".equals(verb) || "postfrom".equals(verb)) {
                    commandChars.put(verb, command.length());
                    replyChars.put(verb, reply.length());
                }
                JSONObject result = new JSONObject(reply);
                if ("postfrom".equals(verb)) {
                    acceptedPost[0] = result.getJSONObject("response");
                    if (losePostReply[0]) throw new java.io.IOException("Fixture lost the reply after Minima accepted the swap.");
                }
                return result;
            }
        };
        JSONObject profile = input.getJSONObject("profile");
        VirtualWallet.Store walletStore = new VirtualWallet.Store() {
            int count = 1;
            String postLog = "{}";
            final java.util.Set<String> signed = new java.util.HashSet<>();
            public String posted() { return postLog; }
            public boolean savePosted(String json) { postLog = json; return true; }
            public boolean recordSigned(String txid) { signed.add(txid); return true; }
            public boolean signedHere(String txid) { return signed.contains(txid); }
            public int keyCount() { return count; }
            public void setKeyCount(int value) { count = value; }
        };
        // Keep the original stable archive available. The current-time fixture uses the production wallet clock.
        boolean useWallClock = System.getenv("PANDAPOOLS_WALLET_GENESIS_MS") != null;
        java.util.concurrent.atomic.AtomicLong chainClock = new java.util.concurrent.atomic.AtomicLong();
        VirtualWallet.Clock clock = useWallClock ? System::currentTimeMillis : chainClock::get;
        VirtualWallet wallet = new VirtualWallet(node, account, walletStore, java.util.Set.of(MinimaHtlc.HTLC_ADDRESSES), clock);
        SharedPoolTrade.Commands rpc = command -> {
            JSONObject reply = wallet.handle(command);
            if (reply == null) reply = node.call(command);
            if (!reply.optBoolean("status")) throw new IllegalStateException(reply.optString("error", reply.optString("message", command.split(" ")[0] + " refused")));
            return reply.get("response");
        };
        // Replicate the normal pairing setup for the disposable Trading Account before reading its coins.
        wallet.ensureTracked();
        rpc.read("getaddress");
        SharedPoolTrade trade = new SharedPoolTrade(rpc, () -> true, new SharedPoolTrade.Profile(profile, address, key),
                (id, pubkey, authorized, callback) -> {
                    assertTrue(authorized.getAsBoolean());
                    try {
                        if (!useWallClock) chainClock.set(((JSONObject) rpc.read("block")).getLong("timemilli"));
                        rpc.read("txnsign id:" + id + " publickey:" + pubkey);
                        callback.ok(id);
                    } catch (Exception error) {
                        callback.err(error.toString());
                    }
                });
        android.content.SharedPreferences preferences = RuntimeEnvironment.getApplication()
                .getSharedPreferences("native-pool-regression", android.content.Context.MODE_PRIVATE);
        JSONArray refused = new JSONArray();
        for (boolean buy : new boolean[]{true, false}) {
            SharedPoolTrade.Quote quote = trade.preview(buy, buy ? "10" : "1");
            assertEquals(buy ? "904.95679854479" : "0.009949", SharedPoolTrade.plain(quote.receive));
            SharedPoolTrade.Prepared prepared = trade.prepare(quote);
            try {
                assertEquals(VirtualWallet.MAX_POST_HEX, prepared.linkHexLimit);
                assertTrue(prepared.unsignedHexChars > prepared.linkHexLimit);
                try {
                    trade.submit(prepared, row -> fail("An oversized swap reached the signed journal"));
                    fail("An oversized swap reached the node link");
                } catch (IllegalArgumentException expected) {
                    assertEquals("This swap exceeds the Android node link before signing.", expected.getMessage());
                }
                assertEquals(0, reservedLeaves[0]);
                assertEquals(0, sends[0]);
                refused.put(new JSONObject().put("direction", buy ? "buy-minima" : "sell-minima")
                        .put("unsignedHexChars", prepared.unsignedHexChars));
            } finally {
                trade.discard(prepared);
            }
        }

        payloadLimit[0] = VirtualWallet.transactionHexLimit(256000);
        JSONArray settled = new JSONArray();
        String roundTripMinima = "10";
        for (boolean buy : new boolean[]{true, false}) {
            long started = System.nanoTime();
            SharedPoolTrade.Quote quote = trade.preview(buy, roundTripMinima);
            String quotedReceive = buy ? "904.95679854479" : "9.909235";
            assertEquals(quotedReceive, SharedPoolTrade.plain(quote.receive));
            SharedPoolTrade.Prepared prepared = trade.prepare(quote);
            assertEquals(payloadLimit[0], prepared.linkHexLimit);
            assertTrue(prepared.unsignedHexChars <= payloadLimit[0]);
            SharedPoolJournal journal = trade.journal(preferences);
            pendingJournal[0] = journal;
            losePostReply[0] = !buy;
            try {
                JSONObject record = trade.confirm(prepared, journal);
                assertEquals(settled.length() + 1, sends[0]);
                assertTrue(SharedPoolJournal.pending(record));
                assertEquals(1, SharedPoolJournal.unfinished(preferences).size());
                JSONObject post = acceptedPost[0];
                String txpow = post.getString("txpowid");
                JSONObject body = post.getJSONObject("body");
                assertEquals(record.getString("transaction"), body.getJSONObject("txn").getString("transactionid"));
                assertEquals(1, body.getJSONObject("witness").getJSONArray("signatures").length());
                SharedPoolTrade reopened = new SharedPoolTrade(rpc, () -> true, new SharedPoolTrade.Profile(profile, address, key),
                        (id, pubkey, authorized, callback) -> fail("Reopening a receipt must never sign another transaction"));
                SharedPoolJournal reopenedJournal = reopened.journal(RuntimeEnvironment.getApplication()
                        .getSharedPreferences("native-pool-regression", android.content.Context.MODE_PRIVATE));
                JSONObject confirmed = confirmed(reopened, reopenedJournal);
                assertEquals(record.getString("transaction"), confirmed.getString("transaction"));
                assertEquals(settled.length() + 1, sends[0]);
                assertTrue(SharedPoolJournal.unfinished(preferences).isEmpty());
                JSONObject block = (JSONObject) rpc.read("txpow block:" + confirmed.getLong("seenAt"));
                String mined = transactionInBlock(rpc, block, record.getString("transaction"));
                assertNotNull("Exact reviewed transaction is in the block", mined);
                JSONArray outputs = (JSONArray) rpc.read("coins coinid:" + record.getString("receiveCoin"));
                assertEquals(1, outputs.length());
                JSONObject output = outputs.getJSONObject(0);
                String received = output.getString(buy ? "amount" : "tokenamount");
                assertEquals(quotedReceive, received);
                assertTrue(output.getString("address").equalsIgnoreCase(buy ? address : profile.getString("custody")));
                if (buy) {
                    roundTripMinima = received;
                } else {
                    JSONArray state = output.getJSONArray("state");
                    boolean ownsClaim = false;
                    for (int i = 0; i < state.length(); i++) {
                        JSONObject field = state.getJSONObject(i);
                        if (field.getInt("port") == 2 && key.equalsIgnoreCase(field.getString("data"))) ownsClaim = true;
                    }
                    assertTrue("The seller must own the custody claim", ownsClaim);
                    assertTrue("The seller claim tracks the Android account",
                            address.equalsIgnoreCase(MinimaHtlc.stateAt(output, VirtualWallet.OWNER_PORT)));
                }
                settled.put(new JSONObject().put("direction", buy ? "buy-minima" : "sell-minima")
                        .put("pay", SharedPoolTrade.plain(quote.pay)).put("received", received)
                        .put("fee", SharedPoolTrade.plain(quote.fee)).put("unsignedHexChars", prepared.unsignedHexChars)
                        .put("signedHexChars", record.getString("data").length())
                        .put("checkImportCommandChars", commandChars.get("txnimport"))
                        .put("checkImportReplyChars", replyChars.get("txnimport"))
                        .put("postCommandChars", commandChars.get("postfrom")).put("postReplyChars", replyChars.get("postfrom"))
                        .put("submissionId", txpow).put("minedTxPoW", mined).put("transaction", record.getString("transaction"))
                        .put("confirmedBlock", confirmed.getLong("seenAt")).put("blockId", block.getString("txpowid"))
                        .put("reopenedJournalConfirmed", true).put("lostPostReply", losePostReply[0])
                        .put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)));
            } finally {
                trade.discard(prepared);
            }
        }
        assertEquals(2, sends[0]);
        assertEquals(2, reservedLeaves[0]);
        PoolBuyJobTest.report(directory, "android-native-result.json", new JSONObject()
                .put("wallet", "AtomiX Trading Account VirtualWallet").put("nodeVersion", ((JSONObject) rpc.read("status")).getString("version"))
                .put("transport", "instrumented JVM loopback, with Android IPC capacity")
                .put("legacyRejected", refused).put("legacyLinkHexLimit", VirtualWallet.MAX_POST_HEX)
                .put("pairedLinkHexLimit", payloadLimit[0]).put("settled", settled)
                .put("usedProductionWalletClock", useWallClock)
                .put("keyUses", reservedLeaves[0]).put("nodeSubmissions", sends[0]));
    }

    private static String transactionInBlock(SharedPoolTrade.Commands rpc, JSONObject block, String transaction) throws Exception {
        JSONObject body = block.getJSONObject("body");
        if (transaction.equalsIgnoreCase(body.getJSONObject("txn").optString("transactionid")))
            return block.getString("txpowid");
        JSONArray members = body.getJSONArray("txnlist");
        for (int i = 0; i < members.length(); i++) {
            String id = members.getString(i);
            JSONObject mined = (JSONObject) rpc.read("txpow txpowid:" + id);
            if (transaction.equalsIgnoreCase(mined.getJSONObject("body").getJSONObject("txn").optString("transactionid")))
                return id;
        }
        return null;
    }

    private static JSONObject confirmed(SharedPoolTrade wallet, SharedPoolJournal journal) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        do {
            JSONObject receipt = wallet.status(journal);
            assertNotNull(receipt);
            if ("confirmed".equals(receipt.getString("state"))) return receipt;
            assertEquals("pending", receipt.getString("state"));
            Thread.sleep(900);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Trade did not confirm: " + journal.latest().getString("transaction"));
    }
}
