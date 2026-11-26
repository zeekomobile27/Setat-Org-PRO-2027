package com.zeekoltd.setat.pro;

/** Small one-shot gate shared by age-deferred download and purchase continuations. */
final class AgeDeferredActionGate {
    private boolean cancelled;
    private boolean claimed;

    static boolean canWaitForDownload(AgeProtectionManager.State state) {
        return state == AgeProtectionManager.State.CHECKING
                || state == AgeProtectionManager.State.UNKNOWN
                || state == AgeProtectionManager.State.VERIFICATION_REQUIRED
                || state == AgeProtectionManager.State.STORE_UNAVAILABLE
                || state == AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED;
    }

    static boolean canWaitForPurchase(AgeProtectionManager.State state) {
        return state == AgeProtectionManager.State.CHECKING
                || state == AgeProtectionManager.State.UNKNOWN
                || state == AgeProtectionManager.State.VERIFICATION_REQUIRED
                || state == AgeProtectionManager.State.STORE_UNAVAILABLE
                || state == AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED;
    }

    synchronized boolean tryClaim(boolean ageEligible, boolean ownerValid, boolean ownerResumed) {
        if (cancelled || claimed || !ageEligible || !ownerValid || !ownerResumed) return false;
        claimed = true;
        return true;
    }

    synchronized void cancel() {
        cancelled = true;
    }

    synchronized boolean isClaimed() { return claimed; }
    synchronized boolean isCancelled() { return cancelled; }
}
