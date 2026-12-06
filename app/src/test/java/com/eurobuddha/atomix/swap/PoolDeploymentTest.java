package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.minimaapi.ethereum.EthereumTransactions;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.Assume;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=33,manifest=Config.NONE)
public class PoolDeploymentTest {
    @Test public void privateNetworkCannotFailOverToAnExternalEndpoint()throws Exception{
        for(String address:new String[]{"https://example.com/","http://localhost:3333/","http://127.0.0.1:3333/path","http://x@127.0.0.1:3333/"})
            assertThrows(IOException.class,()->EthRpc.privatePool(address));
        EthRpc local=EthRpc.privatePool("http://127.0.0.1:61616/");
        assertThrows(IllegalStateException.class,()->local.setUrl("https://example.com/"));
        assertThrows(IOException.class,()->local.callOn("https://example.com/","eth_chainId",null));
    }

    /** test/android-gas.cjs supplies a live private fixture and independently checks the Android transaction receipt. */
    @Test public void androidVerifiesTheDeploymentAndFundsItsPrivateRecoveryAccount()throws Exception{
        String source=System.getenv("PANDAPOOLS_ANDROID_PROBE");
        Assume.assumeTrue("Run test/android-gas.cjs to provide two isolated wallets",source!=null);
        Path path=Path.of(source);
        JSONObject inputs=new JSONObject(new String(Files.readAllBytes(path),StandardCharsets.UTF_8)), pins=inputs.getJSONObject("profile");
        EthRpc rpc=EthRpc.privatePool(pins.getString("rpc"));
        String genesis=pins.getString("nativeGenesis"),account=inputs.getString("account"),tx=inputs.getString("creationTx");
        PoolDeployment deployment=PoolDeployment.verify(rpc::call,pins,genesis,account,tx);
        assertEquals(inputs.getString("owner").toLowerCase(java.util.Locale.ROOT),deployment.owner);
        JSONObject changed=new JSONObject(pins.toString()).put("entryPointHash",Hash.sha3String("changed"));
        assertThrows(IOException.class,()->PoolDeployment.verify(rpc::call,changed,genesis,account,tx));
        assertThrows(IOException.class,()->PoolDeployment.verify(rpc::call,pins,genesis,pins.getString("vault"),tx));
        Credentials key=Credentials.create("01");
        EthereumTransactions.initialize(RuntimeEnvironment.getApplication());
        JSONObject signed=inputs.getJSONObject("signed");String nativeKey=inputs.getString("nativeKey");
        JSONObject tampered=new JSONObject(signed.toString());
        tampered.getJSONObject("request").getJSONObject("terms").getJSONObject("message").put("maximumWei","1");
        assertThrows(Exception.class,()->new PoolBuyPayments(rpc,pins,genesis,nativeKey,key,tampered,()->true));
        PoolBuyPayments buy=new PoolBuyPayments(rpc,pins,genesis,nativeKey,key,signed,()->true);
        assertEquals(inputs.getString("budget").toLowerCase(java.util.Locale.ROOT),buy.budget().toLowerCase(java.util.Locale.ROOT));
        assertEquals("open",buy.fund());
        PoolBuyPayments resumed=new PoolBuyPayments(rpc,pins,genesis,nativeKey,key,signed,()->true);
        assertEquals("approve",resumed.fund());assertEquals("buyLock",resumed.fund());assertNull(resumed.fund());
        resumed.requireCollectable();
        String submitted=resumed.saved("open");
        assertEquals(submitted,resumed.pay("open"));
        JSONObject funding=new JSONObject().put("approve",resumed.saved("approve")).put("buyLock",resumed.saved("buyLock"));
        Files.write(path.getParent().resolve("funding.json"),funding.toString().getBytes(StandardCharsets.UTF_8));
        Files.write(path.getParent().resolve("submitted"),submitted.getBytes(StandardCharsets.UTF_8));
        long end=System.nanoTime()+60_000_000_000L;
        while(PoolQuoteMail.time(rpc)<=inputs.getLong("expiry")){
            assertTrue("Private clock did not reach the funded deadline",System.nanoTime()<end);Thread.sleep(100);
        }
        assertThrows(IOException.class,resumed::requireCollectable);
        String refund=resumed.pay("terminal");assertEquals(refund,resumed.pay("terminal"));
        Files.write(path.getParent().resolve("refund"),refund.getBytes(StandardCharsets.UTF_8));
        String release=resumed.pay("release");assertEquals(release,resumed.pay("release"));
        Files.write(path.getParent().resolve("released"),release.getBytes(StandardCharsets.UTF_8));
    }
}
