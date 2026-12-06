package com.eurobuddha.atomix.swap;

import android.content.Context;
import com.eurobuddha.atomix.eth.EthRpc;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Only the stock-test package may read this app-private operator configuration. */
public final class PoolTestNetwork {
    private static final int MAX_NATIVE_PROFILE = 131072;
    public final EthRpc rpc;
    public final JSONObject pins;
    PoolTestNetwork(JSONObject pins)throws Exception{
        if(!"31337".equals(pins.getString("chainId")))throw new IOException("Expected isolated Ethereum chain 31337.");
        this.pins=pins;rpc=EthRpc.privatePool(pins.getString("rpc"));
    }
    public static boolean supported(Context context){return "com.eurobuddha.atomix.stock".equals(context.getPackageName());}
    /** Return the native deployment when this document describes the shared-reserve market. */
    public static SharedPoolTrade.Deployment importProfile(Context context, android.net.Uri document)throws Exception{
        if(!supported(context))throw new IOException("Private pool profiles require the stock-test app.");
        if(document==null || !"content".equals(document.getScheme()))throw new IOException("Select a profile in Files.");
        JSONObject pins;
        try(InputStream input=context.getContentResolver().openInputStream(document)){
            pins=readPins(input, MAX_NATIVE_PROFILE);
        }
        if (pins.has("marketToken")) {
            SharedPoolTrade.Deployment nativePool = new SharedPoolTrade.Deployment(pins);
            synchronized (SharedPoolJournal.class) {
                if (!SharedPoolJournal.unfinished(context.getSharedPreferences("atomix", Context.MODE_PRIVATE)).isEmpty())
                    throw new IOException("Check the current PandaPools swap before changing its market.");
                write(new File(context.getFilesDir(), "pandapools-native-profile.json"), nativePool.pins());
            }
            return nativePool;
        }
        PoolTestNetwork incoming = new PoolTestNetwork(pins);
        JSONObject publicPins=new JSONObject().put("chainId","31337").put("rpc",incoming.rpc.url());
        for(String key:new String[]{"nativeGenesis","ethGenesis","tokenHash","vaultHash","entryPointHash","token","vault","entryPoint"}){
            String value=incoming.pins.getString(key);
            int size=key.endsWith("Genesis") || key.endsWith("Hash")?64:40;
            if(!value.matches("0x[0-9a-fA-F]{"+size+"}") || value.matches("0x0+"))throw new IOException("Invalid "+key+" in private profile.");
            publicPins.put(key,value);
        }
        synchronized(PoolBuyJob.class){
            File file=new File(context.getFilesDir(),"pandapools-test-profile.json");
            if(load(context)!=null && !PoolBuyJob.unfinished(context.getSharedPreferences("atomix",Context.MODE_PRIVATE)).isEmpty())
                throw new IOException("Finish the current pool swap before changing its network.");
            write(file, publicPins);
        }
        return null;
    }

    private static void write(File file, JSONObject pins) throws Exception {
        android.util.AtomicFile target = new android.util.AtomicFile(file);
        java.io.FileOutputStream stream = target.startWrite();
        try {
            stream.write(pins.toString().getBytes(StandardCharsets.UTF_8));
            target.finishWrite(stream);
        } catch (Exception failed) {
            target.failWrite(stream);
            throw failed;
        }
    }

    private static JSONObject readPins(InputStream input, int limit) throws Exception {
        if(input==null)throw new IOException("Could not open the private pool profile.");
        byte[] buffer=new byte[1024];
        java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
        for(int n;(n=input.read(buffer))!=-1;){
            if(bytes.size()+n>limit)throw new IOException("The private pool profile is too large.");
            bytes.write(buffer,0,n);
        }
        return new JSONObject(bytes.toString("UTF-8"));
    }
    public static PoolTestNetwork load(Context context)throws Exception{
        if(!supported(context))return null;
        File file=new File(context.getFilesDir(),"pandapools-test-profile.json");
        synchronized(PoolBuyJob.class){
            try(InputStream input=new android.util.AtomicFile(file).openRead()){
                return new PoolTestNetwork(readPins(input, 8192));
            }catch(java.io.FileNotFoundException missing){
                if(file.exists())throw missing;
                return null;
            }
        }
    }
    public static SharedPoolTrade.Deployment loadNative(Context context) throws Exception {
        if (!supported(context)) return null;
        File file = new File(context.getFilesDir(), "pandapools-native-profile.json");
        synchronized (SharedPoolJournal.class) {
            try (InputStream input = new android.util.AtomicFile(file).openRead()) {
                return new SharedPoolTrade.Deployment(readPins(input, MAX_NATIVE_PROFILE));
            } catch (java.io.FileNotFoundException missing) {
                if (file.exists()) throw missing;
                return null;
            }
        }
    }

    public boolean matches(PoolReview.Snapshot snapshot){
        return snapshot.genesis.equalsIgnoreCase(pins.optString("nativeGenesis")) && snapshot.chain.equals(pins.optString("chainId"))
                && snapshot.token.equalsIgnoreCase(pins.optString("token")) && snapshot.vault.equalsIgnoreCase(pins.optString("vault"));
    }
}
