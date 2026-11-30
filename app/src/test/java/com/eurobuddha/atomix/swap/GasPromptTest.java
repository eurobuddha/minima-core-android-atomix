package com.eurobuddha.atomix.swap;
import org.junit.Test;
import static org.junit.Assert.*;

/** The "Add ETH for gas" prompt must name the wallet to fund IN FULL (RULE 1) — the shade is the only surface
 *  the user reads while a swap is blocked, and a truncated address cannot be pasted into a wallet. */
public class GasPromptTest {
    private static final String ADDR = "0xf95ddec507956bd35e991cffbb4d550940b4a561";

    @Test public void promptCarriesTheWholeAddress() {
        String m = SwapEngine.gasShortfallMessage("0.0000985", ADDR);
        assertTrue(m.contains(ADDR));
        assertTrue(m.contains("0.0000985"));
        assertFalse("never abbreviate an identifier", m.contains("…") || m.contains("..."));
    }

    @Test public void missingWalletPointsAtTheWalletTabNotNull() {
        for (String empty : new String[]{null, ""}) {
            String m = SwapEngine.gasShortfallMessage("0.0001", empty);
            assertFalse(m.contains("null"));
            assertTrue(m.contains("Wallet tab"));
        }
    }

    // ---- 0.2.46: the check BEFORE a swap is started (owner, 30 Nov 2026) ----
    @Test public void aBuyerNeedsApproveAndLockASellerOnlyTheWithdraw() {
        assertEquals(java.math.BigInteger.valueOf(455_000), SwapEngine.startGasLimit(true));
        assertEquals(java.math.BigInteger.valueOf(160_000), SwapEngine.startGasLimit(false));
    }

    @Test public void anEmptyWalletIsToldBeforeAnythingIsLockedWithTheWholeAddress() {
        java.math.BigInteger need = new java.math.BigInteger("200000000000000");            // 0.0002 ETH
        String m = SwapEngine.startGasShortfall(java.math.BigInteger.ZERO, need, ADDR);
        assertTrue(m.startsWith("Not started, nothing was locked."));
        assertTrue(m.contains("0.0002")); assertTrue(m.contains(ADDR));
        assertFalse(m.contains("…") || m.contains("..."));
        // exactly the shortfall, never rounded up or down
        assertTrue(SwapEngine.startGasShortfall(new java.math.BigInteger("150000000000000"), need, ADDR).contains("0.00005 more ETH"));
    }

    @Test public void enoughOrUnreadNeverBlocksAStart() {
        java.math.BigInteger need = new java.math.BigInteger("200000000000000");
        assertNull(SwapEngine.startGasShortfall(need, need, ADDR));
        assertNull(SwapEngine.startGasShortfall(need.add(java.math.BigInteger.ONE), need, ADDR));
        assertNull(SwapEngine.startGasShortfall(null, need, ADDR));
    }
}
