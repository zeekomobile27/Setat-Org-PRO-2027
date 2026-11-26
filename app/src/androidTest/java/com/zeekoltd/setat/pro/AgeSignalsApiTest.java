package com.zeekoltd.setat.pro;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.google.android.play.agesignals.AgeSignalsAccessRequest;
import com.google.android.play.agesignals.AgeSignalsAccessResult;
import com.google.android.play.agesignals.AgeSignalsException;
import com.google.android.play.agesignals.AgeSignalsRequest;
import com.google.android.play.agesignals.AgeSignalsResult;
import com.google.android.play.agesignals.ApplicableAgeFeaturesRequest;
import com.google.android.play.agesignals.ApplicableAgeFeaturesResult;
import com.google.android.play.agesignals.model.AgeRangeSource;
import com.google.android.play.agesignals.model.AgeSignalsErrorCode;
import com.google.android.play.agesignals.model.AgeSignalsStatus;
import com.google.android.play.agesignals.model.ApplicableAgeFeature;
import com.google.android.play.agesignals.model.ApplicableAgeFeaturesResult;
import com.google.android.play.agesignals.model.SignificantChangeStatus;
import com.google.android.play.agesignals.testing.FakeAgeSignalsManager;
import com.google.android.gms.tasks.Tasks;

import org.junit.Test;
import org.junit.runner.RunWith;

import android.content.Context;
import android.app.Dialog;
import android.app.Activity;
import android.os.SystemClock;

import java.util.Collections;
import java.util.Date;
import java.util.concurrent.ExecutionException;

@RunWith(AndroidJUnit4.class)
public class AgeSignalsApiTest {

    @Test public void emptyApplicableFeaturesAreNotAnAdultSignal() throws Exception {
        FakeAgeSignalsManager fake = new FakeAgeSignalsManager();
        fake.setNextApplicableAgeFeaturesResult(ApplicableAgeFeaturesResult.builder()
                .setFeatures(Collections.emptySet()).build());
        assertTrue(Tasks.await(fake.getApplicableAgeFeatures(
                ApplicableAgeFeaturesRequest.builder().build())).features().isEmpty());
        assertEquals(AgeProtectionManager.State.UNKNOWN, AgeProtectionManager.classify(null, null));
    }

    @Test public void mandatorySharingFeatureIsReported() throws Exception {
        FakeAgeSignalsManager fake = new FakeAgeSignalsManager();
        fake.setNextApplicableAgeFeaturesResult(ApplicableAgeFeaturesResult.builder()
                .setFeatures(Collections.singleton(ApplicableAgeFeature.MANDATORY_SHARING)).build());
        assertTrue(Tasks.await(fake.getApplicableAgeFeatures(
                ApplicableAgeFeaturesRequest.builder().build())).features()
                .contains(ApplicableAgeFeature.MANDATORY_SHARING));
    }

    @Test public void sharedAdultSignalIsTheOnlyAdultClassification() throws Exception {
        try (ActivityScenario<AgeSignalsTestActivity> scenario = ActivityScenario.launch(AgeSignalsTestActivity.class)) {
            FakeAgeSignalsManager fake = new FakeAgeSignalsManager();
            fake.setNextAgeSignalsAccessResult(AgeSignalsAccessResult.builder()
                    .setAgeSignalsStatus(AgeSignalsStatus.SHARED).build());
            scenario.onActivity(activity -> {
                try {
                    assertEquals(AgeSignalsStatus.SHARED, Tasks.await(fake.requestAgeSignalsAccess(
                            AgeSignalsAccessRequest.builder().setActivity(activity).build())).ageSignalsStatus());
                    fake.setNextAgeSignalsResult(AgeSignalsResult.builder()
                            .setAgeRangeSource(AgeRangeSource.TIER_D).setAgeLower(18).build());
                    assertEquals(AgeProtectionManager.State.ADULT,
                            AgeProtectionManager.classify(Tasks.await(fake.checkAgeSignals(
                                    AgeSignalsRequest.builder().build())).ageLower(), null));
                } catch (Exception error) { throw new AssertionError(error); }
            });
        }
    }

    @Test public void notSharedAndVerificationRequiredDoNotGrantAccess() throws Exception {
        try (ActivityScenario<AgeSignalsTestActivity> scenario = ActivityScenario.launch(AgeSignalsTestActivity.class)) {
            scenario.onActivity(activity -> {
                try {
                    FakeAgeSignalsManager fake = new FakeAgeSignalsManager();
                    for (int status : new int[]{AgeSignalsStatus.NOT_SHARED, AgeSignalsStatus.VERIFICATION_REQUIRED}) {
                        fake.setNextAgeSignalsAccessResult(AgeSignalsAccessResult.builder()
                                .setAgeSignalsStatus(status).build());
                        assertEquals(status, Tasks.await(fake.requestAgeSignalsAccess(
                                AgeSignalsAccessRequest.builder().setActivity(activity).build())).ageSignalsStatus());
                        assertEquals(status == AgeSignalsStatus.NOT_SHARED
                                        ? AgeProtectionManager.State.AGE_NOT_SHARED
                                        : AgeProtectionManager.State.VERIFICATION_REQUIRED,
                                AgeProtectionManager.classifyAccessStatus(status));
                    }
                } catch (Exception error) { throw new AssertionError(error); }
            });
        }
    }

    @Test public void sharedStatusContinuesCheckingAndDeclinesStayProtected() {
        assertEquals(AgeProtectionManager.State.CHECKING,
                AgeProtectionManager.classifyAccessStatus(AgeSignalsStatus.SHARED));
        assertEquals(AgeProtectionManager.State.UNKNOWN, AgeProtectionManager.classifyAccessStatus(null));
        assertTrue(AgeProtectionManager.requiresParentalApproval(SignificantChangeStatus.PENDING));
        assertTrue(AgeProtectionManager.requiresParentalApproval(SignificantChangeStatus.DECLINED));
        assertTrue(!AgeProtectionManager.requiresParentalApproval(SignificantChangeStatus.APPROVED));
    }

    @Test public void officialFakeCanReturnNetworkAndDeviceErrors() throws Exception {
        FakeAgeSignalsManager fake = new FakeAgeSignalsManager();
        int[] retryable = {AgeSignalsErrorCode.NETWORK_ERROR, AgeSignalsErrorCode.CANNOT_BIND_TO_SERVICE,
                AgeSignalsErrorCode.CLIENT_TRANSIENT_ERROR, AgeSignalsErrorCode.INTERNAL_ERROR};
        int[] nonRetryable = {AgeSignalsErrorCode.API_NOT_AVAILABLE, AgeSignalsErrorCode.PLAY_STORE_NOT_FOUND,
                AgeSignalsErrorCode.PLAY_SERVICES_NOT_FOUND, AgeSignalsErrorCode.PLAY_STORE_VERSION_OUTDATED,
                AgeSignalsErrorCode.PLAY_SERVICES_VERSION_OUTDATED, AgeSignalsErrorCode.SDK_VERSION_OUTDATED,
                AgeSignalsErrorCode.APP_NOT_OWNED, AgeSignalsErrorCode.DEVICE_NOT_SUPPORTED};
        for (int code : retryable) {
            fake.setNextAgeSignalsException(new AgeSignalsException(code));
            try {
                Tasks.await(fake.checkAgeSignals(AgeSignalsRequest.builder().build()));
                throw new AssertionError("Expected AgeSignalsException for code " + code);
            } catch (ExecutionException expected) {
                assertTrue(expected.getCause() instanceof AgeSignalsException);
                assertEquals(code, ((AgeSignalsException) expected.getCause()).getErrorCode());
                assertTrue(AgeProtectionManager.isRetryable(expected.getCause()));
            }
        }
        for (int code : nonRetryable) {
            fake.setNextAgeSignalsException(new AgeSignalsException(code));
            try {
                Tasks.await(fake.checkAgeSignals(AgeSignalsRequest.builder().build()));
                throw new AssertionError("Expected AgeSignalsException for code " + code);
            } catch (ExecutionException expected) {
                assertEquals(code, ((AgeSignalsException) expected.getCause()).getErrorCode());
                assertTrue(!AgeProtectionManager.isRetryable(expected.getCause()));
            }
        }
        assertTrue(AgeProtectionManager.isRetryable(null));
    }

    @Test public void minorsAndPendingApprovalStayProtectedButApprovedStatusIsRepresented() throws Exception {
        FakeAgeSignalsManager fake = new FakeAgeSignalsManager();
        fake.setNextAgeSignalsResult(AgeSignalsResult.builder().setAgeRangeSource(AgeRangeSource.TIER_B)
                .setAgeLower(13).setAgeUpper(15).setSignificantChangeStatus(SignificantChangeStatus.PENDING).build());
        AgeSignalsResult pending = Tasks.await(fake.checkAgeSignals(AgeSignalsRequest.builder().build()));
        assertEquals(AgeProtectionManager.State.TEEN,
                AgeProtectionManager.classify(pending.ageLower(), pending.ageUpper()));
        assertEquals(SignificantChangeStatus.PENDING, pending.significantChangeStatus());

        fake.setNextAgeSignalsResult(AgeSignalsResult.builder().setAgeRangeSource(AgeRangeSource.TIER_B)
                .setAgeLower(13).setAgeUpper(15).setSignificantChangeStatus(SignificantChangeStatus.APPROVED)
                .setSignificantChangeApprovalDate(new Date()).build());
        assertEquals(SignificantChangeStatus.APPROVED,
                Tasks.await(fake.checkAgeSignals(AgeSignalsRequest.builder().build())).significantChangeStatus());

        fake.setNextAgeSignalsResult(AgeSignalsResult.builder().setAgeRangeSource(AgeRangeSource.TIER_B)
                .setAgeLower(13).setAgeUpper(15).setSignificantChangeStatus(SignificantChangeStatus.DECLINED).build());
        AgeSignalsResult declined = Tasks.await(fake.checkAgeSignals(AgeSignalsRequest.builder().build()));
        assertTrue(AgeProtectionManager.requiresParentalApproval(declined.significantChangeStatus()));
    }

    @Test public void customRangesCrossingEighteenRemainUnknown() {
        assertEquals(AgeProtectionManager.State.ADULT, AgeProtectionManager.classify(18, null));
        assertEquals(AgeProtectionManager.State.TEEN, AgeProtectionManager.classify(13, 17));
        assertEquals(AgeProtectionManager.State.MINOR, AgeProtectionManager.classify(0, 12));
        assertEquals(AgeProtectionManager.State.UNKNOWN, AgeProtectionManager.classify(17, null));
        assertEquals(AgeProtectionManager.State.UNKNOWN, AgeProtectionManager.classify(15, 20));
    }

    @Test public void localFallbackRequiresARecentNonMandatoryCheckAndNoOfficialDecision() {
        assertTrue(AgeProtectionManager.canUseLocalAgeFallback(false, false, false, null,
                100L, 200L, false));
        assertTrue(!AgeProtectionManager.canUseLocalAgeFallback(false, true, false, null,
                100L, 200L, false)); // NOT_SHARED / parent choice
        assertTrue(!AgeProtectionManager.canUseLocalAgeFallback(true, false, false, null,
                100L, 200L, false)); // mandatory sharing
        assertTrue(!AgeProtectionManager.canUseLocalAgeFallback(false, false, true, null,
                100L, 200L, false)); // an official signal has already been returned
        assertTrue(!AgeProtectionManager.canUseLocalAgeFallback(false, false, false,
                AgeProtectionManager.State.TEEN, 100L, 200L, false));
        assertTrue(!AgeProtectionManager.canUseLocalAgeFallback(false, false, false, null,
                100L, 200L, true)); // APP_NOT_OWNED
        assertTrue(!AgeProtectionManager.canUseLocalAgeFallback(false, false, false, null,
                1L, 120_002L, false)); // stale applicability result
    }

    @Test public void localAgeScreenOpensOnlyForAnApprovedLocalEvaluationPath() {
        assertTrue(AgeProtectionManager.shouldOpenLocalScreen(
                AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED, true));
        for (AgeProtectionManager.State blocked : new AgeProtectionManager.State[]{
                AgeProtectionManager.State.AGE_NOT_SHARED,
                AgeProtectionManager.State.VERIFICATION_REQUIRED,
                AgeProtectionManager.State.APPROVAL_RESTRICTED,
                AgeProtectionManager.State.UNKNOWN,
                AgeProtectionManager.State.LOCAL_SCREEN_CANCELLED}) {
            assertTrue(!AgeProtectionManager.shouldOpenLocalScreen(blocked, true));
        }
        assertTrue(!AgeProtectionManager.shouldOpenLocalScreen(
                AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED, false));
    }

    @Test public void showRestrictionActuallyOpensThePermittedLocalAgeScreen() throws Exception {
        Context app = ApplicationProvider.getApplicationContext();
        app.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).edit()
                .putBoolean("language_selected", false).putBoolean("privacy_accepted", true).commit();
        setAgeManagerField("state", AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED);
        setAgeManagerField("localModeAvailable", true);
        setAgeManagerField("lastNonMandatoryResult", SystemClock.elapsedRealtime());
        setAgeManagerField("mandatorySeen", false);
        setAgeManagerField("officialResultActive", false);
        setAgeManagerField("lastRestriction", null);
        setAgeManagerField("inFlight", false);
        setAgeManagerField("technicalFailure", false);
        try (ActivityScenario<AgeSignalsTestActivity> scenario = ActivityScenario.launch(AgeSignalsTestActivity.class)) {
            scenario.onActivity(activity -> {
                activity.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).edit()
                        .putBoolean("language_selected", true).putBoolean("privacy_accepted", true).commit();
                AgeProtectionManager.showRestriction(activity);
                try {
                    java.lang.reflect.Field field = AgeProtectionManager.class.getDeclaredField("localScreen");
                    field.setAccessible(true);
                    Dialog dialog = (Dialog) field.get(null);
                    assertTrue(dialog != null && dialog.isShowing());
                    dialog.cancel();
                    assertEquals(AgeProtectionManager.State.LOCAL_SCREEN_CANCELLED,
                            AgeProtectionManager.getState());
                    assertTrue(!AgeProtectionManager.allowsExclusiveContent());
                } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            });
        } finally {
            app.getSharedPreferences("app_prefs", Context.MODE_PRIVATE).edit()
                    .putBoolean("language_selected", false).commit();
            setAgeManagerField("state", AgeProtectionManager.State.CHECKING);
            setAgeManagerField("localModeAvailable", false);
            setAgeManagerField("localScreenRequested", false);
            setAgeManagerField("lastNonMandatoryResult", 0L);
        }
    }

    private static void setAgeManagerField(String name, Object value) throws Exception {
        java.lang.reflect.Field field = AgeProtectionManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    @Test public void deferredDownloadAndPurchaseResumeOnceAfterEligibleActivityReturns() {
        AgeDeferredActionGate download = new AgeDeferredActionGate();
        AgeDeferredActionGate purchase = new AgeDeferredActionGate();
        assertTrue(AgeDeferredActionGate.canWaitForDownload(AgeProtectionManager.State.CHECKING));
        assertTrue(AgeDeferredActionGate.canWaitForPurchase(AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED));
        assertTrue(!download.tryClaim(false, true, true)); // still waiting for age result
        assertTrue(!download.tryClaim(true, false, false)); // old Activity destroyed on rotation
        assertTrue(!purchase.tryClaim(true, true, false)); // new Activity not resumed yet
        assertTrue(download.tryClaim(true, true, true)); // resumed screen, adult result
        assertTrue(!download.tryClaim(true, true, true)); // duplicate callback is rejected
        assertTrue(purchase.tryClaim(true, true, true)); // purchase action may proceed to Play UI
        assertTrue(!purchase.tryClaim(true, true, true));
    }

    @Test public void activityRecreationDoesNotClaimOnTheDestroyedOwner() {
        AgeDeferredActionGate gate = new AgeDeferredActionGate();
        Activity[] oldOwner = new Activity[1];
        try (ActivityScenario<AgeSignalsTestActivity> scenario = ActivityScenario.launch(AgeSignalsTestActivity.class)) {
            scenario.onActivity(activity -> oldOwner[0] = activity);
            scenario.recreate();
            assertTrue(oldOwner[0] != null && oldOwner[0].isDestroyed());
            assertTrue(!gate.tryClaim(true, false, false));
            scenario.onActivity(newOwner -> {
                assertTrue(gate.tryClaim(true, !newOwner.isDestroyed() && !newOwner.isFinishing(), true));
                assertTrue(!gate.tryClaim(true, true, true));
            });
        }
    }

    @Test public void cancelledRequestCannotResumeAndProtectedAgesNeverPassTheGate() {
        AgeDeferredActionGate cancelled = new AgeDeferredActionGate();
        cancelled.cancel();
        assertTrue(!cancelled.tryClaim(true, true, true));
        assertTrue(cancelled.isCancelled());
        for (AgeProtectionManager.State protectedState : new AgeProtectionManager.State[]{
                AgeProtectionManager.State.TEEN,
                AgeProtectionManager.State.MINOR,
                AgeProtectionManager.State.AGE_NOT_SHARED,
                AgeProtectionManager.State.APPROVAL_RESTRICTED,
                AgeProtectionManager.State.UNKNOWN,
                AgeProtectionManager.State.LOCAL_SCREEN_REQUIRED}) {
            assertTrue(!AgeProtectionManager.stateAllowsCommercialFeatures(protectedState));
        }
        assertTrue(AgeProtectionManager.stateAllowsCommercialFeatures(AgeProtectionManager.State.ADULT));
        assertTrue(AgeProtectionManager.stateAllowsCommercialFeatures(AgeProtectionManager.State.NOT_REQUIRED));
    }
}
