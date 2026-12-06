package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.eth.EthRpc;
import org.json.JSONArray;
import org.json.JSONObject;
import org.web3j.crypto.ContractUtils;
import org.web3j.crypto.Hash;
import java.io.IOException;
import java.math.BigInteger;
import java.util.Locale;

/** Mirrors the Desktop pool-deployment.cjs checks for the stock private test build. */
public final class PoolDeployment {
    private static final String CREATION_HASH="0xc8a95d7f074b7a92219db41638800ec8f736167b7537facd01109ec38b2bff3c";
    @FunctionalInterface public interface Reader {Object call(String method, JSONArray params)throws Exception;}
    public final String account,owner,token,vault,entryPoint,accountHash;
    private PoolDeployment(String account,String owner,String token,String vault,String entryPoint,String accountHash){
        this.account=account;this.owner=owner;this.token=token;this.vault=vault;this.entryPoint=entryPoint;this.accountHash=accountHash;
    }
    private static void check(boolean ok,String why)throws IOException{if(!ok)throw new IOException(why);}
    private static String hex(Object value,int size)throws IOException{
        check(value instanceof String && ((String)value).matches("0x[0-9a-fA-F]{"+size+"}"),"Invalid pool network evidence.");
        return ((String)value).toLowerCase(Locale.ROOT);
    }
    private static String address(Object value)throws IOException{
        String addr=hex(value,40);check(!addr.matches("0x0{40}"),"Missing pool address.");return addr;
    }
    private static String word(Object value)throws IOException{
        String slot=hex(value,64);check(slot.startsWith("0x000000000000000000000000"),"Invalid address word.");return address("0x"+slot.substring(26));
    }
    private static String bytes(Object value)throws IOException{
        check(value instanceof String && ((String)value).length()<=120002 && ((String)value).length()%2==0 && ((String)value).matches("0x[a-fA-F0-9]+"),"Invalid deployment code.");
        return (String)value;
    }
    private static Object read(Reader rpc,String method,Object... args)throws Exception{
        JSONArray params=new JSONArray();for(Object arg:args)params.put(arg);return rpc.call(method,params);
    }
    private static JSONObject block(Reader rpc,String tag)throws Exception{
        return (JSONObject)read(rpc,"eth_getBlockByNumber",tag,false);
    }
    private static String getter(Reader rpc,String account,String method,String tag)throws Exception{
        JSONObject call=new JSONObject().put("to",account).put("data",Hash.sha3String(method+"()").substring(0,10));
        return word(read(rpc,"eth_call",call,tag));
    }
    public static PoolDeployment verify(Reader rpc,JSONObject pins,String nativeGenesis,String claimed,String creationTx)throws Exception{
        String account=address(claimed),creation=hex(creationTx,64);
        BigInteger chain=EthRpc.transactionCount(read(rpc,"eth_chainId"));
        check(chain.equals(BigInteger.valueOf(31337)) && chain.toString().equals(pins.getString("chainId"))
                && hex(block(rpc,"0x0").get("hash"),64).equals(hex(pins.get("ethGenesis"),64))
                && hex(nativeGenesis,64).equals(hex(pins.get("nativeGenesis"),64)),"The private pool network changed.");
        JSONObject tx=(JSONObject)read(rpc,"eth_getTransactionByHash",creation);
        JSONObject receipt=(JSONObject)read(rpc,"eth_getTransactionReceipt",creation),head=block(rpc,"finalized");
        BigInteger height=EthRpc.transactionCount(head.get("number")),at=EthRpc.transactionCount(receipt.get("blockNumber"));
        String tag="0x"+height.toString(16),finalHash=hex(head.get("hash"),64),included=hex(receipt.get("blockHash"),64);
        check(creation.equals(hex(tx.get("hash"),64)) && creation.equals(hex(receipt.get("transactionHash"),64))
                && tx.get("to")==JSONObject.NULL && receipt.get("to")==JSONObject.NULL && account.equals(address(receipt.get("contractAddress")))
                && EthRpc.transactionCount(receipt.get("status")).equals(BigInteger.ONE) && at.compareTo(height)<=0
                && EthRpc.transactionCount(tx.get("value")).signum()==0 && chain.equals(EthRpc.transactionCount(tx.get("chainId")))
                && included.equals(hex(tx.get("blockHash"),64)) && at.equals(EthRpc.transactionCount(tx.get("blockNumber")))
                && included.equals(hex(block(rpc,"0x"+at.toString(16)).get("hash"),64))
                && account.equalsIgnoreCase(ContractUtils.generateContractAddress(address(tx.get("from")),EthRpc.transactionCount(tx.get("nonce")))),
                "Cannot verify the pool creation transaction.");
        String input=bytes(tx.get("input"));int offset=input.length()-256;
        check(offset>2 && Hash.sha3(input.substring(0,offset)).equals(CREATION_HASH),"Unrecognized pool settlement code.");
        String[] args=new String[4];for(int i=0;i<4;i++)args[i]=word("0x"+input.substring(offset+i*64,offset+(i+1)*64));
        String vault=args[0],token=args[1],owner=args[2],entry=args[3];
        check(vault.equals(address(pins.get("vault"))) && token.equals(address(pins.get("token"))) && entry.equals(address(pins.get("entryPoint"))),
                "Pool constructor differs from the wallet network profile.");
        for(String field:new String[]{"vault","token","entryPoint"}){
            String code=bytes(read(rpc,"eth_getCode",address(pins.get(field)),tag));
            check(Hash.sha3(code).equals(hex(pins.get(field+"Hash"),64)),"The wallet network contract code changed.");
        }
        String accountCode=bytes(read(rpc,"eth_getCode",account,tag)),recover=getter(rpc,account,"recoveryImplementation",tag);
        check(getter(rpc,account,"beneficiary",tag).equals(owner) && getter(rpc,account,"asset",tag).equals(token)
                && getter(rpc,account,"vault",tag).equals(vault)
                && getter(rpc,account,"trustedForwarder",tag).equalsIgnoreCase(ContractUtils.generateContractAddress(account,BigInteger.ONE))
                && recover.equalsIgnoreCase(ContractUtils.generateContractAddress(account,BigInteger.TWO))
                && getter(rpc,recover,"entryPoint",tag).equals(entry) && getter(rpc,recover,"maker",tag).equals(account)
                && finalHash.equals(hex(block(rpc,tag).get("hash"),64)),"Cannot verify the pool’s recovery contract.");
        return new PoolDeployment(account,owner,token,vault,entry,Hash.sha3(accountCode));
    }
}
