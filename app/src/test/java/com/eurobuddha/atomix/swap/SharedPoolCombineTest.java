package com.eurobuddha.atomix.swap;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.minima.objects.ScriptProof;
import org.minima.objects.Transaction;
import org.minima.objects.base.MiniData;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

/** Combining claims spends only this account's genuine claims, largest first, into one claim of the same total. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE)
public final class SharedPoolCombineTest {
    static String word(int value) { return String.format("0x%064x", value); }
    static String child(String parent, int index) { return new Transaction().calculateCoinID(new MiniData(parent), index).to0xString(); }
    static final String MARKET = "RETURN TRUE", CUSTODY = "RETURN FALSE", KEY = word(0x51), ADDRESS = word(0x52), DOMAIN = word(0x53);
    static final String ESCROW = "0x" + "44".repeat(20), TOKEN = word(0x55), GENESIS = word(0x56);
    static String address(String script) { return new ScriptProof(script).getAddressData().to0xString(); }

    static JSONObject deployment(int version) throws Exception {
        return new JSONObject().put("networkGenesis", GENESIS).put("marketAddress", address(MARKET)).put("marketToken", word(0x57))
                .put("custody", address(CUSTODY)).put("token", TOKEN).put("domain", DOMAIN).put("escrow", ESCROW)
                .put("marketDefinition", "0x00").put("claimFundingVersion", version).put("scripts", new JSONArray().put(MARKET).put(CUSTODY));
    }

    static JSONObject claim(String id, String origin, String amount, String key, String action) throws Exception {
        JSONObject state = new JSONObject().put("0", DOMAIN).put("1", "1").put("2", key).put("6", ESCROW).put("7", origin);
        if (action != null) state.put("20", action);
        return new JSONObject().put("coinid", id).put("address", address(CUSTODY)).put("tokenid", TOKEN).put("tokenamount", amount).put("state", state);
    }

    static SharedPoolTrade trade(int version, JSONArray claims, List<String> sent, int exportChars) throws Exception {
        return new SharedPoolTrade(command -> {
            sent.add(command);
            if (command.equals("status")) return new JSONObject().put("version", "1.1.2-TEST");
            if (command.equals("txpow block:1")) return new JSONObject().put("txpowid", GENESIS);
            if (command.startsWith("scripts address:")) return new JSONObject().put("simple", true).put("publickey", KEY);
            if (command.startsWith("coins tokenid:")) return claims;
            if (command.startsWith("txnexport ")) return new JSONObject().put("data", "0x" + "0".repeat(exportChars - 2)).put("maxLinkHex", 132096)
                    .put("txn", new JSONObject().put("transaction", new JSONObject().put("transactionid", word(0x99))
                            .put("outputs", new JSONArray().put(new JSONObject().put("coinid", word(0x98))))));
            return new JSONObject();
        }, () -> true, new SharedPoolTrade.Profile(deployment(version), ADDRESS, KEY), null);
    }

    @Test public void combinesTheEightLargestGenuineClaimsIntoOne() throws Exception {
        JSONArray claims = new JSONArray();
        String[] ids = new String[10];
        for (int i = 1; i <= 9; i++) {
            // Claim 9 is itself the result of an earlier combination: output zero with the combine marker.
            String origin = word(0x100 + i);
            ids[i] = child(origin, i == 9 ? 0 : 1);
            claims.put(claim(ids[i], origin, i + (i == 3 ? ".5" : ""), KEY, i == 9 ? "10" : null));
        }
        claims.put(claim(child(word(0x200), 1), word(0x200), "50", word(0x77), null));   // another holder
        claims.put(claim(child(word(0x201), 0), word(0x201), "60", KEY, null));          // output zero without the marker
        claims.put(claim(word(0x202), word(0x203), "70", KEY, null));                    // unrelated lineage
        List<String> sent = new ArrayList<>();
        SharedPoolTrade trade = trade(3, claims, sent, 40000);
        assertTrue(trade.canCombine());
        SharedPoolTrade.Quote quote = trade.previewCombine();
        assertTrue(quote.combine);
        assertEquals(8, quote.claims);
        assertEquals("44.5", SharedPoolTrade.plain(quote.pay));
        assertEquals(quote.pay, quote.receive);
        sent.clear();
        SharedPoolTrade.Prepared row = trade.prepare(quote);
        assertTrue(row.fits());
        List<String> inputs = new ArrayList<>(), rest = new ArrayList<>();
        for (String command : sent) {
            if (command.startsWith("txninput ")) inputs.add(command.substring(command.indexOf("coinid:") + 7));
            else if (command.startsWith("txnoutput ") || command.startsWith("txnstate ")) rest.add(command.substring(command.indexOf(' ', command.indexOf("id:")) + 1));
        }
        assertEquals(List.of(ids[9], ids[8], ids[7], ids[6], ids[5], ids[4], ids[3], ids[2]), inputs);
        assertEquals(List.of("address:" + address(CUSTODY) + " tokenid:" + TOKEN + " amount:44.5 storestate:true",
                "port:0 value:" + DOMAIN, "port:1 value:1", "port:2 value:" + KEY, "port:6 value:" + ESCROW,
                "port:7 value:" + ids[9], "port:20 value:10", "port:254 value:" + ADDRESS), rest);
    }

    @Test public void refusesWhenThereIsNothingToCombineOrTheDeploymentForbidsIt() throws Exception {
        JSONArray one = new JSONArray().put(claim(child(word(0x300), 1), word(0x300), "5", KEY, null));
        try { trade(3, one, new ArrayList<>(), 40000).previewCombine(); fail(); }
        catch (IllegalArgumentException expected) { assertEquals("There is nothing to combine.", expected.getMessage()); }
        SharedPoolTrade old = trade(2, one, new ArrayList<>(), 40000);
        assertFalse(old.canCombine());
        try { old.previewCombine(); fail(); }
        catch (IllegalArgumentException expected) { assertEquals("This market cannot combine claims.", expected.getMessage()); }
    }

    @Test public void aRowAtTheStockTransactionLimitDoesNotFit() throws Exception {
        JSONArray two = new JSONArray().put(claim(child(word(0x400), 1), word(0x400), "5", KEY, null))
                .put(claim(child(word(0x401), 1), word(0x401), "5", KEY, null));
        // 57,344 unsigned bytes leave the 8,192-byte allowance for the signature and header.
        SharedPoolTrade under = trade(3, two, new ArrayList<>(), 114688), over = trade(3, two, new ArrayList<>(), 114690);
        assertTrue(under.prepare(under.previewCombine()).fits());
        assertFalse(over.prepare(over.previewCombine()).fits());
    }
}
