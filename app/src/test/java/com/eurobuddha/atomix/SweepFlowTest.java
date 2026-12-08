package com.eurobuddha.atomix;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.app.Dialog;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.eurobuddha.atomix.swap.MinimaHtlc;
import com.eurobuddha.atomix.swap.Order;
import com.eurobuddha.atomix.swap.SwapEngine;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 0.2.73, the host side of a sweep (MainActivity): forced changes (b) a buy sweep stands the coin keeper down too,
 *  (d) a buy sweep approves its USDT once, for every part, before any notice or lock, and (g) the review dialog
 *  describes the parallel policy. Real MainActivity, mocked engine; no node, no chain. */
@RunWith(RobolectricTestRunner.class) @Config(sdk = 33)
public class SweepFlowTest {
    MainActivity activity; SwapEngine engine; TradingContext saved;

    Field field(String name) throws Exception { Field f = MainActivity.class.getDeclaredField(name); f.setAccessible(true); return f; }
    void idle() { Shadows.shadowOf(Looper.getMainLooper()).idle(); }

    @Before public void setup() throws Exception {
        saved = TradingContext.active();
        TradingContext.setActive(TradingContext.MXUSDT, null);
        activity = Robolectric.buildActivity(MainActivity.class).get(); activity.setTheme(R.style.Theme_Utxo);
        engine = mock(SwapEngine.class); field("engine").set(activity, engine);
        field("prefs").set(activity, activity.getSharedPreferences("sweep-flow-fixture", 0));
        field("scroller").set(activity, new android.widget.ScrollView(activity));
        MainActivity.SWEEP_ACTIVE = false;
    }

    @After public void cleanup() {
        Dialog d = ShadowDialog.getLatestDialog(); if (d != null) d.dismiss(); idle();
        MainActivity.SWEEP_ACTIVE = false;
        SwapEngine.endConsolidate();
        TradingContext.setActive(saved, null);
    }

    /** A plan of {@code usdt.length} parts, best price first. */
    Object plan(boolean sell, String... usdt) throws Exception {
        Class<?> planC = Class.forName("com.eurobuddha.atomix.MainActivity$SweepPlan");
        Class<?> legC = Class.forName("com.eurobuddha.atomix.MainActivity$SweepLeg");
        Constructor<?> pc = planC.getDeclaredConstructor(boolean.class); pc.setAccessible(true);
        Constructor<?> lc = legC.getDeclaredConstructor(Order.class, double.class, String.class, String.class); lc.setAccessible(true);
        Object p = pc.newInstance(sell);
        Field legs = planC.getDeclaredField("legs"); legs.setAccessible(true);
        for (String u : usdt) {
            Order m = new Order(); m.minimaPublicKey = "0x5678"; m.ethAddress = "0x" + "12".repeat(20);
            ((List<Object>) legs.get(p)).add(lc.newInstance(m, 1.0, u, u));
        }
        return p;
    }

    void call(String method, Object plan) throws Exception {
        Method m = MainActivity.class.getDeclaredMethod(method, Class.forName("com.eurobuddha.atomix.MainActivity$SweepPlan"));
        m.setAccessible(true); m.invoke(activity, plan); idle();
    }

    @Test public void aBuySweepStandsTheCoinKeeperDown() throws Exception {
        call("startSweep", plan(false, "5", "7.5"));
        assertTrue("(b) a BUY sweep sets SWEEP_ACTIVE too: the coin keeper and beginConsolidate stand down", MainActivity.SWEEP_ACTIVE);
        assertFalse(SwapEngine.beginConsolidate());
        verify(engine).sweepGas(eq(2), eq(true), any());
    }

    @SuppressWarnings("unchecked")
    @Test public void aBuySweepApprovesOnceForEveryPartBeforeAnyNotice() throws Exception {
        call("startSweep", plan(false, "5", "7.5"));
        ArgumentCaptor<BiConsumer<Integer, String>> gas = ArgumentCaptor.forClass(BiConsumer.class);
        verify(engine).sweepGas(eq(2), eq(true), gas.capture());
        gas.getValue().accept(2, null); idle();
        ArgumentCaptor<Consumer<String>> approved = ArgumentCaptor.forClass(Consumer.class);
        verify(engine).sweepAllowance(eq("USDT"), eq("12.5"), approved.capture());
        verify(engine, never()).noticeCoins(anyInt(), any(), any());
        verify(engine, never()).startErc20ToMinima(any(), anyString(), anyString(), anyString(), any(SwapEngine.TakeNotice.class), any());
        approved.getValue().accept(null); idle();
        verify(engine).noticeCoins(eq(2), any(), any());
        verify(engine, times(1)).sweepAllowance(anyString(), anyString(), any());
    }

    @SuppressWarnings("unchecked")
    @Test public void anApprovalThatFailsSendsNoPart() throws Exception {
        call("startSweep", plan(false, "5", "7.5"));
        ArgumentCaptor<BiConsumer<Integer, String>> gas = ArgumentCaptor.forClass(BiConsumer.class);
        verify(engine).sweepGas(eq(2), eq(true), gas.capture());
        gas.getValue().accept(2, null); idle();
        ArgumentCaptor<Consumer<String>> approved = ArgumentCaptor.forClass(Consumer.class);
        verify(engine).sweepAllowance(anyString(), anyString(), approved.capture());
        approved.getValue().accept("not sent, nothing was locked: the USDT approval did not complete (timeout)"); idle();
        verify(engine, never()).noticeCoins(anyInt(), any(), any());
        assertFalse("the sweep ended", MainActivity.SWEEP_ACTIVE);
        assertTrue(String.valueOf(field("orderStatus").get(activity)).contains("the USDT approval did not complete (timeout)"));
    }

    static String text(View v) {
        StringBuilder out = new StringBuilder();
        if (v instanceof TextView) out.append(((TextView) v).getText()).append('\n');
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) out.append(text(((ViewGroup) v).getChildAt(i)));
        return out.toString();
    }

    @Test public void theReviewDialogDescribesTheParallelPolicy() throws Exception {
        for (boolean sell : new boolean[]{true, false}) {
            call("reviewSweep", plan(sell, "5", "7.5"));
            String shown = text(ShadowDialog.getLatestDialog().getWindow().getDecorView());
            assertFalse(shown, shown.contains("one at a time"));
            assertFalse(shown, shown.contains("we stop"));
            assertTrue(shown, shown.contains("Every part is its own swap, best price first."));
            assertTrue(shown, shown.contains("none waits for another to settle"));
            assertTrue(shown, shown.contains(sell ? "Each part locks as soon as the one before it has posted its lock"
                    : "Each part tells its maker first and locks its USDT only once that notice is accepted"));
            ShadowDialog.getLatestDialog().dismiss(); idle();
            field("modalOpen").set(activity, false);
        }
    }

    // ------------------------------------------------------------------ fifth review (critical): settlement never waits

    static final long FORTY_MINUTES_S = 40 * 60, TICK_S = 90;

    /** Fifth review (critical, MainActivity :2115, SwapService :320): a sell sweep stood every settlement poll down until
     *  it ended, up to about 40 minutes for six parts (their funding wait plus the split's mining), longer than a whole
     *  30-minute counter-leg, so a maker could refund its USDT and then claim the user's MINIMA with a public secret.
     *  Here a six-part sell sweep sits in its funding wait for 40 simulated minutes, reporting "waiting" every five (which
     *  re-arms its watchdog, as in the reviewer's trace). The 90 s tick still runs settlement (poll: claims, reveals,
     *  withdraws, refunds) on every tick, on schedule. */
    @SuppressWarnings("unchecked")
    @Test public void aSellSweepInItsFundingWaitNeverDelaysAClaim() throws Exception {
        field("node").set(activity, mock(com.eurobuddha.comms.NodeApi.class));
        doAnswer(i -> { ((BiConsumer<Integer, String>) i.getArgument(2)).accept(6, null); return null; })
                .when(engine).sweepGas(anyInt(), anyBoolean(), any());
        ArgumentCaptor<SwapEngine.SellSweepHost> host = ArgumentCaptor.forClass(SwapEngine.SellSweepHost.class);
        call("startSweep", plan(true, "5", "5", "5", "5", "5", "5"));
        verify(engine).sellSweep(anyList(), host.capture());
        final List<Long> polls = new java.util.ArrayList<>();
        doAnswer(i -> { polls.add(android.os.SystemClock.uptimeMillis()); return null; }).when(engine).poll();
        final long t0 = android.os.SystemClock.uptimeMillis();
        ((Runnable) field("watchTick").get(activity)).run();   // the 90 s tick, as onResume starts it
        List<String> waiting = new java.util.ArrayList<>();
        for (int k = 1; k <= 6; k++) waiting.add("Part " + k + " of 6 (5 MxUSD): waiting for change to become spendable");
        for (long s = 0; s < FORTY_MINUTES_S; s += 30) {
            if (s % 300 == 0) host.getValue().report(waiting, false);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(30));
        }
        assertTrue("the sweep is still in its funding wait after 40 minutes", MainActivity.SWEEP_ACTIVE);
        assertEquals("settlement polled on every tick", 1 + FORTY_MINUTES_S / TICK_S, polls.size());
        assertEquals("the first poll is the tick's own", t0, (long) polls.get(0));
        for (int k = 1; k < polls.size(); k++)
            assertTrue("no tick skipped: " + polls, polls.get(k) - polls.get(k - 1) <= TICK_S * 1000);
    }

    /** ...and the background service (the app in the background) polls settlement on every pass of a sweep too. Only the
     *  coin keeper (and the republishes) wait for the sweep to end. */
    @Test public void theBackgroundServicePollsSettlementThroughASweep() throws Exception {
        SwapService svc = Robolectric.buildService(SwapService.class).get();
        SwapEngine svcEngine = mock(SwapEngine.class);
        MinimaHtlc minima = mock(MinimaHtlc.class); when(minima.ready()).thenReturn(true);
        android.content.SharedPreferences prefs = svc.getSharedPreferences("sweep-flow-service", 0);
        prefs.edit().putBoolean("auto_publish", true).commit();
        for (Object[] f : new Object[][]{{"node", mock(com.eurobuddha.comms.NodeApi.class)}, {"minima", minima},
                {"engine", svcEngine}, {"prefs", prefs}, {"paired", true}}) {
            Field x = SwapService.class.getDeclaredField((String) f[0]); x.setAccessible(true); x.set(svc, f[1]);
        }
        Field last = SwapService.class.getDeclaredField("lastTickPassMs"); last.setAccessible(true);
        Method tick = SwapService.class.getDeclaredMethod("tickPass"); tick.setAccessible(true);
        MainActivity.FOREGROUND = false;
        MainActivity.SWEEP_ACTIVE = true;
        long passes = FORTY_MINUTES_S / 30;   // the service's own 30 s pass guard
        for (long k = 0; k < passes; k++) { last.set(svc, 0L); tick.invoke(svc); }
        verify(svcEngine, times((int) passes)).poll();
        verify(svcEngine, never()).maintainLadderCoins(anyBoolean());
        MainActivity.SWEEP_ACTIVE = false;
        last.set(svc, 0L); tick.invoke(svc);
        verify(svcEngine).maintainLadderCoins(true);
    }
}
