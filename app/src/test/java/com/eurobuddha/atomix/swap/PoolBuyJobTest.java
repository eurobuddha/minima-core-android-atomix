package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;
import com.eurobuddha.comms.NodeApi;
import com.eurobuddha.minimaapi.ethereum.EthereumTransactions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.stubbing.Answer;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.web3j.crypto.Credentials;
import static org.mockito.Mockito.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=33,manifest=Config.NONE)
public class PoolBuyJobTest {
    /** The transport substitutes only the handset IPC for the same stock node in a disposable, disconnected container. */
    static NodeApi stockNode(String container)throws Exception{
        assertTrue(container.matches("pandapools-online-[0-9a-f-]{36}"));
        NodeApi node=mock(NodeApi.class);
        Answer<Void> rpc=call->{
            String command=call.getArgument(0);
            int last=call.getArguments().length-1;
            NodeApi.Cb cb=call.getArgument(last);
            if(last==2 && !((BooleanSupplier)call.getArgument(1)).getAsBoolean()){
                cb.onError("Trading session changed");return null;
            }
            String url="http://127.0.0.1:41115/"+URLEncoder.encode(command,StandardCharsets.UTF_8).replace("+","%20");
            Process child=new ProcessBuilder("docker","exec",container,"wget","-q","-T","90","-O","-",url).start();
            String reply=new String(child.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
            if(child.waitFor()!=0)cb.onError("Private node transport failed for "+command.split(" ")[0]);
            else cb.onResult(new JSONObject(reply));
            return null;
        };
        doAnswer(rpc).when(node).cmd(anyString(),any(NodeApi.Cb.class));
        doAnswer(rpc).when(node).cmd(anyString(),any(BooleanSupplier.class),any(NodeApi.Cb.class));
        return node;
    }
    static void report(Path directory,String name,JSONObject row)throws Exception{
        Path temp=directory.resolve(name+".tmp");
        Files.write(temp,row.toString().getBytes(StandardCharsets.UTF_8));Files.move(temp,directory.resolve(name),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }
    @Test public void walletResumesASignedTradeAcrossBothPrivateChains()throws Exception{
        String source=System.getenv("PANDAPOOLS_ANDROID_SWAP");
        Assume.assumeTrue("Start the two-chain Android runner",source!=null);
        Path file=Path.of(source), dir=file.getParent();
        JSONObject input=new JSONObject(new String(Files.readAllBytes(file),StandardCharsets.UTF_8)),firm=input.getJSONObject("firm");
        PoolTestNetwork profile=new PoolTestNetwork(input.getJSONObject("profile"));
        NodeApi node=stockNode(input.getString("container"));MinimaHtlc minima=new MinimaHtlc(node);
        JSONObject nativeId=input.getJSONObject("nativeId"),request=firm.getJSONObject("request");
        minima.setup(nativeId.getString("miniaddress"),nativeId.getString("publickey"),new MinimaHtlc.SetupCb(){
            public void ok(String address,String pubkey){}
            public void err(String e){throw new AssertionError(e);}
        });
        assertTrue(minima.ready());
        Credentials owner=Credentials.create(input.getString("disposableSigner"));
        String id=firm.getString("from"),digest=firm.getString("digest"),prefix=PoolQuoteMail.key(id,owner.getAddress());
        JSONObject terms=request.getJSONObject("terms");
        JSONObject signedByAndroid=PoolAgreement.sign(terms,owner,request.getString("pay"),request.getString("minimum"),PoolQuoteMail.time(profile.rpc));
        assertEquals(request.getString("signature").toLowerCase(java.util.Locale.ROOT),signedByAndroid.getString("signature").toLowerCase(java.util.Locale.ROOT));
        firm.put("request",signedByAndroid);
        String hash=terms.getJSONObject("message").getString("hashlock");
        EthereumTransactions.initialize(RuntimeEnvironment.getApplication());
        SharedPreferences prefs=RuntimeEnvironment.getApplication().getSharedPreferences("private-pool",0);
        assertTrue(prefs.edit().putString(prefix+"_firm_"+digest,firm.toString()).putString(prefix+"_secret_"+hash,input.getString("secret")).commit());
        PoolBuyNative isolated=new PoolBuyNative(node,minima,()->true);
        assertEquals(profile.pins.getString("nativeGenesis"),isolated.genesis());
        JSONObject vault=(JSONObject)isolated.read("vault action:seed");
        String seed=vault.optString("seed",vault.optString("phrase",""));
        byte[] material=seed.startsWith("0x")?org.web3j.utils.Numeric.hexStringToByteArray(seed):seed.getBytes(StandardCharsets.UTF_8);
        com.goterl.lazysodium.LazySodium sodium=new com.goterl.lazysodium.LazySodiumJava(new com.goterl.lazysodium.SodiumJava());
        com.eurobuddha.comms.CryptoProvider channel=new com.eurobuddha.comms.LocalEcCryptoProvider(sodium,
                com.eurobuddha.comms.CommsIdentity.fromSeed(sodium,material,"minimaswap"));
        assertEquals(id.toLowerCase(java.util.Locale.ROOT),channel.identity().toLowerCase(java.util.Locale.ROOT));
        PoolBuyJob buy=new PoolBuyJob(prefs,profile,node,minima,owner,id,channel,()->true);
        assertThrows(Exception.class,()->buy.tick(digest));
        JSONObject row=buy.confirm(digest);
        assertFalse(row.getBoolean("finished"));
        assertEquals(row.toString(),buy.confirm(digest).toString());
        long end=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(input.optBoolean("sellerOffline")?70:8);
        while(!row.getBoolean("finished")){
            assertTrue("Timed out at "+row.optString("status"),System.nanoTime()<end);
            if(input.optBoolean("sellerOffline") && row.has("sellLockTx") && !Files.exists(dir.resolve("android-resume"))){
                Thread.sleep(900);continue;
            }
            PoolBuyJob restarted=new PoolBuyJob(prefs,profile,node,minima,owner,id,channel,()->true);
            row=restarted.tick(digest);
            report(dir,"android-row.json",row);
            if(!row.getBoolean("finished"))Thread.sleep(900);
        }
        assertEquals(input.getString("expected"),row.getString("status"));
        assertEquals(row.toString(),new PoolBuyJob(prefs,profile,node,minima,owner,id,()->true).tick(digest).toString());
        JSONObject result=new JSONObject().put("job",row),payments=new JSONObject();
        for(String step:new String[]{"open","reset","approve","buyLock","sellLock","terminal","release"}){
            String tx=EthereumTransactions.shared().poolPaymentHash(31337,owner.getAddress(),"pool:"+digest+":"+step);
            if(tx!=null)payments.put(step,tx);
        }
        result.put("payments",payments);report(dir,"android-result.json",result);
    }
}
