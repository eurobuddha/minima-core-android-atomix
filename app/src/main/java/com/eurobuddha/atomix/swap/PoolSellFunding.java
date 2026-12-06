package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Journal the exact signed native sale before the first post. Never select fresh inputs for a persisted lock. */
final class PoolSellFunding {
    final PoolBuyNative chain;
    final SharedPreferences prefs;
    final PoolBuyPayments p;
    final String key;
    PoolSellFunding(PoolBuyNative chain,SharedPreferences prefs,String prefix,PoolBuyPayments p){
        this.chain=chain;this.prefs=prefs;this.p=p;key=prefix+"_native_sale_"+p.digest;
    }
    private long height()throws Exception{
        long n=((JSONObject)chain.read("block")).getLong("block");
        PoolBuyPayments.require(n>0,"Unknown native block height.");return n;
    }
    JSONObject saved()throws Exception{
        String s=prefs.getString(key,null);return s==null?null:new JSONObject(s);
    }
    private LinkedHashMap<String,BigDecimal> spendable(String address)throws Exception{
        JSONArray coins=(JSONArray)chain.read("coins address:"+address+" tokenid:0x00 relevant:true sendable:true coinage:3 checkmempool:true");
        LinkedHashMap<String,BigDecimal> values=new LinkedHashMap<>();
        for(int i=0;i<coins.length();i++){
            JSONObject c=coins.getJSONObject(i);String id=c.getString("coinid").toLowerCase(Locale.ROOT);
            if(address.equalsIgnoreCase(c.getString("address")) && "0x00".equalsIgnoreCase(c.getString("tokenid")) && id.matches("0x[0-9a-f]{64}"))
                values.put(id,new BigDecimal(c.getString("amount")));
        }
        return values;
    }
    private List<String> select(LinkedHashMap<String,BigDecimal> values)throws Exception{
        List<String> inputs=SwapEngine.planSellFunding(values,Collections.singletonList(new BigDecimal(p.nativeAtoms,18))).get(0);
        PoolBuyPayments.require(inputs!=null && !inputs.isEmpty(),"Insufficient confirmed MINIMA in the selling wallet.");
        return inputs;
    }
    void requirePrincipal()throws Exception{select(spendable(chain.recipient(p)));}
    private void validate(JSONObject tx,String address,List<String> selected,long height,String expected)throws Exception{
        JSONArray ins=tx.getJSONArray("inputs"),outs=tx.getJSONArray("outputs");
        PoolBuyPayments.require(ins.length()==selected.size() && ins.length()>0 && outs.length()>=1 && outs.length()<=2,"Invalid native sale transaction.");
        Set<String> ids=new LinkedHashSet<>();BigDecimal total=BigDecimal.ZERO;
        for(int i=0;i<ins.length();i++){
            JSONObject c=ins.getJSONObject(i);String id=c.getString("coinid").toLowerCase(Locale.ROOT);
            BigDecimal amount=new BigDecimal(c.getString("amount"));
            PoolBuyPayments.require(ids.add(id) && selected.get(i).equalsIgnoreCase(id) && amount.signum()>0 &&
                    address.equalsIgnoreCase(c.getString("address")) && "0x00".equalsIgnoreCase(c.getString("tokenid")),"Different native sale input.");
            total=total.add(amount);
        }
        JSONObject out=new JSONObject(outs.getJSONObject(0).toString()).put("state",tx.getJSONArray("state"));
        PoolBuyPayments.require(Boolean.TRUE.equals(out.get("storestate")) && PoolBuyNative.matches(p,out,expected,height,SwapEngine.CP_BLOCKS_CHECK)
                && Long.parseLong(MinimaHtlc.stateAt(out,3))<=height+SwapEngine.TIMELOCK_BLOCKS,"Different signed native sale output.");
        BigDecimal change=total.subtract(new BigDecimal(p.nativeAtoms,18));
        if(change.signum()==0){PoolBuyPayments.require(outs.length()==1,"Unexpected change output.");return;}
        JSONObject c=outs.getJSONObject(1);
        PoolBuyPayments.require(change.signum()>0 && Boolean.FALSE.equals(c.get("storestate")) && address.equalsIgnoreCase(c.getString("address"))
                && "0x00".equalsIgnoreCase(c.getString("tokenid")) && change.compareTo(new BigDecimal(c.getString("amount")))==0,"Incorrect sale change.");
    }
    private static MinimaHtlc.PostCb callback(CompletableFuture<String> result){
        return new MinimaHtlc.PostCb(){
            public void ok(String id){result.complete(id);}
            public void err(String msg){result.completeExceptionally(new IOException(msg));}
        };
    }
    String fund()throws Exception{
        p.requireSellerCoverage();
        String address=chain.recipient(p);JSONObject old=saved();
        if(old!=null && prefs.contains(key+"_post"))return old.getString("coin");
        LinkedHashMap<String,BigDecimal> coins=spendable(address);String id,bytes,expected;List<String> selected;
        if(old==null){
            selected=select(coins);BigDecimal total=BigDecimal.ZERO;
            for(String input:selected)total=total.add(coins.get(input));
            CompletableFuture<String> built=new CompletableFuture<>();
            chain.minima.preparePoolSale(selected,total.toPlainString(),new BigDecimal(p.nativeAtoms,18).toPlainString(),new BigDecimal(p.amount,6).toPlainString(),
                    p.deployment.token,p.makerNative,p.trader,p.hash,Math.toIntExact(height()+SwapEngine.TIMELOCK_BLOCKS),address,chain.active,callback(built));
            id=built.get(240,TimeUnit.SECONDS);bytes=null;expected=null;
            PoolBuyPayments.require(id.matches("swap_[0-9a-f]+"),"Invalid signed native transaction identifier.");
        }else{
            bytes=old.getString("bytes");expected=old.getString("coin");selected=new java.util.ArrayList<>();
            JSONArray list=old.getJSONArray("inputs");
            for(int i=0;i<list.length();i++)selected.add(list.getString(i));
            if(!coins.keySet().containsAll(selected))return expected;
            id="pool_"+UUID.randomUUID().toString().replace("-","");
            PoolBuyPayments.require(bytes.matches("0x(?:[0-9a-fA-F]{2})+"),"Invalid saved native sale.");
            chain.read("txnimport id:"+id+" data:"+bytes);
        }
        try{
            JSONObject tx;
            if(old==null){
                JSONObject export=(JSONObject)chain.read("txnexport id:"+id+" showtxn:true");
                tx=export.getJSONObject("txn").getJSONObject("transaction");bytes=export.getString("data");
            }else tx=((JSONObject)chain.read("txnlist id:"+id)).getJSONObject("transaction");
            validate(tx,address,selected,height(),expected);
            JSONObject verdict=(JSONObject)chain.read("txncheck id:"+id);
            PoolBuyPayments.require(MinimaHtlc.transactionCheckFailure(new JSONObject().put("status",true).put("response",verdict))==null,
                    "The native node did not validate the original sale.");
            String coin=tx.getJSONArray("outputs").getJSONObject(0).getString("coinid");
            PoolBuyPayments.require(bytes.matches("0x(?:[0-9a-fA-F]{2})+"),"Missing signed native transaction.");
            if(old==null){
                JSONObject record=new JSONObject().put("coin",coin).put("inputs",new JSONArray(selected)).put("bytes",bytes);
                PoolBuyPayments.require(!prefs.contains(key) && prefs.edit().putString(key,record.toString()).commit(),"Could not save signed native sale.");
            }
            p.requireSellerCoverage();
            JSONObject sent=(JSONObject)chain.read("txnpost id:"+id+" mine:true txndelete:true");
            String txpow=sent.getString("txpowid");
            PoolBuyPayments.require(txpow.matches("0x[0-9a-fA-F]{64}") && prefs.edit().putString(key+"_post",txpow).commit(),"Checking the original native sale.");
            return coin;
        }finally{try{chain.read("txndelete id:"+id);}catch(Exception ignored){}}
    }
    String refund(String coin)throws Exception{
        String posted=prefs.getString(key+"_refund",null);
        String paid=chain.payout(p,coin,null,posted);
        if(paid!=null || posted!=null)return paid;
        JSONObject lock=chain.lock(p,coin,0);
        if(lock==null || height()<=Long.parseLong(MinimaHtlc.stateAt(lock,3)))return null;
        CompletableFuture<String> result=new CompletableFuture<>();
        chain.minima.refund(lock,chain.recipient(p),chain.active,callback(result));
        String tx=result.get(240,TimeUnit.SECONDS);
        PoolBuyPayments.require(tx.matches("0x[0-9a-fA-F]{64}") && prefs.edit().putString(key+"_refund",tx).commit(),"Checking your native refund.");
        return null;
    }
}
