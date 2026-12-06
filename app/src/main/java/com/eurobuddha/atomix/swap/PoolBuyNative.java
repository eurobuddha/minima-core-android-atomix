package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.comms.NodeApi;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Calls run on a wallet worker. The regular node IPC and MinimaHtlc keep their callback and signing gates. */
final class PoolBuyNative {
    static final String VAULT="0x62BDD2BBDAC47C133D4A2ABCC87D86A710FF40D28A1ECD2EF4C3A9A7C76EB575";
    final MinimaHtlc minima;
    final NodeApi node;
    final BooleanSupplier active;
    PoolBuyNative(NodeApi node,MinimaHtlc minima,BooleanSupplier active){this.node=node;this.minima=minima;this.active=active;}
    Object read(String command)throws Exception{
        EthTx.requireAuthorized(active);
        CompletableFuture<Object> result=new CompletableFuture<>();
        node.cmd(command,active,new NodeApi.Cb(){
            public void onResult(JSONObject r){
                if(r!=null && Boolean.TRUE.equals(r.opt("status")) && !r.optBoolean("pending") && r.has("response"))result.complete(r.opt("response"));
                else result.completeExceptionally(new IOException("The Minima node could not confirm "+command.split(" ")[0]+"."));
            }
            public void onError(String e){result.completeExceptionally(new IOException(e));}
        });
        return result.get(90,TimeUnit.SECONDS);
    }
    String genesis()throws Exception{
        PoolBuyPayments.require(((JSONObject)read("status")).getString("version").contains("-TEST"),"Expected a private Minima test node.");
        return ((JSONObject)read("txpow block:1")).getString("txpowid");
    }
    JSONObject counterleg(PoolBuyPayments p,String original)throws Exception{return lock(p,original,SwapEngine.REVEAL_MIN_BLOCKS);}
    JSONObject lock(PoolBuyPayments p,String original,int margin)throws Exception{
        read("coinnotify action:add address:"+MinimaHtlc.HTLC_ADDRESS_V13);
        String state=MinimaHtlc.normKey(p.hash);
        JSONArray coins=(JSONArray)read("coins address:"+MinimaHtlc.HTLC_ADDRESS_V13+" tokenid:0x00 state:"+state+" coinage:3 depth:256 checkmempool:true");
        long height=((JSONObject)read("block")).getLong("block");
        PoolBuyPayments.require(height>0,"Missing Minima chain height.");
        for(int i=0;i<coins.length();i++){
            JSONObject c=coins.optJSONObject(i);
            if(matches(p,c,original,height,margin))return c;
        }
        return null;
    }
    static boolean matches(PoolBuyPayments p,JSONObject c,String original,long height,int margin){
            if(c==null || !(c.opt("state") instanceof JSONArray) || !MinimaHtlc.lockSpendable(c))return false;
            String id=c.optString("coinid");
            if(!id.matches("0x[0-9a-fA-F]{64}") || original!=null && !original.equalsIgnoreCase(id)
                    || !VAULT.equalsIgnoreCase(c.optString("address")) || !"0x00".equalsIgnoreCase(c.optString("tokenid")))return false;
            String marker=MinimaHtlc.stateAt(c,2);
            try{
                if(!new BigDecimal(c.optString("amount","")).movePointRight(18).toBigIntegerExact().equals(p.nativeAtoms)
                        || !new BigDecimal(MinimaHtlc.stateAt(c,1)).movePointRight(p.buy?18:6).toBigIntegerExact().equals(p.buy?p.nativeAtoms:p.amount)
                        || (margin>0 && Long.parseLong(MinimaHtlc.stateAt(c,3))-height<margin))return false;
            }catch(ArithmeticException|NumberFormatException malformed){return false;}
            String token=p.buy?"minima":p.deployment.token;
            return (marker.equalsIgnoreCase(token) || marker.equalsIgnoreCase("["+token+"]"))
                    && (p.buy?p.makerNative:p.nativeKey).equalsIgnoreCase(MinimaHtlc.stateAt(c,0)) && (p.buy?p.nativeKey:p.makerNative).equalsIgnoreCase(MinimaHtlc.stateAt(c,4))
                    && p.hash.equalsIgnoreCase(MinimaHtlc.stateAt(c,5)) && (p.buy?p.deployment.account:p.trader).equalsIgnoreCase(MinimaHtlc.stateAt(c,6))
                    && "FALSE".equalsIgnoreCase(MinimaHtlc.stateAt(c,7));
    }
    String claim(JSONObject coin,PoolBuyPayments p,String secret)throws Exception{
        p.requireCollectable();EthTx.requireAuthorized(active);
        PoolBuyPayments.require(MinimaHtlc.verifyPreimage(secret,p.hash),"Missing the original private swap secret.");
        // Recheck time immediately before each queued node command as well as before disclosing the secret.
        String recipient=recipient(p);
        long available=p.expires-p.time(p.block("latest"))-SwapEngine.REVEAL_MIN_SECS;
        long stop=System.nanoTime()+TimeUnit.SECONDS.toNanos(Math.max(0L,available));
        CompletableFuture<String> answer=new CompletableFuture<>();
        minima.claim(coin,p.hash,secret,recipient,()->active.getAsBoolean() && System.nanoTime()<stop,new MinimaHtlc.PostCb(){
            public void ok(String hash){answer.complete(hash);}
            public void err(String error){answer.completeExceptionally(new IOException(error));}
        });
        String hash=answer.get(240,TimeUnit.SECONDS);
        PoolBuyPayments.require(hash!=null && hash.matches("0x[0-9a-fA-F]{64}"),"Checking the original native claim.");
        return hash;
    }
    String recipient(PoolBuyPayments p)throws Exception {
        String address=((JSONObject)read("runscript script:\"RETURN SIGNEDBY("+p.nativeKey+")\"")).getJSONObject("clean").getString("address");
        PoolBuyPayments.require(address.matches("0x[0-9a-fA-F]{64}"),"Invalid native payout destination.");
        return address;
    }
    String payout(PoolBuyPayments p,String coin,String secret,String submitted)throws Exception {
        if(coin==null)return null;
        String address=recipient(p);
        if(submitted!=null){
            JSONObject inc=(JSONObject)read("txpow onchain:"+submitted);
            if(inc.optBoolean("found") && inc.optInt("confirmations")>=3){
                // The account wallet may recognize its pre-mining id. Only the mined id identifies the payout.
                Object raw=null;
                try{raw=read("txpow txpowid:"+submitted);}catch(java.util.concurrent.ExecutionException unavailable){}
                if(raw instanceof JSONObject){
                    JSONObject pow=(JSONObject)raw;
                    if(submitted.equalsIgnoreCase(pow.optString("txpowid")) && pays(pow,p,coin,secret,address))return submitted;
                }
            }
        }
        JSONArray candidates=(JSONArray)read("txpow address:"+VAULT);
        for(int i=0;i<candidates.length();i++){
            JSONObject pow=candidates.optJSONObject(i);
            if(!pays(pow,p,coin,secret,address))continue;
            String hash=pow.getString("txpowid");JSONObject inc=(JSONObject)read("txpow onchain:"+hash);
            if(inc.optBoolean("found") && inc.optInt("confirmations")>=3)return hash;
        }
        return null;
    }
    private static boolean pays(JSONObject pow,PoolBuyPayments p,String coin,String secret,String address){
        try{
            if(pow==null || !pow.optString("txpowid").matches("0x[0-9a-fA-F]{64}"))return false;
            JSONObject tx=pow.getJSONObject("body").getJSONObject("txn");
            if(secret!=null && (!secret.equalsIgnoreCase(MinimaHtlc.stateAt(tx,100)) || !p.hash.equalsIgnoreCase(MinimaHtlc.stateAt(tx,101))))return false;
            JSONArray ins=tx.getJSONArray("inputs"),outs=tx.getJSONArray("outputs");
            boolean spent=false;
            for(int i=0;i<ins.length();i++)if(coin.equalsIgnoreCase(ins.getJSONObject(i).optString("coinid")))spent=true;
            if(!spent)return false;
            BigDecimal due=new BigDecimal(p.nativeAtoms,18);
            if(secret!=null)due=due.subtract(new BigDecimal("0.0001"));
            for(int i=0;i<outs.length();i++){
                JSONObject out=outs.getJSONObject(i);
                if(address.equalsIgnoreCase(out.optString("address")) && "0x00".equalsIgnoreCase(out.optString("tokenid"))
                        && due.compareTo(new BigDecimal(out.getString("amount")))==0)return true;
            }
        }catch(org.json.JSONException|NumberFormatException malformed){return false;}
        return false;
    }
}
