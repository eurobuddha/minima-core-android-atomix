package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.minimaapi.ethereum.EthereumTransactions;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collections;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.*;
import org.web3j.abi.datatypes.generated.*;
import org.web3j.crypto.Credentials;
import org.web3j.utils.Numeric;

/** Private pool wallet. Every transaction field comes from the independently verified firm agreement. */
final class PoolBuyPayments {
    final EthRpc rpc;
    final Credentials signer;
    final PoolDeployment deployment;
    final PoolReview.Gas gas;
    final String digest,hash,id,trader,nativeKey,makerNative;
    final BigInteger amount,nativeAtoms,allowance;
    final long expires,fundingDeadline;
    final boolean buy;
    private final StaticStruct trade,fees;
    private final BooleanSupplier active;

    PoolBuyPayments(EthRpc rpc,JSONObject pins,String nativeGenesis,String nativePublicKey,Credentials signer,
                    JSONObject saved,BooleanSupplier active)throws Exception {
        this.rpc=rpc;this.signer=signer;this.active=active;
        JSONObject request=saved.getJSONObject("request"),terms=request.getJSONObject("terms"),domain=terms.getJSONObject("domain");
        JSONObject m=terms.getJSONObject("message"),review=saved.getJSONObject("gasReview");
        require(m.get("buy") instanceof Boolean,"Missing trade direction.");
        buy=m.getBoolean("buy");digest=terms.getString("digest");trader=signer.getAddress();
        require(domain.getString("chainId").equals("31337") && domain.getString("name").equals("PandaPools AtomiX market")
                && domain.getString("version").equals("1") && digest.matches("0x[0-9a-f]{64}") && digest.equals(saved.getString("digest"))
                && trader.equalsIgnoreCase(m.getString("trader"))
                && nativeGenesis.equalsIgnoreCase(m.getString("nativeGenesis")) && nativePublicKey.equalsIgnoreCase(m.getString("traderNative")),
                "Different pool, network or trading wallet.");
        deployment=PoolDeployment.verify(rpc::call,pins,nativeGenesis,domain.getString("verifyingContract"),saved.getString("creationTx"));
        require(deployment.owner.equalsIgnoreCase(saved.getString("owner")) && deployment.token.equalsIgnoreCase(m.getString("token"))
                && deployment.vault.equalsIgnoreCase(m.getString("vault"))
                && PoolAgreement.signedBy(terms,request.getString("signature"),trader,false)
                && PoolAgreement.signedBy(terms,saved.getString("firmSignature"),deployment.owner,true),"Could not verify both signatures on the pool trade.");
        hash=m.getString("hashlock");id=EthHtlc.contractId(hash);nativeKey=m.getString("traderNative");makerNative=m.getString("makerNative");
        amount=PoolReview.Gas.uint(m,"usdtAmount");nativeAtoms=PoolReview.Gas.uint(m,"nativeLock");
        expires=m.getLong("ethExpiry");fundingDeadline=m.getLong("quoteExpiry");
        require(fundingDeadline>0 && expires>fundingDeadline && expires-fundingDeadline<=(buy?SwapEngine.TIMELOCK_SECS:SwapEngine.CP_SECS),
                "Invalid pool funding deadline.");
        gas=PoolReview.Gas.restore(m,review);allowance=PoolReview.Gas.uint(review,"allowance");
        PoolReview q=PoolReview.fromRequest(request);
        require(q.usdtAtoms.equals(amount) && q.nativeLock.movePointRight(18).toBigIntegerExact().equals(nativeAtoms)
                && q.receive.compareTo(new BigDecimal(request.getString("minimum")))==0
                && q.receive.movePointRight(buy?18:6).toBigIntegerExact().equals(PoolReview.Gas.uint(m,"minimumOutput")),"The pool payment differs from the reviewed curve.");
        trade=new StaticStruct(new Bytes32(Numeric.hexStringToByteArray(hash)),new Uint48(BigInteger.valueOf(expires)),new Bool(buy),
                new Bytes32(Numeric.hexStringToByteArray(buy?nativeKey:makerNative)),new Uint256(amount),new Uint256(nativeAtoms));
        fees=new StaticStruct(new Uint128(PoolReview.Gas.uint(m,"verificationGas")),new Uint128(PoolReview.Gas.uint(m,"callGas")),
                new Uint128(PoolReview.Gas.uint(m,"preVerificationGas")),new Uint128(gas.cap),new Uint128(gas.tip));
    }
    static void require(boolean ok,String message)throws IOException {if(!ok)throw new IOException(message);}
    private static String data(String name,Type... args){
        return FunctionEncoder.encode(new Function(name,Arrays.asList(args),Collections.emptyList()));
    }
    private String op(String step){return "pool:"+digest+":"+step;}
    String saved(String step)throws Exception{return EthereumTransactions.shared().poolPaymentHash(31337,trader,op(step));}
    JSONObject block(String tag)throws Exception{
        return (JSONObject)rpc.call("eth_getBlockByNumber",new JSONArray().put(tag).put(false));
    }
    long time(JSONObject block)throws Exception{return EthRpc.transactionCount(block.get("timestamp")).longValueExact();}
    private boolean canonical(JSONObject block)throws Exception{
        return block.getString("hash").equalsIgnoreCase(block(block.getString("number")).getString("hash"));
    }
    boolean included(String tx,JSONObject head)throws Exception {
        if(tx==null)return false;
        Object response=rpc.call("eth_getTransactionReceipt",new JSONArray().put(tx));
        if(response==null || response==JSONObject.NULL)return false;
        JSONObject receipt=(JSONObject)response;
        if(!tx.equalsIgnoreCase(receipt.getString("transactionHash")) || !trader.equalsIgnoreCase(receipt.getString("from")) ||
                EthRpc.transactionCount(receipt.get("blockNumber")).compareTo(EthRpc.transactionCount(head.get("number")))>0 ||
                !receipt.getString("blockHash").equalsIgnoreCase(block(receipt.getString("blockNumber")).getString("hash")))return false;
        require(EthRpc.transactionCount(receipt.get("status")).equals(BigInteger.ONE),"The pool transaction reverted. Its fee was spent. "+tx);
        return true;
    }
    EthHtlc.Contract leg(JSONObject head)throws Exception {
        EthHtlc.Contract leg=EthHtlc.readContract(rpc,deployment.vault,rpc.url(),id,head.getString("number"));
        require(canonical(head),"Ethereum changed while verifying the pool lock.");
        if(leg!=null)require(leg.owner.equalsIgnoreCase(buy?trader:deployment.account) && leg.receiver.equalsIgnoreCase(buy?deployment.account:trader)
                && leg.tokenContract.equalsIgnoreCase(deployment.token) && leg.minimaPublicKey.equalsIgnoreCase(buy?nativeKey:makerNative)
                && leg.hashlock.equalsIgnoreCase(hash) && leg.amount.equals(amount) && leg.requestAmount.equals(nativeAtoms)
                && leg.timelock==expires && !leg.otc && !(leg.withdrawn && leg.refunded),"Ethereum lock differs from the signed pool trade.");
        return leg;
    }
    void requireCollectable()throws Exception{
        JSONObject head=block("finalized"),tip=block("latest");
        for(JSONObject b:new JSONObject[]{head,tip}){
            EthHtlc.Contract leg=leg(b);
            require(leg!=null && !leg.refunded && !leg.withdrawn && expires-time(b)>=SwapEngine.REVEAL_MIN_SECS,
                    "Waiting for a confirmed USDT lock with time to claim.");
        }
    }
    void requireFunds()throws Exception {
        Object available=rpc.call("eth_getBalance",new JSONArray().put(trader).put("pending"));
        require(available instanceof String && ((String)available).matches("0x(?:0|[1-9a-fA-F][0-9a-fA-F]{0,63})"),
                "Cannot verify the available ETH balance.");
        require(EthRpc.hexToBig((String)available).compareTo(gas.maximum)>=0,"Insufficient available ETH for the approved maximum.");
        if(buy)require(EthWallet.erc20BalanceRaw(rpc,deployment.token,trader).compareTo(amount)>=0,"Insufficient USDT for the quoted purchase.");
    }
    String budget()throws Exception{
        String slot=rpc.ethCall(deployment.account,data("budgetFor",new Address(trader),trade));
        require(slot.matches("0x0{24}[0-9a-fA-F]{40}") && !slot.matches("0x0{64}"),"Invalid recovery account.");
        return "0x"+slot.substring(26);
    }
    String fund()throws Exception{
        String[] steps=!buy?new String[]{"open"}:allowance.compareTo(amount)>=0?new String[]{"open","buyLock"}:allowance.signum()==0?
                new String[]{"open","approve","buyLock"}:new String[]{"open","reset","approve","buyLock"};
        JSONObject head=block("finalized");
        for(String step:steps)if(!included(saved(step),head)){pay(step);return step;}
        return null;
    }
    private String at(String target,String call,JSONObject header)throws Exception{
        return rpc.ethCallOn(rpc.url(),target,call,header.getString("number"));
    }
    void requireSellerCoverage()throws Exception{
        require(!buy,"Expected a native sale.");
        String budget=budget();
        for(JSONObject head:new JSONObject[]{block("finalized"),block("latest")}){
            require(time(head)<fundingDeadline && expires-time(head)>SwapEngine.REVEAL_MIN_SECS,"The native funding window has closed.");
            require(EthRpc.transactionCount(head.get("baseFeePerGas")).add(gas.tip).compareTo(gas.cap)<=0,"Gas exceeds the funded cap.");
            require("0x".equals(at(deployment.account,data("requireCoverage",new Address(trader),trade),head)),"Missing recovery gas funding.");
            String policy=at(budget,data("fees"),head);
            require(policy.matches("0x[0-9a-fA-F]{320}"),"Invalid recovery gas policy.");
            java.util.List<Type> fields=fees.getValue();
            for(int i=0;i<fields.size();i++)
                require(new BigInteger(policy.substring(2+64*i,66+64*i),16).equals(fields.get(i).getValue()),"Different funded recovery fee.");
            for(String call:new String[]{data("balanceOf",new Address(deployment.owner)),
                    data("allowance",new Address(deployment.owner),new Address(deployment.account))}){
                String word=at(deployment.token,call,head);
                require(word.matches("0x[0-9a-fA-F]{64}") && EthRpc.hexToBig(word).compareTo(amount)>=0,"Insufficient funded and approved maker USDT.");
            }
            require(canonical(head),"Ethereum changed during the sell funding check.");
        }
    }
    private static Bytes32 word(String value){return new Bytes32(Numeric.hexStringToByteArray(value));}
    private String authorizedLock(String forwarder,JSONObject witness,JSONObject tip)throws Exception{
        require(!buy && witness!=null && deployment.owner.equalsIgnoreCase(witness.getString("from"))
                && deployment.account.equalsIgnoreCase(witness.getString("to")) && PoolReview.Gas.uint(witness,"value").signum()==0,"Different maker authorization.");
        BigInteger deadline=PoolReview.Gas.uint(witness,"deadline"),forwardGas=PoolReview.Gas.uint(witness,"gas");
        require(deadline.longValueExact()>time(tip) && deadline.longValueExact()<expires && forwardGas.signum()>0
                && forwardGas.compareTo(BigInteger.valueOf(650000))<0,"Maker authorization exceeds the signed trade window or gas budget.");
        String expected=data("lock",word(makerNative),new Address(trader),word(hash),new Uint256(expires),new Uint256(amount),new Uint256(nativeAtoms));
        require(expected.equalsIgnoreCase(witness.getString("data")) && witness.getString("signature").matches("0x[0-9a-fA-F]{130}"),"Different maker lock calldata.");
        DynamicStruct message=new DynamicStruct(new Address(deployment.owner),new Address(deployment.account),new Uint256(0),new Uint256(forwardGas),
                new Uint48(deadline),new DynamicBytes(Numeric.hexStringToByteArray(expected)),new DynamicBytes(Numeric.hexStringToByteArray(witness.getString("signature"))));
        require(at(forwarder,data("verify",message),tip).matches("0x0{63}1") && canonical(tip),"Maker authorization failed verification.");
        return data("execute",message);
    }
    String pay(String step)throws Exception{return pay(step,null,null);}
    String pay(String step,JSONObject witness,String secret)throws Exception{
        EthTx.requireAuthorized(active);
        String original=saved(step);
        JSONObject tip=block("latest");
        if(original!=null && included(original,tip))return original;
        boolean funding=!(step.equals("release") || step.equals("terminal") || step.equals("sellLock"));
        require(!funding || time(tip)<fundingDeadline,"The quote expired before funding finished.");
        require(EthRpc.transactionCount(tip.get("baseFeePerGas")).add(gas.tip).compareTo(gas.cap)<=0,"Ethereum gas exceeds your signed cap.");
        String to,call;BigInteger value=BigInteger.ZERO,units;
        switch(step){
            case "open":
                if(original==null)requireFunds();
                to=deployment.account;call=data("openGasBudget",trade,fees);value=gas.recovery;units=BigInteger.valueOf(525000);break;
            case "reset":case "approve":
                require(buy && allowance.compareTo(amount)<0 && (!step.equals("reset") || allowance.signum()>0),"Allowance payment outside fee plan.");
                to=deployment.token;call=EthHtlc.approveData(deployment.vault,step.equals("reset")?BigInteger.ZERO:amount);units=EthHtlc.GAS_APPROVE;break;
            case "buyLock":
                require(buy,"Unexpected buy lock.");
                to=deployment.vault;call=EthHtlc.lockData(nativeKey,deployment.account,hash,BigInteger.valueOf(expires),deployment.token,amount,nativeAtoms,false);units=EthHtlc.GAS_LOCK;break;
            case "sellLock":
                to=org.web3j.crypto.ContractUtils.generateContractAddress(deployment.account,BigInteger.ONE);
                call=authorizedLock(to,witness,tip);units=BigInteger.valueOf(650000);break;
            case "terminal":{
                if(!buy){
                    require(secret!=null && MinimaHtlc.verifyPreimage(secret,hash),"Different sale secret.");
                    requireCollectable();
                    to=deployment.vault;call=data("withdraw",word(id),word(secret));units=EthHtlc.GAS_WITHDRAW;break;
                }
                JSONObject head=block("finalized");EthHtlc.Contract leg=leg(head);
                require(leg!=null && !leg.withdrawn && !leg.refunded && time(head)>=expires,"The USDT refund is not yet available.");
                to=deployment.vault;call=EthHtlc.refundData(id);units=EthHtlc.GAS_REFUND;break;
            }
            case "release":
                to=budget();call=data("releaseUnused");units=BigInteger.valueOf(150000);break;
            default:throw new IOException("Unknown pool payment.");
        }
        if(original!=null){
            Object known=rpc.call("eth_getTransactionByHash",new JSONArray().put(original));
            if(known instanceof JSONObject && original.equalsIgnoreCase(((JSONObject)known).optString("hash")))return original;
        }
        JSONObject tx=new JSONObject().put("from",trader).put("to",to).put("data",call).put("value",Numeric.encodeQuantity(value))
                .put("maxFeePerGas",Numeric.encodeQuantity(gas.cap)).put("maxPriorityFeePerGas",Numeric.encodeQuantity(gas.tip));
        require(EthRpc.transactionCount(rpc.call("eth_estimateGas",new JSONArray().put(tx))).compareTo(units)<=0,"Payment exceeds the approved gas limit.");
        return EthTx.sendCapped(rpc,signer,31337,to,call,value,units,gas.cap,gas.tip,op(step),active);
    }
}
