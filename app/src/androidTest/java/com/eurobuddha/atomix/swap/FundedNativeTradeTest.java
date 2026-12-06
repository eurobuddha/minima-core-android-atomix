package com.eurobuddha.atomix.swap;

import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import androidx.test.platform.app.InstrumentationRegistry;
import com.eurobuddha.account.AccountVault;
import com.eurobuddha.comms.NodeApi;
import com.eurobuddha.minimaapi.MinimaAPIMessages;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.minima.utils.BIP39;
import static org.junit.Assert.*;

/** A disposable stock APK, using the real Trading Account, node broadcasts and signed transactions. */
public final class FundedNativeTradeTest {
    private final Instrumentation runner = InstrumentationRegistry.getInstrumentation();
    private final Context context = runner.getTargetContext();

    private NodeApi link(boolean enabled) throws Exception {
        assertEquals("true", InstrumentationRegistry.getArguments().getString("pandamoniumDisposable"));
        assertEquals("ranchu", Build.HARDWARE);
        assertEquals("com.eurobuddha.atomix.stock", context.getPackageName());
        assertEquals(1, android.provider.Settings.Global.getInt(context.getContentResolver(),
                android.provider.Settings.Global.AIRPLANE_MODE_ON, 0));
        assertTrue(MinimaAPIMessages.trusted(context, MinimaAPIMessages.MINIMA_BASE_CLASS));
        AtomicReference<NodeApi> link = new AtomicReference<>();
        AtomicReference<Boolean> result = new AtomicReference<>();
        CountDownLatch replied = new CountDownLatch(1);
        runner.runOnMainSync(() -> link.set(new NodeApi(context, state -> {
            result.set(state);
            replied.countDown();
        })));
        assertTrue("Expected the pinned Core to answer pairing", replied.await(15, TimeUnit.SECONDS));
        assertEquals(enabled, result.get());
        return link.get();
    }

    @Test public void identify() throws Exception {
        NodeApi node = link(false);
        try {
            AccountVault vault = new AccountVault(context);
            if (!vault.exists()) vault.storeNewPhrase(BIP39.convertWordListToString(BIP39.getNewWordList()));
            PoolBuyNative chain = new PoolBuyNative(node, new MinimaHtlc(node), () -> true);
            JSONObject wallet = (JSONObject) chain.read("getaddress");
            output("ATX_OWNER " + wallet.getString("publickey") + " " + wallet.getString("address"));
        } finally { runner.runOnMainSync(node::onDestroy); }
    }

    @Test public void settle() throws Exception {
        NodeApi node = link(true);
        try {
            assertEquals("The verified pairing advertises the expected preflight capability",
                    "true".equals(InstrumentationRegistry.getArguments().getString("expectStateless")),
                    node.supportsStatelessTxnCheck());
            File profile = new File(context.getFilesDir(), "pandapools-funded-profile.json");
            assertTrue(profile.isFile() && profile.length() < 131072);
            JSONObject fixture = new JSONObject(new String(java.nio.file.Files.readAllBytes(profile.toPath()), StandardCharsets.UTF_8));
            SharedPoolTrade.Deployment deployment = new SharedPoolTrade.Deployment(fixture);
            MinimaHtlc minima = new MinimaHtlc(node);
            PoolBuyNative chain = new PoolBuyNative(node, minima, node::isEnabled);
            JSONObject owner = (JSONObject) chain.read("getaddress");
            assertEquals(fixture.getString("testOwner"), owner.getString("publickey"));
            assertEquals(fixture.getString("testAddress"), owner.getString("address"));
            SharedPreferences preferences = context.getSharedPreferences("atomix", Context.MODE_PRIVATE);

            JSONArray receipts = new JSONArray();
            String bought = "904.95679854479";
            for (boolean buy : new boolean[]{true, false}) {
                SharedPoolTrade market = SharedPoolTrade.open(node, minima, node::isEnabled, deployment);
                SharedPoolJournal journal = market.journal(preferences);
                SharedPoolTrade.Quote quote = market.preview(buy, buy ? "10" : bought);
                String expected = buy ? bought : "9.909235";
                assertEquals(expected, SharedPoolTrade.plain(quote.receive));
                SharedPoolTrade.Prepared prepared = market.prepare(quote);
                assertEquals(132096, prepared.linkHexLimit);
                JSONObject sent = market.confirm(prepared, journal);
                assertTrue("The reviewed transaction was journalled", sent.getString("data").length() > 40000);
                long deadline = android.os.SystemClock.elapsedRealtime() + 220_000;
                JSONObject settled = market.status(journal);
                while (SharedPoolJournal.pending(settled) && android.os.SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(800);
                    settled = market.status(journal);
                }
                assertEquals("The exact journalled transaction must settle", "confirmed", settled.optString("state"));
                JSONArray outputs = (JSONArray) chain.read("coins coinid:" + settled.getString("receiveCoin"));
                assertEquals(1, outputs.length());
                JSONObject coin = outputs.getJSONObject(0);
                assertEquals(expected, coin.getString(buy ? "amount" : "tokenamount"));
                if (buy) assertEquals(owner.getString("address"), coin.getString("address"));
                else {
                    assertEquals(deployment.custody, coin.getString("address"));
                    assertEquals(owner.getString("publickey"), MinimaHtlc.stateAt(coin, 2));
                }
                JSONObject block = (JSONObject) chain.read("txpow block:" + settled.getLong("seenAt"));
                receipts.put(new JSONObject().put("buy", buy).put("pay", SharedPoolTrade.plain(quote.pay))
                        .put("receive", expected).put("transaction", settled.getString("transaction"))
                        .put("confirmedBlock", settled.getLong("seenAt")).put("blockId", block.getString("txpowid"))
                        .put("signedHexChars", sent.getString("data").length()));
            }
            output("PANDA_FUNDED " + receipts);
        } finally { runner.runOnMainSync(node::onDestroy); }
    }

    private void output(String message) {
        Bundle metrics = new Bundle();
        metrics.putString("stream", message + "\n");
        runner.sendStatus(2, metrics);
    }
}
