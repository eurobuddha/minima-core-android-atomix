package com.eurobuddha.atomix;

import com.eurobuddha.atomix.swap.MinimaHtlc;
import com.eurobuddha.atomix.swap.Order;

import org.junit.Test;

import static org.junit.Assert.*;

/** 0.2.51: every timer that re-publishes the maker's order honours the one signed promise, Order.KEEPALIVE_SECS. */
public class KeepAliveCadenceTest {
    private static final long PROMISE_MS = Order.KEEPALIVE_SECS * 1000L;
    private static final long PUBLISH_WRITE_TIMEOUT_MS = 180_000;   // NodeApi.WRITE_TIMEOUT_MS: build + PoW + post

    @Test public void theRepublishCadenceIs600sWhileThePublishedKaIs900() {
        assertEquals(900, Order.KEEPALIVE_SECS);
        assertEquals(300, Order.REPUBLISH_EARLY_SECS);
        assertEquals("re-publish every 600 s", 600_000L, MainActivity.REPUBLISH_INTERVAL_MS);
        assertEquals(PROMISE_MS - Order.REPUBLISH_EARLY_SECS * 1000L, MainActivity.REPUBLISH_INTERVAL_MS);
        // a healthy maker's newest coin is ~12 blocks old at most against the 24-block window it promised
        assertEquals(12, MainActivity.REPUBLISH_INTERVAL_MS / 1000 / MinimaHtlc.MINIMA_BLOCK_TIME);
        assertEquals(24, Order.liveWindowBlocks(Order.KEEPALIVE_SECS));
    }

    @Test public void theDozeHeartbeatFindsTheRepublishDueEveryTime() {
        // under Doze the 15-min heartbeat alone runs the publish; the stamp is taken when the publish CONFIRMS, so the
        // next heartbeat must find it due even when that took the whole write timeout — else every other heartbeat
        // publishes (30 min) and the maker falls out of every taker's 24-block window.
        assertEquals(PROMISE_MS, HeartbeatReceiver.INTERVAL_MS);
        assertTrue(HeartbeatReceiver.INTERVAL_MS - PUBLISH_WRITE_TIMEOUT_MS >= MainActivity.REPUBLISH_INTERVAL_MS);
    }

    @Test public void theTakerWindowCoversThePromisePlusGrace() {
        long windowSecs = (long) Order.liveWindowBlocks(Order.KEEPALIVE_SECS) * MinimaHtlc.MINIMA_BLOCK_TIME;
        assertTrue(windowSecs >= Order.KEEPALIVE_SECS + (long) Order.FRESH_GRACE_BLOCKS * MinimaHtlc.MINIMA_BLOCK_TIME);
    }

    /** 0.2.54: the publish message names the cadence the order really re-publishes at (10 min), not the 15-min promise. */
    @Test public void thePublishMessageNamesTheRealCadence() {
        assertEquals("✓ Order published — auto-refreshes every 10 min", MainActivity.publishedNote());
    }

    @Test public void theOtcBoardKeepsItsThirtyMinuteCadence() {
        assertEquals(30 * 60_000L, MainActivity.OTC_REPUBLISH_INTERVAL_MS);
    }
}
