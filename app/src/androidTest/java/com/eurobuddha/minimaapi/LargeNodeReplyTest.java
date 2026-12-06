package com.eurobuddha.minimaapi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import androidx.core.content.ContextCompat;
import androidx.test.platform.app.InstrumentationRegistry;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class LargeNodeReplyTest {
    @Test public void receivesLargeFileBackedResponseWithOrdinaryPairing() throws Exception {
        android.app.Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        assertEquals("true", InstrumentationRegistry.getArguments().getString("pandamoniumDisposable"));
        assertEquals("ranchu", Build.HARDWARE);
        assertEquals("com.eurobuddha.atomix.stock", context.getPackageName());
        assertTrue("Use the normal pinned Minima node certificate",
                MinimaAPIMessages.trusted(context, MinimaAPIMessages.MINIMA_BASE_CLASS));
        boolean enabled = "true".equals(InstrumentationRegistry.getArguments().getString("enabled"));
        AtomicLong seenFileLength = new AtomicLong();
        AtomicReference<String> authority = new AtomicReference<>();
        CountDownLatch fileSeen = new CountDownLatch(1);
        BroadcastReceiver files = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                String raw = intent.getStringExtra(MinimaAPIMessages.MINIMA_API_RESPONSE_URI);
                if (raw == null) return;
                authority.set(android.net.Uri.parse(raw).getAuthority());
                seenFileLength.set(intent.getLongExtra(MinimaAPIMessages.MINIMA_API_RESPONSE_LEN, 0));
                fileSeen.countDown();
            }
        };
        ContextCompat.registerReceiver(context, files, new IntentFilter(MinimaAPIMessages.MINIMA_API_RESPONSE),
                ContextCompat.RECEIVER_EXPORTED);
        AtomicReference<MinimaAPI> sdk = new AtomicReference<>();
        AtomicReference<JSONObject> registration = new AtomicReference<>();
        CountDownLatch registered = new CountDownLatch(1);
        try {
            instrumentation.runOnMainSync(() -> sdk.set(new MinimaAPI(context, result -> {
                registration.set(result);
                registered.countDown();
            })));
            assertTrue("Minima pairing replied", registered.await(15, TimeUnit.SECONDS));
            JSONObject paired = registration.get();
            assertTrue("The reply is from a running Minima", paired.optBoolean("status"));
            assertEquals(enabled, paired.optBoolean("enabled"));
            assertFalse("No admin grant", paired.optBoolean("admin"));
            assertEquals(enabled ? 256000 : 0, sdk.get().maxCommandChars());

            // This action is read-only. It echoes the payload in JSON, giving the same file-response
            // transport as the private wallet's signed transaction import and submission.
            byte[] payload = new byte[38500];
            Arrays.fill(payload, (byte) 0xA7);
            String input = hex(payload);
            String command = "hash type:sha2 data:" + input;
            AtomicReference<JSONObject> reply = new AtomicReference<>();
            CountDownLatch answered = new CountDownLatch(1);
            sdk.get().Command(command, result -> {
                reply.set(result);
                answered.countDown();
            });
            assertTrue("The SDK delivered the response", answered.await(30, TimeUnit.SECONDS));
            JSONObject result = reply.get();
            if (enabled) {
                assertTrue("The live node ran the read-only command", result.optBoolean("status"));
                JSONObject response = result.getJSONObject("response");
                assertTrue("The echoed input is complete", input.equals(response.getString("input")));
                assertTrue("The node hashed the same bytes", hex(MessageDigest.getInstance("SHA-256")
                        .digest(payload)).equalsIgnoreCase(response.getString("hash")));
                assertTrue("The large response used FileProvider", fileSeen.await(2, TimeUnit.SECONDS));
                assertEquals(MinimaAPIMessages.MINIMA_BASE_CLASS + ".ipcresponses", authority.get());
                assertTrue(seenFileLength.get() > 100000);
                assertEquals(seenFileLength.get(), result.toString().length());
            } else {
                assertFalse("Disabled companion is refused", result.optBoolean("status", true));
                assertFalse(result.optBoolean("enabled", true));
                assertEquals(1, fileSeen.getCount());
            }
            android.os.Bundle metrics = new android.os.Bundle();
            metrics.putString("stream", "PANDA_IPC enabled=" + enabled + " admin=false commandChars=" + command.length()
                    + " responseChars=" + seenFileLength.get() + " pairedLimit=" + sdk.get().maxCommandChars() + "\n");
            instrumentation.sendStatus(2, metrics);
        } finally {
            if (sdk.get() != null) instrumentation.runOnMainSync(() -> sdk.get().onDestroy());
            context.unregisterReceiver(files);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(2 + bytes.length * 2).append("0x");
        String alphabet = "0123456789ABCDEF";
        for (byte value : bytes) result.append(alphabet.charAt((value & 0xff) >>> 4)).append(alphabet.charAt(value & 15));
        return result.toString();
    }
}
