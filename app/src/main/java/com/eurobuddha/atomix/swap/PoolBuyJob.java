package com.eurobuddha.atomix.swap;

import android.content.Context;
import android.content.SharedPreferences;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.comms.NodeApi;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.web3j.crypto.Credentials;

/** One approved pool trade per wallet. The signed payment journal survives either Android host restarting. */
public final class PoolBuyJob {
    private static final AtomicBoolean running=new AtomicBoolean();
    final SharedPreferences prefs;
    final PoolTestNetwork network;
    final PoolBuyNative nativeChain;
    final Credentials owner;
    final com.eurobuddha.comms.CryptoProvider channel;
    final String identity,prefix,nativeKey;
    final BooleanSupplier active;

    public PoolBuyJob(SharedPreferences prefs,PoolTestNetwork network,NodeApi node,MinimaHtlc minima,Credentials owner,
                      String identity,BooleanSupplier current){this(prefs,network,node,minima,owner,identity,null,current);}
    public PoolBuyJob(SharedPreferences prefs,PoolTestNetwork network,NodeApi node,MinimaHtlc minima,Credentials owner,
                      String identity,com.eurobuddha.comms.CryptoProvider channel,BooleanSupplier current){
        this.channel=channel;
        this.prefs=prefs;this.network=network;this.owner=owner;this.identity=identity;
        prefix=PoolQuoteMail.key(identity,owner.getAddress());nativeKey=minima.myPubkey();
        active=()->current.getAsBoolean() && nativeKey!=null && nativeKey.equalsIgnoreCase(minima.myPubkey());
        nativeChain=new PoolBuyNative(node,minima,active);
    }
    public static JSONObject latest(SharedPreferences prefs,String identity,String trader)throws Exception {
        String prefix=PoolQuoteMail.key(identity,trader),digest=prefs.getString(prefix+"_lastBuy",null);
        return digest==null?null:new JSONObject(prefs.getString(prefix+"_buy_"+digest,""));
    }
    public static java.util.List<String> unfinished(SharedPreferences prefs) {
        java.util.List<String> open = new java.util.ArrayList<>();
        for (String key : prefs.getAll().keySet()) {
            if (!key.startsWith("pool_quote_") || !key.endsWith("_lastBuy")) continue;
            String digest = prefs.getString(key, "");
            String prefix = key.substring(0, key.length() - "_lastBuy".length());
            try {
                org.json.JSONObject row = new org.json.JSONObject(prefs.getString(prefix + "_buy_" + digest, ""));
                if (!digest.matches("0x[0-9a-f]{64}") || !digest.equals(row.getString("digest"))
                        || !(row.get("finished") instanceof Boolean)) throw new org.json.JSONException("Invalid pool swap");
                if (!row.getBoolean("finished")) open.add("PandaPools swap in flight · " + digest);
            } catch (org.json.JSONException invalid) {
                open.add("PandaPools swap record unreadable");
            }
        }
        return open;
    }
    private JSONObject load(String key)throws Exception{return new JSONObject(prefs.getString(key,""));}
    private PoolBuyPayments payment(String digest)throws Exception {
        EthTx.requireAuthorized(active);
        PoolBuyPayments.require(network!=null && digest.matches("0x[0-9a-f]{64}"),"Missing a private pool agreement.");
        JSONObject firm=load(prefix+"_firm_"+digest);
        PoolBuyPayments.require(identity.equalsIgnoreCase(firm.getString("from")) && digest.equals(firm.getString("digest")),"Different trading identity.");
        return new PoolBuyPayments(network.rpc,network.pins,nativeChain.genesis(),nativeKey,owner,firm,active);
    }
    String secret(PoolBuyPayments p)throws Exception{
        String secret=prefs.getString(prefix+"_secret_"+p.hash,null);
        PoolBuyPayments.require(secret!=null && MinimaHtlc.verifyPreimage(secret,p.hash),"Could not verify the original swap secret.");
        return secret;
    }
    public JSONObject confirm(String digest)throws Exception{return confirm(digest,null);}
    public JSONObject confirm(String digest, Context profileContext)throws Exception{
        PoolBuyPayments p=payment(digest);
        String key=prefix+"_buy_"+digest;
        if(prefs.contains(key))return load(key);
        JSONObject tip=p.block("latest");
        PoolBuyPayments.require(p.time(tip)<p.fundingDeadline,"The firm quote expired. Request a new quote.");
        PoolBuyPayments.require(EthRpc.transactionCount(tip.get("baseFeePerGas")).add(p.gas.tip).compareTo(p.gas.cap)<=0,
                "Ethereum fees exceed your approved cap.");
        p.requireFunds();secret(p);
        if(!p.buy){
            PoolBuyPayments.require(channel!=null && identity.equalsIgnoreCase(channel.identity()),"Missing sale messaging wallet.");
            new PoolSellFunding(nativeChain,prefs,prefix,p).requirePrincipal();
        }
        JSONObject request=load(prefix+"_firm_"+digest).getJSONObject("request");
        JSONObject row=new JSONObject().put("digest",digest).put("buy",p.buy).put("finished",false).put("status","Swap confirmed")
                .put("pay",request.getString("pay")).put("receive",request.getString("minimum"));
        synchronized(PoolBuyJob.class){
            EthTx.requireAuthorized(active);
            if(profileContext!=null){
                PoolTestNetwork selected=PoolTestNetwork.load(profileContext);
                if(selected==null || !selected.pins.toString().equals(network.pins.toString()))
                    throw new java.io.IOException("The private network changed. Review the quote again.");
            }
            if(prefs.contains(key))return load(key);
            JSONObject old=latest(prefs,identity,p.trader);
            PoolBuyPayments.require(old==null || old.getBoolean("finished"),"Your previous pool swap is still settling.");
            PoolBuyPayments.require(prefs.edit().putString(key,row.toString()).putString(prefix+"_lastBuy",digest).commit(),"Could not save swap approval.");
        }
        return row;
    }
    private JSONObject save(JSONObject row,String status,boolean done)throws Exception{
        EthTx.requireAuthorized(active);
        row.put("status",status).put("finished",done).remove("wait");
        PoolBuyPayments.require(prefs.edit().putString(prefix+"_buy_"+row.getString("digest"),row.toString()).commit(),"Could not save pool progress.");
        return row;
    }
    public JSONObject tick(String digest)throws Exception{
        JSONObject row=load(prefix+"_buy_"+digest);
        PoolBuyPayments.require(row.getString("digest").equals(digest),"Missing swap approval.");
        if(row.getBoolean("finished"))return row;
        PoolBuyPayments p=payment(digest);
        JSONObject head=p.block("finalized"),tip=p.block("latest");
        EthHtlc.Contract leg=p.leg(head);
        String opened=p.saved("open");
        if(opened==null && p.time(tip)>=p.fundingDeadline)return save(row,"Quote expired before funding",true);
        if(leg==null && p.time(tip)<p.fundingDeadline){
            String step=p.fund();
            if(step!=null){row.put(step+"Tx",p.saved(step));return save(row,"Funding the swap",false);}
        }
        if(!p.buy)return sell(row,p,head,tip,leg,opened);
        if(leg==null && p.time(head)<=p.expires)return save(row,"Waiting for the USDT lock or deposit expiry",false);
        String coin=row.optString("nativeCoin",null),posted=row.optString("nativeTx",null);
        if(leg!=null && !leg.refunded && !leg.withdrawn){
            if(p.time(head)>=p.expires){
                row.put("refundTx",p.pay("terminal"));return save(row,"Refunding your USDT",false);
            }
            if(p.time(tip)+SwapEngine.REVEAL_MIN_SECS>=p.expires)return save(row,"Waiting for the refund window",false);
            String secret=secret(p);
            if(coin!=null){
                String paid=nativeChain.payout(p,coin,secret,posted);
                if(paid!=null){row.put("nativeTx",paid);return save(row,"MINIMA received. Waiting for USDT settlement",false);}
            }
            if(posted!=null)return save(row,"Confirming your MINIMA claim",false);
            JSONObject lock=nativeChain.counterleg(p,coin);
            if(lock==null)return save(row,coin==null?"Waiting for the maker’s MINIMA lock":"Checking your MINIMA claim",false);
            if(coin==null){
                row.put("nativeCoin",lock.getString("coinid"));
                save(row,"Claiming your MINIMA",false);
            }
            row.put("nativeTx",nativeChain.claim(lock,p,secret));
            return save(row,"Confirming your MINIMA claim",false);
        }
        if(opened!=null){
            if(!p.included(opened,head))return save(row,"Checking your original gas deposit",false);
            String released=p.pay("release");row.put("releaseTx",released);
            if(!p.included(released,head))return save(row,"Returning unused ETH",false);
        }
        if(leg!=null && leg.withdrawn){
            String secret=secret(p);
            PoolBuyPayments.require(secret.equalsIgnoreCase(leg.preimage),"The settled USDT preimage differs from the approved trade.");
            String paid=nativeChain.payout(p,coin,secret,posted);
            if(paid==null)return save(row,"Confirming your MINIMA payout",false);
            row.put("nativeTx",paid);
            return save(row,"Swap complete",true);
        }
        if(leg!=null && leg.refunded && coin!=null && nativeChain.payout(p,coin,secret(p),posted)!=null)
            return save(row,"MINIMA received. USDT refunded after maker timeout",true);
        return save(row,leg!=null && leg.refunded?"Refunded":"Expired · unused ETH returned",true);
    }
    private JSONObject sell(JSONObject row,PoolBuyPayments p,JSONObject head,JSONObject tip,EthHtlc.Contract leg,String opened)throws Exception{
        PoolSellFunding nativeSale=new PoolSellFunding(nativeChain,prefs,prefix,p);
        JSONObject original=nativeSale.saved();
        String coin=original==null?null:original.getString("coin");
        if(leg==null && p.time(head)<=p.expires){
            if(p.time(tip)>=p.expires-SwapEngine.REVEAL_MIN_SECS)return save(row,"Waiting for the refund window",false);
            JSONObject lock=coin==null?null:nativeChain.lock(p,coin,SwapEngine.CP_BLOCKS_CHECK);
            if(lock==null){
                if(p.time(tip)>=p.fundingDeadline)return save(row,"Waiting for the unused deposit or original MINIMA lock",false);
                row.put("nativeCoin",nativeSale.fund());
                return save(row,"Confirming your MINIMA lock",false);
            }
            row.put("nativeCoin",coin);
            JSONObject firm=load(prefix+"_firm_"+p.digest),witness=row.optJSONObject("sellAuthorization");
            if(witness==null){
                org.json.JSONArray coins=(org.json.JSONArray)nativeChain.read(PoolQuoteMail.query(firm));
                witness=PoolQuoteMail.sellLock(firm,coins,channel);
                if(witness==null)return save(row,"Waiting for the maker’s signed USDT lock",false);
            }
            row.put("sellLockTx",p.pay("sellLock",witness,null));
            row.put("sellAuthorization",witness);
            return save(row,"Confirming the USDT lock",false);
        }
        if(leg!=null && !leg.refunded && !leg.withdrawn){
            if(p.time(tip)>=p.expires-SwapEngine.REVEAL_MIN_SECS)return save(row,"Waiting for the trader-funded USDT refund",false);
            PoolBuyPayments.require(coin!=null && nativeChain.lock(p,coin,SwapEngine.REVEAL_MIN_BLOCKS)!=null,"Checking your original confirmed MINIMA lock.");
            row.put("claimTx",p.pay("terminal",null,secret(p)));
            return save(row,"Claiming your USDT",false);
        }
        if(opened!=null){
            if(!p.included(opened,head))return save(row,"Checking the original ETH deposit",false);
            String released=p.pay("release");row.put("releaseTx",released);
            if(!p.included(released,head))return save(row,"Returning unused ETH",false);
        }
        if(leg!=null && leg.withdrawn){
            PoolBuyPayments.require(coin!=null && secret(p).equalsIgnoreCase(leg.preimage),"Different USDT settlement.");
            return save(row,"Swap complete",true);
        }
        if(coin!=null){
            String returned=nativeSale.refund(coin);
            if(returned==null)return save(row,"Waiting for your MINIMA refund",false);
            row.put("nativeTx",returned);return save(row,"Refunded",true);
        }
        return save(row,"Expired · unused ETH returned",true);
    }
    public static void advance(Context context,SharedPreferences prefs,NodeApi node,MinimaHtlc minima,Credentials owner,
                               com.eurobuddha.comms.CryptoProvider channel,BooleanSupplier current,Runnable changed){
        String identity=channel==null?null:channel.identity();
        if(owner==null || identity==null || minima==null || !minima.ready())return;
        final JSONObject row;
        try{row=latest(prefs,identity,owner.getAddress());}catch(Exception unreadable){return;}
        if(row==null || row.optBoolean("finished") || !running.compareAndSet(false,true))return;
        new Thread(()->{
            try {
                PoolBuyJob job=new PoolBuyJob(prefs,PoolTestNetwork.load(context),node,minima,owner,identity,channel,current);
                job.tick(row.getString("digest"));
            }catch(Exception e){
                if(current.getAsBoolean()){
                    String key=PoolQuoteMail.key(identity,owner.getAddress())+"_buy_"+row.optString("digest");
                    try{
                        JSONObject saved=new JSONObject(prefs.getString(key,""));
                        saved.put("wait",e.getMessage()==null?"Waiting for the node":e.getMessage());
                        prefs.edit().putString(key,saved.toString()).commit();
                    }catch(Exception ignored){}
                }
            }finally{running.set(false);if(changed!=null)changed.run();}
        },"PandaPools settlement").start();
    }
}
