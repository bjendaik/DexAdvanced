package com.dexadvanced.multimonitor;

import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.view.Display;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV9 Native Drag Continuity & First-Edge Anti-Cancel Diagnostics (strictly read-only).
 *
 * <p>Key DEV9 fixes over DEV8:
 * <ol>
 *   <li>Does NOT terminate an active native drag after a fixed 2s post-reset window (s#18 lasted 45.6s).</li>
 *   <li>Does NOT classify ordinary native drag events as {@code s#manual} after DEV2 reset finishes.</li>
 *   <li>Checks {@code ACTION_UP} / {@code ACTION_CANCEL} before {@code WM_DRAG_START}.</li>
 *   <li>Treats {@code addMoveToDisplayChanges} as a request, NOT proof of completed move; requires
 *       {@code handleMoveTaskToDisplay} / {@code display_move(...)} / {@code onTransitionFinished}.</li>
 *   <li>Preserves raw native drag-end coordinates and coordinate space without clamping.</li>
 *   <li>Aggregates repetitive {@code deferring move due to ongoing bounds restore transition} spam.</li>
 *   <li>Reports epoch-aware clock telemetry and all 10 separated lifecycles honestly.</li>
 * </ol>
 */
final class EdgeSnapDiagnostics {
    static final long POST_RESET_OBSERVE_MS = 2_000L;
    static final long LATE_EVIDENCE_WINDOW_MS = 1_500L;
    static final long COMPLETED_ARCHIVE_GRACE_MS = 5_000L;
    static final long PENDING_CANDIDATE_MAX_AGE_MS = EdgeSnapRecoveryStateMachine.PENDING_CANDIDATE_MAX_AGE_MS;
    static final long EARLY_TERMINATION_WINDOW_MS = EdgeSnapRecoveryStateMachine.EARLY_TERMINATION_WINDOW_MS;
    static final int MAX_TIMELINE_EVENTS = 400;
    static final int MAX_LOG_LINES = 650;
    static final int MAX_SESSION_HISTORY = 24;
    static final int MAX_REPORT_CHARS = 220_000;
    static final int MAX_CROSSING_HISTORY = 32;

    private static final Pattern MONOTONIC_STAMP = Pattern.compile("^\\s*(\\d+(?:[.,]\\d+)?)\\s+");
    private static final Pattern TASK_ID_PATTERN = Pattern.compile(
            "(?:taskId|mTaskId|tid|task\\s*#)\\s*[=:]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern CTRL_TYPE_PATTERN = Pattern.compile("ctrlType\\s*[=:]\\s*(-?\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_ID_PATTERN = Pattern.compile("displayId\\s*[=:]\\s*(\\d{1,4})", Pattern.CASE_INSENSITIVE);
    private static final Pattern DESK_ID_PATTERN = Pattern.compile("deskId\\s*[=:]\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSITION_ID_PATTERN = Pattern.compile("(?:Transition|transitionId)\\s*[#:=]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern COORD_X_PATTERN = Pattern.compile("\\bx\\s*=\\s*(-?\\d+(?:[.,]\\d+)?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern COORD_Y_PATTERN = Pattern.compile("\\by\\s*=\\s*(-?\\d+(?:[.,]\\d+)?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_MOVE_PAIR_PATTERN = Pattern.compile(
            "display_move\\s*\\([^)]*?(?:tid\\s*=\\s*(\\d{1,7}))?[^)]*?(\\d{1,4})\\s*->\\s*(\\d{1,4})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HANDLE_MOVE_DISPLAY_PATTERN = Pattern.compile(
            "handleMoveTaskToDisplay", Pattern.CASE_INSENSITIVE);
    private static final Pattern MOVING_CURSOR_PATTERN = Pattern.compile(
            "Moving cursor display\\s*(\\d{1,4})\\s*->\\s*(\\d{1,4})", Pattern.CASE_INSENSITIVE);
    private static final Pattern INDICATOR_TYPE_PATTERN = Pattern.compile(
            "\\b(NO_INDICATOR|TO_FULLSCREEN_INDICATOR|TO_SPLIT_LEFT_INDICATOR|TO_SPLIT_RIGHT_INDICATOR|TO_DESKTOP_INDICATOR)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RECT_PATTERN = Pattern.compile("Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
    private static final Pattern RESTORED_BOUNDS_PATTERN = Pattern.compile(
            "restoredBounds\\s*=\\s*Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern STACK_TRACE_REJECT_PATTERN = Pattern.compile(
            "^\\s*at\\s+|Caused by:|\\.java:\\d+\\)|\\.kt:\\d+\\)|"
                    + "(?:SecurityException|IllegalArgumentException|NullPointerException|NoSuchMethodException|RemoteException):",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TOUCH_FINGER_PATTERN = Pattern.compile(
            "TOOL_TYPE_FINGER|source\\s*=\\s*0x1002|\\btouchscreen\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNRELATED_SHELL_EVENT_PATTERN = Pattern.compile(
            "\\b(?:Launcher|QuickSettings|NotificationShade|Recents|TRANSIT_WAKE|TRANSIT_OPEN|TRANSIT_TO_FRONT|TRANSIT_CLOSE|openActivity|startActivity|Wakefulness|PowerManagerService)\\b",
            Pattern.CASE_INSENSITIVE);

    // Check ACTION_UP & ACTION_CANCEL FIRST so DesktopModeTouchEventListener ACTION_UP is NEVER WM_DRAG_START!
    private static final Pattern ACTION_CANCEL_PATTERN = Pattern.compile("\\bACTION_CANCEL\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION_UP_PATTERN = Pattern.compile("\\bACTION_UP\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION_DOWN_PATTERN = Pattern.compile("\\bACTION_DOWN\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern WM_DRAG_START_PATTERN = Pattern.compile(
            "(?:ResizeTaskPositioner[^\\n]*onDragPositioningStart"
                    + "|ShellWindowDecoration[^\\n]*onDragPositioningStart"
                    + "|DesktopModeWindowDecorViewModel[^\\n]*(?:onDragPositioningStart|startDrag)"
                    + "|DesktopModeTouchEventListener[^\\n]*(?:onDragStart|ACTION_DOWN))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WM_DRAG_END_PATTERN = Pattern.compile(
            "(?:ResizeTaskPositioner[^\\n]*onDragPositioningEnd|ShellWindowDecoration[^\\n]*onDragPositioningEnd)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MULTI_DISPLAY_MOVER_END_PATTERN = Pattern.compile(
            "MultiDisplayTaskMover[^\\n]*(?:onMoveEnd|Falling back to single-display move|sameDisplay)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MULTI_DISPLAY_MOVER_UPDATE_PATTERN = Pattern.compile(
            "MultiDisplayTaskMover[^\\n]*onMoveUpdate", Pattern.CASE_INSENSITIVE);
    private static final Pattern BOUNDS_RESTORE_DEFERRED_PATTERN = Pattern.compile(
            "deferring move due to ongoing bounds restore transition", Pattern.CASE_INSENSITIVE);
    private static final Pattern BOUNDS_RESTORE_START_PATTERN = Pattern.compile(
            "shouldRestoreBoundsOnMove\\s*=\\s*true|restoredBounds\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_INDICATOR_CREATED_PATTERN = Pattern.compile(
            "createVisualIndicator|new\\s+DesktopModeVisualIndicator|DexSnappingGuide[^\\n]*create", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_INDICATOR_RELEASED_PATTERN = Pattern.compile(
            "releaseVisualIndicator", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_INDICATOR_SET_PATTERN = Pattern.compile(
            "setVisualIndicator|showVisualIndicator|TO_SPLIT_(?:LEFT|RIGHT)_INDICATOR", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_REQUESTED_PATTERN = Pattern.compile(
            "handleSnapResizingTaskOnDrag|handleSnapResizingTask", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_COMMITTED_PATTERN = Pattern.compile(
            "\\bonAppTiled\\b|commitSnap|snapCommitted|onWindowSnappingCommitted", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAXIMIZE_PATTERN = Pattern.compile(
            "willMaximize\\s*=\\s*true|toggle_desktop_task_size\\s*\\([^)]*maximize\\s*=\\s*true", Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD_MOVE_REQUEST_PATTERN = Pattern.compile(
            "addMoveToDisplayChanges", Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD_DESK_ACTIVATION_PATTERN = Pattern.compile(
            "addDeskActivationChanges", Pattern.CASE_INSENSITIVE);
    private static final Pattern START_TRANSITION_PATTERN = Pattern.compile(
            "WindowOrganizer[^\\n]*startNewTransition|startNewTransition", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSACTION_READY_PATTERN = Pattern.compile(
            "onTransactionReady", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSITION_FINISHED_PATTERN = Pattern.compile(
            "onTransitionFinished|Transition\\s*#?\\d+\\s+finished", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHOREOGRAPHER_DRAG_END_PATTERN = Pattern.compile(
            "PointerChoreographer[^\\n]*(?:Window drag finished|drag finished)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_DISPLAY_CHANGE_REJECT_PATTERN = Pattern.compile(
            "moveHomeTaskToTop|moveTaskToFront|moveTaskToBack|moveToTop", Pattern.CASE_INSENSITIVE);
    private static final Pattern RELEVANT_LOG_LINE = Pattern.compile(
            "PointerChoreographer|ResizeTaskPositioner|ShellWindowDecoration|MultiDisplayTaskMover"
                    + "|DesktopModeTouchEventListener|DesktopTasksController|DesktopModeVisualIndicator"
                    + "|ChangeTransitionController|WindowOrganizer|display_move|handleMoveTaskToDisplay"
                    + "|addMoveToDisplayChanges|addDeskActivationChanges|startNewTransition"
                    + "|onTransactionReady|onTransitionFinished|handleSnapResizingTask"
                    + "|shouldRestoreBoundsOnMove|restoredBounds|onAppTiled|willMaximize"
                    + "|toggle_desktop_task_size|deferring move due to ongoing|ACTION_CANCEL|ACTION_UP|ACTION_DOWN"
                    + "|createVisualIndicator|setVisualIndicator|releaseVisualIndicator|TO_SPLIT_(?:LEFT|RIGHT)"
                    + "|NO_INDICATOR|onDragPositioningStart|onDragPositioningEnd|Window drag finished"
                    + "|Moving cursor display|moveTaskToDesk|DeXWindowDrag|Restore transition",
            Pattern.CASE_INSENSITIVE);

    enum EventType {
        DRAG_SESSION_START,
        DRAGGED_TASK_IDENTIFIED,
        WM_DRAG_START,
        WM_DRAG_END,
        MULTI_DISPLAY_MOVER_UPDATE,
        MULTI_DISPLAY_MOVER_END,
        BOUNDS_RESTORE_REQUEST,
        BOUNDS_RESTORE_DEFERRED,
        SHARED_EDGE_APPROACH,
        SNAP_INDICATOR_CREATED,
        SNAP_INDICATOR_SET,
        SNAP_INDICATOR_RELEASED,
        SNAP_REQUESTED,
        SNAP_COMMITTED,
        MAXIMIZE_COMMITTED,
        ACTION_DOWN_OBSERVED,
        ACTION_CANCEL_OBSERVED,
        ACTION_UP_OBSERVED,
        VIRTUAL_MOUSE_RESET,
        POINTER_CHOREOGRAPHER_DRAG_END,
        POINTER_DISPLAY_CHANGED,
        NATIVE_MOVE_REQUESTED,
        DESK_ACTIVATION_OBSERVED,
        TRANSITION_STARTED,
        TRANSACTION_READY,
        TRANSITION_FINISHED,
        NATIVE_TRANSFER_ATTEMPT,
        NATIVE_TRANSFER_RESULT,
        TASK_DISPLAY_CHANGED,
        TOPOLOGY_CHANGE_OBSERVED,
        SNAP_RECOVERED
    }

    enum TriState { TRUE, FALSE, UNKNOWN, NOT_APPLICABLE }

    interface RecoverySignalListener {
        void onDragCandidate(EdgeSnapRecoveryStateMachine.PendingDragCandidate candidate);
        void onTaskIdentifiedLate(long sessionId, int taskId, int displayId, int ctrlType, String bounds, String source);
        void onSnapOutcome(long sessionId, int taskId, String outcome, String bounds);
        void onActionCancel(long sessionId, long nowMs);
        void onWmDragEnd(long sessionId, int taskId, int displayId, long nowMs, boolean snapCommitted);
        void onNativeTransferCommitted(long sessionId, int taskId, int srcDisp, int dstDisp, int deskId);
        default void onDeskActivated(int displayId, int deskId) {}
    }

    record TimelineEvent(
            long dragSessionId, long normMs, long rawLogMs, long receiptMs, long estLagMs, long epochId,
            EventType type, int sourceDisplayId, int targetDisplayId, int taskId, int trId, String detail
    ) {
        String format() {
            String sid = dragSessionId > 0 ? "s#" + dragSessionId : "s#manual";
            String disp = sourceDisplayId >= 0 ? "d" + sourceDisplayId : "d?";
            if (targetDisplayId >= 0) disp += "->d" + targetDisplayId;
            return "[" + sid + " e" + epochId + "] norm=" + normMs + "ms (mono=" + rawLogMs
                    + " recv=" + receiptMs + " lag=" + estLagMs + ") " + type.name() + " " + disp
                    + (taskId > 0 ? " task=" + taskId : " task=UNKNOWN")
                    + (trId > 0 ? " tr=" + trId : "")
                    + (detail.isEmpty() ? "" : " | " + detail);
        }
    }

    record BufferedLogLine(long dragSessionId, long normMs, long rawLogMs, long receiptMs, long epochId, String text) {
        String format() {
            return "[" + (dragSessionId > 0 ? "s#" + dragSessionId : "s#manual")
                    + " e" + epochId + " norm=" + normMs + " recv=" + receiptMs + "] " + text;
        }
    }

    record LogEvidence(
            EventType type, int taskId, int ctrlType, int srcDisp, int dstDisp, int deskId, int trId,
            String bounds, String indicator, String rawCoords, boolean sameDisplayFallback, String line
    ) {}

    static final String MODULE_VERSION = "1.2.1-dev.12";

    record SessionConfigSnapshot(
            boolean known,
            boolean legacyExperimentEnabled,
            String requestedResetTriggerMode,
            String effectiveResetTriggerMode,
            String requestedResetTarget,
            String effectiveResetTarget,
            int resetDeviceDisplayId,
            String resetDeviceDisplayUniqueId,
            boolean resetRouteVerified,
            String resetRouteFailureReason,
            int virtualMouseDeviceId,
            int physicalMouseDeviceId,
            String phonePointerEnabled,
            String phoneInPointerTopology,
            String phonePowerState,
            long topologyGeneration,
            int sourceDisplayId,
            String sourceDisplayUniqueId,
            long clockEpoch,
            String moduleVersion,
            String buildRevision,
            boolean virtualDeviceRegistered,
            boolean virtualDeviceAssociated,
            int configuredResetDelayMs
    ) {
        static final SessionConfigSnapshot UNKNOWN = new SessionConfigSnapshot(
                false, false, "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN",
                -1, "UNKNOWN", false, "snapshot_not_captured",
                -1, -1, "UNKNOWN", "UNKNOWN", "UNKNOWN",
                -1L, -1, "UNKNOWN", -1L, MODULE_VERSION, "UNKNOWN",
                false, false, -1);

        String configGroupKey() {
            if (!known) return "UNKNOWN";
            if (!legacyExperimentEnabled && ("external".equals(effectiveResetTarget) || "dev2_external".equals(effectiveResetTarget))) {
                return "dev2_baseline(edge_triggered+external)";
            }
            return effectiveResetTriggerMode + "+" + effectiveResetTarget;
        }

        String formatCompact() {
            if (!known) return "UNKNOWN";
            return "cfg=" + configGroupKey()
                    + " req=" + requestedResetTriggerMode + "+" + requestedResetTarget
                    + " resetDisp=" + (resetDeviceDisplayId >= 0 ? "d" + resetDeviceDisplayId : "UNKNOWN")
                    + " uid=" + (resetDeviceDisplayUniqueId == null || resetDeviceDisplayUniqueId.isEmpty() ? "UNKNOWN" : resetDeviceDisplayUniqueId)
                    + " verified=" + (resetRouteVerified ? "TRUE" : "FALSE")
                    + " fail=" + (resetRouteFailureReason == null || resetRouteFailureReason.isEmpty() ? "NONE" : resetRouteFailureReason)
                    + " vMouse=" + (virtualMouseDeviceId >= 0 ? virtualMouseDeviceId : "UNKNOWN")
                    + " pMouse=" + (physicalMouseDeviceId >= 0 ? physicalMouseDeviceId : "UNKNOWN")
                    + " reg=" + (virtualDeviceRegistered ? "TRUE" : "FALSE")
                    + " assoc=" + (virtualDeviceAssociated ? "TRUE" : "FALSE")
                    + " phonePtr=" + phonePointerEnabled
                    + " phoneTopo=" + phoneInPointerTopology
                    + " phonePower=" + phonePowerState
                    + " topoGen=" + topologyGeneration
                    + " epoch=" + clockEpoch
                    + " delayMs=" + configuredResetDelayMs
                    + " ver=" + moduleVersion
                    + " rev=" + buildRevision;
        }
    }

    record Dev12IndependentMeta(
            String effectiveResetRoute,
            String independentResetDisplayStatus,
            String independentResetDisplayType,
            int independentResetDisplayId,
            String independentResetDisplayUniqueId,
            boolean independentResetDisplayOwnedByModule,
            Boolean independentResetDisplayInPointerTopology,
            boolean independentResetDisplayAssociationVerified,
            String phaseADiscoveredCandidates,
            boolean dev2BaselineForced
    ) {
        static final Dev12IndependentMeta DEFAULT = new Dev12IndependentMeta(
                "dev2_external", "NOT_NEEDED", "NONE", -1, "NONE",
                false, null, false, "not_checked", false);
    }

    record Dev10Meta(
            boolean legacyExperimentEnabled,
            String requestedResetTriggerMode,
            String effectiveResetTriggerMode,
            String requestedResetTarget,
            String effectiveResetTarget,
            int resetDeviceDisplayId,
            String resetDeviceDisplayUniqueId,
            String phonePointerEnabled,
            String phoneInPointerTopology,
            String phoneDisplayPowerState,
            boolean phoneScreenWakeObserved,
            boolean resetRouteVerified,
            String resetRouteFailureReason,
            int virtualMouseDeviceId,
            int physicalMouseDeviceId,
            String buildRevision,
            boolean virtualDeviceRegistered,
            boolean virtualDeviceAssociated,
            String phonePowerStateBeforeReset,
            String phonePowerStateAfterReset,
            boolean phoneWakeTransitionObserved,
            long phoneWakeTransitionTimestampMs,
            String phoneWakeCorrelation,
            String phoneWakeCauseConfidence,
            String historicalCrossings,
            Dev12IndependentMeta independentMeta
    ) {
        Dev10Meta(
                boolean legacyExperimentEnabled,
                String requestedResetTriggerMode,
                String effectiveResetTriggerMode,
                String requestedResetTarget,
                String effectiveResetTarget,
                int resetDeviceDisplayId,
                String resetDeviceDisplayUniqueId,
                String phonePointerEnabled,
                String phoneInPointerTopology,
                String phoneDisplayPowerState,
                boolean phoneScreenWakeObserved,
                boolean resetRouteVerified,
                String resetRouteFailureReason,
                int virtualMouseDeviceId,
                int physicalMouseDeviceId,
                String buildRevision,
                boolean virtualDeviceRegistered,
                boolean virtualDeviceAssociated,
                String phonePowerStateBeforeReset,
                String phonePowerStateAfterReset,
                boolean phoneWakeTransitionObserved,
                long phoneWakeTransitionTimestampMs,
                String phoneWakeCorrelation,
                String phoneWakeCauseConfidence,
                String historicalCrossings
        ) {
            this(legacyExperimentEnabled, requestedResetTriggerMode, effectiveResetTriggerMode,
                    requestedResetTarget, effectiveResetTarget, resetDeviceDisplayId, resetDeviceDisplayUniqueId,
                    phonePointerEnabled, phoneInPointerTopology, phoneDisplayPowerState, phoneScreenWakeObserved,
                    resetRouteVerified, resetRouteFailureReason, virtualMouseDeviceId, physicalMouseDeviceId,
                    buildRevision, virtualDeviceRegistered, virtualDeviceAssociated,
                    phonePowerStateBeforeReset, phonePowerStateAfterReset, phoneWakeTransitionObserved,
                    phoneWakeTransitionTimestampMs, phoneWakeCorrelation, phoneWakeCauseConfidence,
                    historicalCrossings, Dev12IndependentMeta.DEFAULT);
        }

        Dev10Meta(
                boolean legacyExperimentEnabled,
                String requestedResetTriggerMode,
                String effectiveResetTriggerMode,
                String requestedResetTarget,
                String effectiveResetTarget,
                int resetDeviceDisplayId,
                String resetDeviceDisplayUniqueId,
                String phonePointerEnabled,
                String phoneInPointerTopology,
                String phoneDisplayPowerState,
                boolean phoneScreenWakeObserved,
                boolean resetRouteVerified,
                String resetRouteFailureReason,
                int virtualMouseDeviceId,
                int physicalMouseDeviceId
        ) {
            this(legacyExperimentEnabled, requestedResetTriggerMode, effectiveResetTriggerMode,
                    requestedResetTarget, effectiveResetTarget, resetDeviceDisplayId, resetDeviceDisplayUniqueId,
                    phonePointerEnabled, phoneInPointerTopology, phoneDisplayPowerState, phoneScreenWakeObserved,
                    resetRouteVerified, resetRouteFailureReason, virtualMouseDeviceId, physicalMouseDeviceId,
                    "UNKNOWN", virtualMouseDeviceId >= 0, resetRouteVerified,
                    "UNKNOWN", phoneDisplayPowerState, phoneScreenWakeObserved, -1L,
                    phoneScreenWakeObserved ? "UNKNOWN" : "NONE",
                    phoneScreenWakeObserved ? "LOW" : "NONE", "none",
                    Dev12IndependentMeta.DEFAULT);
        }

        static final Dev10Meta DEV2_DEFAULT = new Dev10Meta(
                false, "edge", "edge", "dev2_external", "dev2_external",
                -1, "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN", false, false, "not_checked", -1, -1);
    }

    record OutcomeSummary(
            long dragSessionId, int identifiedTaskId, String taskIdentificationSource,
            int sourceDisplayId, int sourceDeskId, int intendedTargetDisplayId, int resolvedTargetDeskId,
            int actualTaskDisplayId, int actualTaskDeskId,
            int displayAtNativeDragEnd, int displayAfterTransferCommit, int laterTaskDisplay,
            String firstCrossingDirection, int totalPointerCrossings, int postDragEndCrossingsIgnored, String crossingHistory,
            int lastPointerDisplay, TriState pointerReturnedToSource,
            TriState nativeDragSurvivedFirstReset, TriState nativeDragSurvivedFirstCrossing, long postResetNativeDragDurationMs,
            int resetAttemptsPerGesture, int resetCountPerGesture,
            long wmDragStartToResetMs, long pointerChoreographerStartToResetMs, int configuredResetDelayMs,
            long dragStartToResetMs, long resetToPointerLockReleaseMs,
            long resetToFirstCrossingMs, long resetToNativeDragEndMs,
            String rawNativeDragEndCoordinates, String nativeDragEndCoordinateSpace, int nativeDragEndDisplayId,
            boolean sameDisplayFallbackObserved,
            String originalTaskBounds, String restoredTaskBounds, String destinationTaskBounds, String finalTaskBounds,
            TriState pointerLockReleased, TriState pointerCrossed,
            String snapIndicatorBeforeReset, String snapIndicatorAfterReset, String finalSnapIndicator,
            boolean snapIndicatorCreated, boolean snapRequested, boolean snapCommitted, String sourceSnapOutcome,
            int boundsRestoreTransitionId, boolean boundsRestoreTransitionFinished, int boundsRestoreDeferredCount,
            boolean nativeMoveRequested, boolean nativeReparentObserved, int nativeTransferTransitionId, boolean nativeTransitionFinished,
            boolean actionCancelObserved, boolean actionUpObserved,
            boolean dev9InterventionExecuted, boolean explicitTransferCommandExecuted,
            String topologyBeforeDrag, String topologyAfterDrag, String topologyInvalidationReason,
            SessionConfigSnapshot configSnapshot,
            String finalVerdict, String failureClassification, String evidenceConfidence, String unresolvedFields
    ) {}

    /**
     * DEV11 timestamp integrity: computes occurrence-based duration ONLY within a compatible clock epoch.
     * Prefers raw monotonic difference when both sides are monotonic; otherwise uses normalized occurrence
     * timestamps (never mixing log-receipt latency into drag durations). Returns -1 if epochs diverge.
     */
    static long safeOccurrenceDeltaMs(
            long earlierRawMono, long earlierNorm, long earlierEpoch,
            long laterRawMono, long laterNorm, long laterEpoch
    ) {
        if (earlierEpoch > 0L && laterEpoch > 0L && earlierEpoch != laterEpoch) {
            return -1L;
        }
        if (earlierRawMono >= 0L && laterRawMono >= 0L) {
            long d = laterRawMono - earlierRawMono;
            return d >= 0L ? d : -1L;
        }
        if (earlierNorm >= 0L && laterNorm >= 0L) {
            long d = laterNorm - earlierNorm;
            return d >= 0L ? d : -1L;
        }
        return -1L;
    }

    private static final class SessionState {
        final long id;
        final long gestureGeneration;
        final long startMs;
        final long startEpochId;
        final SessionConfigSnapshot configSnapshot;
        int identifiedTaskId = -1;
        String taskIdentificationSource = "UNKNOWN";
        int sourceDisplayId = -1;
        int sourceDeskId = -1;
        int intendedTargetDisplayId = -1;
        int resolvedTargetDeskId = -1;
        int actualTaskDisplayId = -1;
        int actualTaskDeskId = -1;
        int displayAtNativeDragEnd = -1;
        int displayAfterTransferCommit = -1;
        int laterTaskDisplay = -1;
        int requestedMoveTargetDisplayId = -1;
        String firstCrossingDirection = "UNKNOWN";
        int totalPointerCrossings;
        int postDragEndCrossingsIgnored;
        final List<String> crossingHistory = new ArrayList<>();
        int lastPointerDisplay = -1;
        TriState pointerReturnedToSource = TriState.UNKNOWN;
        int resetAttemptsPerGesture;
        int resetCountPerGesture;
        int configuredResetDelayMs = -1;
        boolean dev2ResetDone;
        long wmDragStartNormMs = -1L;
        long wmDragStartRawMonoMs = -1L;
        long wmDragStartEpochId = -1L;
        long wmDragStartReceiptMs = -1L;
        long resetNormMs = -1L;
        long resetRawMonoMs = -1L;
        long resetEpochId = -1L;
        long resetReceiptMs = -1L;
        long lockReleaseNormMs = -1L;
        long lockReleaseRawMonoMs = -1L;
        long lockReleaseEpochId = -1L;
        long lockReleaseReceiptMs = -1L;
        long firstCrossingNormMs = -1L;
        long firstCrossingRawMonoMs = -1L;
        long firstCrossingEpochId = -1L;
        long firstCrossingReceiptMs = -1L;
        long wmDragEndNormMs = -1L;
        long wmDragEndRawMonoMs = -1L;
        long wmDragEndEpochId = -1L;
        long wmDragEndReceiptMs = -1L;
        boolean wmDragStartObserved;
        boolean wmDragEnded;
        boolean wmDragTerminalFrozen;
        boolean dragEndSeen;
        boolean pointerMoved;
        String rawDragEndCoords = "UNKNOWN";
        String dragEndCoordSpace = "UNKNOWN";
        int dragEndDisplayId = -1;
        boolean sameDisplayFallback;
        String originalBounds = "UNKNOWN";
        String restoredBounds = "UNKNOWN";
        String destinationBounds = "UNKNOWN";
        String finalBounds = "UNKNOWN";
        String snapIndicatorBeforeReset = "UNKNOWN";
        String snapIndicatorAfterReset = "UNKNOWN";
        String finalSnapIndicator = "UNKNOWN";
        boolean snapCreated;
        boolean snapRequested;
        boolean snapCommitted;
        String sourceSnapOutcome = "UNKNOWN";
        int boundsRestoreTransitionId = -1;
        boolean boundsRestoreTransitionFinished;
        int boundsRestoreDeferredCount;
        long boundsRestoreDeferredFirstMs = -1L;
        long boundsRestoreDeferredLastMs = -1L;
        boolean nativeMoveRequested;
        boolean nativeReparentObserved;
        boolean nativeTransferCommitted;
        int nativeTransferTransitionId = -1;
        boolean nativeTransitionFinished;
        boolean actionCancelObserved;
        boolean actionUpObserved;
        boolean dev9InterventionExecuted;
        boolean explicitTransferCommandExecuted;
        String topologyBeforeDrag = "UNKNOWN";
        String topologyAfterDrag = "UNKNOWN";
        String topologyInvalidationReason = "NONE";
        String overrideVerdict = "";
        boolean completed;
        boolean archived;

        SessionState(long id, long gestureGeneration, long startMs, long startEpochId,
                     String topoBefore, SessionConfigSnapshot configSnapshot) {
            this.id = id;
            this.gestureGeneration = gestureGeneration;
            this.startMs = startMs;
            this.startEpochId = startEpochId;
            this.topologyBeforeDrag = topoBefore == null ? "UNKNOWN" : topoBefore;
            this.topologyAfterDrag = this.topologyBeforeDrag;
            this.configSnapshot = configSnapshot == null ? SessionConfigSnapshot.UNKNOWN : configSnapshot;
            if (this.configSnapshot.known() && this.configSnapshot.configuredResetDelayMs() >= 0) {
                this.configuredResetDelayMs = this.configSnapshot.configuredResetDelayMs();
            }
        }

        int lastCrossingFrom = -1;
        int lastCrossingTo = -1;
        long lastCrossingMs = -1L;

        void addCrossing(int from, int to, long normMs, long rawLogMs, long recvMs, long epochId) {
            if (from < 0 || to < 0 || from == to) return;
            // DEV10/DEV11: Never count pointer crossings after actual WM Shell drag termination as continuity!
            if (wmDragEnded || actionCancelObserved || actionUpObserved) {
                postDragEndCrossingsIgnored++;
                return;
            }
            if (from == lastCrossingFrom && to == lastCrossingTo && lastCrossingMs >= 0L
                    && Math.abs(recvMs - lastCrossingMs) <= 250L) {
                return;
            }
            lastCrossingFrom = from;
            lastCrossingTo = to;
            lastCrossingMs = recvMs;
            totalPointerCrossings++;
            lastPointerDisplay = to;
            if (firstCrossingReceiptMs < 0L) {
                firstCrossingReceiptMs = recvMs;
                firstCrossingNormMs = normMs >= 0L ? normMs : recvMs;
                firstCrossingRawMonoMs = rawLogMs;
                firstCrossingEpochId = epochId;
            }
            String hop = "d" + from + "->d" + to;
            if ("UNKNOWN".equals(firstCrossingDirection)) {
                firstCrossingDirection = hop;
                pointerReturnedToSource = TriState.FALSE;
            } else if (to == sourceDisplayId) {
                pointerReturnedToSource = TriState.TRUE;
            }
            if (crossingHistory.size() < MAX_CROSSING_HISTORY) {
                crossingHistory.add(hop);
            }
            pointerMoved = true;
        }

        long computePostResetDurationMs() {
            if (!dev2ResetDone || !wmDragEnded) return -1L;
            return safeOccurrenceDeltaMs(
                    resetRawMonoMs, resetNormMs, resetEpochId,
                    wmDragEndRawMonoMs, wmDragEndNormMs, wmDragEndEpochId);
        }

        long computeWmDragStartToResetMs() {
            if (!dev2ResetDone || !wmDragStartObserved) return -1L;
            return safeOccurrenceDeltaMs(
                    wmDragStartRawMonoMs, wmDragStartNormMs, wmDragStartEpochId,
                    resetRawMonoMs, resetNormMs, resetEpochId);
        }

        long computeChoreographerStartToResetMs() {
            if (!dev2ResetDone) return -1L;
            return safeOccurrenceDeltaMs(
                    -1L, startMs, startEpochId,
                    -1L, resetNormMs, resetEpochId);
        }

        long computeDragStartToResetMs() {
            long ch = computeChoreographerStartToResetMs();
            return ch >= 0L ? ch : computeWmDragStartToResetMs();
        }

        long computeResetToLockReleaseMs() {
            if (!dev2ResetDone || lockReleaseReceiptMs < 0L) return -1L;
            return safeOccurrenceDeltaMs(
                    resetRawMonoMs, resetNormMs, resetEpochId,
                    lockReleaseRawMonoMs, lockReleaseNormMs, lockReleaseEpochId);
        }

        long computeResetToFirstCrossingMs() {
            if (!dev2ResetDone || firstCrossingReceiptMs < 0L) return -1L;
            return safeOccurrenceDeltaMs(
                    resetRawMonoMs, resetNormMs, resetEpochId,
                    firstCrossingRawMonoMs, firstCrossingNormMs, firstCrossingEpochId);
        }

        TriState computeSurvivedFirstReset(long durMs) {
            if (!dev2ResetDone) return TriState.UNKNOWN;
            // DEV10/DEV11 fix: premature cancellation / source snap ALWAYS reports FALSE, never TRUE!
            if (snapCommitted || (actionCancelObserved && !actionUpObserved)) return TriState.FALSE;
            if (wmDragEnded && durMs >= 0L && durMs <= EARLY_TERMINATION_WINDOW_MS
                    && (dragEndDisplayId == sourceDisplayId || dragEndDisplayId < 0)) {
                return TriState.FALSE;
            }
            if (nativeReparentObserved || totalPointerCrossings >= 2) return TriState.TRUE;
            if (wmDragEnded && durMs > EARLY_TERMINATION_WINDOW_MS) return TriState.TRUE;
            return TriState.UNKNOWN;
        }

        TriState computeSurvivedFirstCrossing(long durMs) {
            if (!dev2ResetDone) return TriState.UNKNOWN;
            if (snapCommitted || (actionCancelObserved && !actionUpObserved)) return TriState.FALSE;
            if (wmDragEnded && durMs >= 0L && durMs <= EARLY_TERMINATION_WINDOW_MS
                    && (dragEndDisplayId == sourceDisplayId || dragEndDisplayId < 0)) {
                return TriState.FALSE;
            }
            if (nativeReparentObserved) return TriState.TRUE;
            if (totalPointerCrossings <= 0) {
                if (wmDragEnded && durMs > EARLY_TERMINATION_WINDOW_MS
                        && (dragEndDisplayId == sourceDisplayId || dragEndDisplayId < 0)) {
                    return TriState.NOT_APPLICABLE;
                }
                return TriState.UNKNOWN;
            }
            if (totalPointerCrossings >= 2) return TriState.TRUE;
            if (wmDragEnded && durMs > EARLY_TERMINATION_WINDOW_MS) return TriState.TRUE;
            return TriState.UNKNOWN;
        }

        String computeVerdict(long durMs) {
            if (!overrideVerdict.isEmpty()) return overrideVerdict;
            if (!"NONE".equals(topologyInvalidationReason)) return "TOPOLOGY_INVALIDATED";
            if (nativeReparentObserved) {
                int committedDisp = displayAfterTransferCommit >= 0 ? displayAfterTransferCommit : actualTaskDisplayId;
                if (intendedTargetDisplayId >= 0) {
                    return committedDisp == intendedTargetDisplayId
                            ? "NATIVE_TRANSFER_CONFIRMED"
                            : "WRONG_DISPLAY_TRANSFER";
                }
                if (committedDisp >= 0 && committedDisp != sourceDisplayId) {
                    return "NATIVE_TRANSFER_CONFIRMED";
                }
            }
            if (snapCommitted) return "SOURCE_EDGE_SNAP_COMMITTED";
            if (actionCancelObserved && dev2ResetDone && durMs >= 0L && durMs <= EARLY_TERMINATION_WINDOW_MS) {
                return "EARLY_NATIVE_CANCEL_CONFIRMED";
            }
            if (wmDragEnded && dev2ResetDone && durMs >= 0L && durMs <= EARLY_TERMINATION_WINDOW_MS
                    && (dragEndDisplayId == sourceDisplayId || dragEndDisplayId < 0)) {
                return "EARLY_NATIVE_DRAG_TERMINATION";
            }
            if (wmDragEnded && totalPointerCrossings == 0 && !nativeReparentObserved
                    && !snapCommitted && !actionCancelObserved
                    && (dragEndDisplayId == sourceDisplayId || dragEndDisplayId < 0)
                    && (durMs > EARLY_TERMINATION_WINDOW_MS || !dev2ResetDone)) {
                return "NATIVE_SAME_DISPLAY_DROP";
            }
            if (totalPointerCrossings >= 2 || (dev2ResetDone && durMs > EARLY_TERMINATION_WINDOW_MS)) {
                return "NATIVE_CONTINUITY_OBSERVED";
            }
            if (wmDragEnded && !nativeReparentObserved && dragEndDisplayId == sourceDisplayId) {
                return "NATIVE_SOURCE_DROP_CONFIRMED";
            }
            return "UNVERIFIABLE";
        }

        String computeFailureClassification(String verdict) {
            if ("NATIVE_TRANSFER_CONFIRMED".equals(verdict)
                    || "NATIVE_CONTINUITY_OBSERVED".equals(verdict)
                    || "NATIVE_SAME_DISPLAY_DROP".equals(verdict)) {
                return "NONE";
            }
            boolean snapFallbackAnomaly = "TO_SPLIT_RIGHT_INDICATOR".equalsIgnoreCase(finalSnapIndicator)
                    && sameDisplayFallback;
            if (snapFallbackAnomaly) {
                return "HYP_D_SNAP_DECISION_RACE_OR_HYP_C_COORD_MISMATCH";
            }
            if (actionCancelObserved && dev2ResetDone) {
                return "HYP_A_INPUT_CANCEL_RACE_OR_HYP_B_STALE_DISPLAY_ASSOC";
            }
            if (boundsRestoreDeferredCount > 0 && snapCommitted) {
                return "HYP_E_BOUNDS_RESTORE_INTERACTION";
            }
            if ("SOURCE_EDGE_SNAP_COMMITTED".equals(verdict) || "EARLY_NATIVE_DRAG_TERMINATION".equals(verdict)) {
                return "UNRESOLVED_FIRST_EDGE_TERMINATION";
            }
            return "NONE";
        }

        String computeConfidence(String verdict) {
            if ("NATIVE_TRANSFER_CONFIRMED".equals(verdict) && nativeTransitionFinished) return "HIGH";
            if ("EARLY_NATIVE_CANCEL_CONFIRMED".equals(verdict) || "SOURCE_EDGE_SNAP_COMMITTED".equals(verdict)) return "HIGH";
            if ("NATIVE_SAME_DISPLAY_DROP".equals(verdict)) return actionUpObserved ? "HIGH" : "MEDIUM";
            if ("NATIVE_CONTINUITY_OBSERVED".equals(verdict)) return "MEDIUM";
            return "LOW";
        }

        OutcomeSummary toSummary() {
            long durMs = computePostResetDurationMs();
            TriState survived = computeSurvivedFirstReset(durMs);
            TriState survivedCrossing = computeSurvivedFirstCrossing(durMs);
            String verdict = computeVerdict(durMs);
            String failClass = computeFailureClassification(verdict);
            String conf = computeConfidence(verdict);
            List<String> unresolved = new ArrayList<>();
            unresolved.add("PhysicalButtonState");
            if (identifiedTaskId <= 0) unresolved.add("IdentifiedTaskId");
            if ("UNKNOWN".equals(finalSnapIndicator)) unresolved.add("FinalSnapIndicator");
            if (!nativeReparentObserved && "UNVERIFIABLE".equals(verdict)) unresolved.add("NativeTransferOutcome");
            if (!configSnapshot.known()) unresolved.add("SessionConfigSnapshot");
            return new OutcomeSummary(
                    id, identifiedTaskId, taskIdentificationSource,
                    sourceDisplayId, sourceDeskId, intendedTargetDisplayId, resolvedTargetDeskId,
                    actualTaskDisplayId, actualTaskDeskId,
                    displayAtNativeDragEnd, displayAfterTransferCommit, laterTaskDisplay,
                    firstCrossingDirection, totalPointerCrossings, postDragEndCrossingsIgnored,
                    crossingHistory.isEmpty() ? "none" : String.join(",", crossingHistory),
                    lastPointerDisplay, pointerReturnedToSource,
                    survived, survivedCrossing, durMs,
                    resetAttemptsPerGesture, resetCountPerGesture,
                    computeWmDragStartToResetMs(), computeChoreographerStartToResetMs(), configuredResetDelayMs,
                    computeDragStartToResetMs(), computeResetToLockReleaseMs(),
                    computeResetToFirstCrossingMs(), durMs,
                    rawDragEndCoords, dragEndCoordSpace, dragEndDisplayId, sameDisplayFallback,
                    originalBounds, restoredBounds, destinationBounds, finalBounds,
                    dragEndSeen ? TriState.TRUE : TriState.UNKNOWN,
                    pointerMoved ? TriState.TRUE : TriState.UNKNOWN,
                    snapIndicatorBeforeReset, snapIndicatorAfterReset, finalSnapIndicator,
                    snapCreated, snapRequested, snapCommitted, sourceSnapOutcome,
                    boundsRestoreTransitionId, boundsRestoreTransitionFinished, boundsRestoreDeferredCount,
                    nativeMoveRequested, nativeReparentObserved, nativeTransferTransitionId, nativeTransitionFinished,
                    actionCancelObserved, actionUpObserved,
                    dev9InterventionExecuted, explicitTransferCommandExecuted,
                    topologyBeforeDrag, topologyAfterDrag, topologyInvalidationReason,
                    configSnapshot,
                    verdict, failClass, conf,
                    unresolved.isEmpty() ? "NONE" : String.join(",", unresolved));
        }
    }

    private final Deque<TimelineEvent> events = new ArrayDeque<>();
    private final Deque<BufferedLogLine> logBuffer = new ArrayDeque<>();
    private final Deque<OutcomeSummary> sessionHistory = new ArrayDeque<>();
    private final ClockDomainSynchronizer clockSync = new ClockDomainSynchronizer();
    private final AtomicBoolean logRunning = new AtomicBoolean(false);
    private volatile java.lang.Process logProcess;
    private volatile Thread logThread;
    private volatile RecoverySignalListener listener;
    private volatile String latestManualTransferSummary = "NONE";
    private volatile String lastDedupeKey = "";
    private long nextSessionId = 1L;
    private long nextGestureGeneration = 1L;
    private int activeResizeTaskId = -1;
    private SessionState currentSession;
    private EdgeSnapRecoveryStateMachine.PendingDragCandidate pendingCandidate;

    void setRecoverySignalListener(RecoverySignalListener listener) { this.listener = listener; }
    void recalibrateClockDirect() { clockSync.recalibrateDirect(ClockDomainSynchronizer.sampleDirectOffsetMs()); }
    synchronized long clockEpochId() { return clockSync.epochId(); }
    synchronized void recordManualTransferSummary(String s) { latestManualTransferSummary = s == null ? "NONE" : s; }
    synchronized String latestManualTransferSummary() { return latestManualTransferSummary; }
    synchronized long currentSessionId() { return currentSession != null ? currentSession.id : 0L; }
    synchronized boolean hasActiveSession() { return currentSession != null && !currentSession.completed; }

    synchronized boolean hasActiveNativeDrag(long nowMs) {
        SessionState s = currentSession;
        if (s == null || s.completed) return false;
        if (s.wmDragEnded || s.actionUpObserved || s.actionCancelObserved) return false;
        return (nowMs - s.startMs) < EdgeSnapRecoveryStateMachine.STALE_ACTIVE_DRAG_MS;
    }

    synchronized boolean shouldSuppressDuplicateImmediateReset(long nowMs) {
        SessionState s = currentSession;
        if (!hasActiveNativeDrag(nowMs) || s == null) return false;
        return s.wmDragStartObserved && s.resetCountPerGesture >= 1;
    }

    synchronized long beginDragSession(long nowElapsedMs, String detail) {
        return beginDragSession(nowElapsedMs, detail, "UNKNOWN", SessionConfigSnapshot.UNKNOWN);
    }

    synchronized long beginDragSession(long nowElapsedMs, String detail, String topologySummary) {
        return beginDragSession(nowElapsedMs, detail, topologySummary, SessionConfigSnapshot.UNKNOWN);
    }

    synchronized long beginDragSession(long nowElapsedMs, String detail, String topologySummary,
                                       SessionConfigSnapshot configSnapshot) {
        archiveCurrentSessionLocked();
        long epoch = clockSync.epochId();
        SessionState s = new SessionState(
                nextSessionId++, nextGestureGeneration++, nowElapsedMs, epoch, topologySummary, configSnapshot);
        currentSession = s;
        recordLocked(s.id, EventType.DRAG_SESSION_START, nowElapsedMs, -1L, nowElapsedMs, 0L, epoch,
                -1, -1, -1, -1, detail);

        var cand = pendingCandidate;
        if (cand != null && cand.isMoveGesture()) {
            long lead = nowElapsedMs - cand.receiptMs();
            if (lead >= -250L && lead <= PENDING_CANDIDATE_MAX_AGE_MS) {
                s.wmDragStartObserved = true;
                s.wmDragStartNormMs = cand.normMs();
                s.wmDragStartReceiptMs = cand.receiptMs();
                s.wmDragStartEpochId = epoch;
                s.identifiedTaskId = cand.taskId();
                s.taskIdentificationSource = cand.source();
                s.sourceDisplayId = cand.displayId();
                if (!"UNKNOWN".equals(cand.bounds())) s.originalBounds = cand.bounds();
                recordLocked(s.id, EventType.DRAGGED_TASK_IDENTIFIED, cand.normMs(), -1L, cand.receiptMs(), lead,
                        epoch, s.sourceDisplayId, -1, cand.taskId(), -1,
                        "src=" + cand.source() + " receiptLeadMs=" + lead);
                pendingCandidate = null;
            } else if (lead > PENDING_CANDIDATE_MAX_AGE_MS) {
                pendingCandidate = null;
            }
        }
        return s.id;
    }

    synchronized void recordTopologyChange(DisplayTopologyRegistry.TopologyChange change, long nowMs) {
        if (change == null || !change.signatureChanged()) return;
        SessionState s = currentSession;
        long sid = (s != null && !s.completed) ? s.id : 0L;
        if (s != null && !s.completed) {
            s.topologyAfterDrag = change.nextSummary();
            if (change.invalidatesActiveDrag()) {
                s.topologyInvalidationReason = change.reason();
                s.overrideVerdict = "TOPOLOGY_INVALIDATED";
                s.completed = true;
            }
        }
        recordLocked(sid, EventType.TOPOLOGY_CHANGE_OBSERVED, nowMs, -1L, nowMs, 0L, clockSync.epochId(),
                -1, -1, -1, -1,
                change.changeType().name() + " invalidates=" + change.invalidatesActiveDrag() + " | " + change.reason());
    }

    synchronized void recordManualOrTransferEvent(boolean isManual, EventType type, long nowMs,
                                                  int srcDisp, int dstDisp, int taskId, String detail) {
        long sid = isManual ? 0L : currentSessionId();
        SessionState s = currentSession;
        if (!isManual && s != null && !s.completed) {
            s.explicitTransferCommandExecuted = true;
        }
        recordLocked(sid, type, nowMs, -1L, nowMs, 0L, clockSync.epochId(), srcDisp, dstDisp, taskId, -1, detail);
    }

    synchronized void record(EventType type, long sourceMs, long readMs, int srcDisp, int dstDisp,
                             float rawX, float rawY, float dpX, float dpY, int taskId, String detail) {
        long sid = (type == EventType.NATIVE_TRANSFER_ATTEMPT || type == EventType.NATIVE_TRANSFER_RESULT)
                ? 0L : currentSessionId();
        recordLocked(sid, type, sourceMs, -1L, readMs, 0L, clockSync.epochId(), srcDisp, dstDisp, taskId, -1, detail);
    }

    synchronized void observePointerDisplay(long nowMs, int displayId, float rawX, float rawY,
                                            float dpX, float dpY, boolean postReset) {
        if (displayId < Display.DEFAULT_DISPLAY || currentSession == null || currentSession.completed) return;
        SessionState s = currentSession;
        if (s.wmDragEnded || s.actionUpObserved || s.actionCancelObserved) return;
        int prev = s.lastPointerDisplay;
        // Guard against stale cursor-poll reads reporting the old source display right after
        // PointerChoreographer logged Moving cursor display (e.g. 131->132 followed by stale 131).
        if (prev >= Display.DEFAULT_DISPLAY && prev != displayId
                && s.lastCrossingFrom == displayId && s.lastCrossingTo == prev
                && s.lastCrossingMs >= 0L && Math.abs(nowMs - s.lastCrossingMs) <= 250L) {
            return;
        }
        s.lastPointerDisplay = displayId;
        if (s.sourceDisplayId < 0) s.sourceDisplayId = displayId;
        if (prev >= Display.DEFAULT_DISPLAY && prev != displayId) {
            recordLocked(s.id, EventType.POINTER_DISPLAY_CHANGED, nowMs, -1L, nowMs, 0L, clockSync.epochId(),
                    prev, displayId, s.identifiedTaskId, -1, postReset ? "post_reset" : "during_drag");
        }
    }

    /**
     * DEV9/DEV11: NEVER forcefully terminate an active native drag session after a fixed 2s window!
     * Long native drags (like s#18, 45.6s) MUST remain open until real WM_DRAG_END / ACTION_UP /
     * ACTION_CANCEL / new drag start (or a generous stale guard).
     */
    synchronized void finishPostResetObservation(long nowMs, long windowMs) {
        SessionState s = currentSession;
        if (s == null || s.completed) return;
        boolean nativelyClosed = s.wmDragEnded || s.actionUpObserved || s.actionCancelObserved;
        boolean timedOut = (nowMs - s.startMs) >= EdgeSnapRecoveryStateMachine.STALE_ACTIVE_DRAG_MS;
        if (nativelyClosed || timedOut) {
            archiveCurrentSessionLocked();
        }
    }

    synchronized void syncFromRecoverySnapshot(EdgeSnapRecoveryStateMachine.Snapshot snap) {
        if (snap == null || currentSession == null || snap.dragSessionId() != currentSession.id) return;
        SessionState s = currentSession;
        if (snap.sourceDeskId() > 0) s.sourceDeskId = snap.sourceDeskId();
        if (snap.resolvedTargetDeskId() > 0) s.resolvedTargetDeskId = snap.resolvedTargetDeskId();
        if (snap.actualTaskDisplayId() >= 0 && !s.nativeTransferCommitted) s.actualTaskDisplayId = snap.actualTaskDisplayId();
        if (snap.actualTaskDeskId() > 0) s.actualTaskDeskId = snap.actualTaskDeskId();
        if (!"UNKNOWN".equals(snap.destinationTaskBounds())) {
            s.destinationBounds = snap.destinationTaskBounds();
            s.finalBounds = snap.destinationTaskBounds();
        }
        if (snap.dev9InterventionExecuted()) s.dev9InterventionExecuted = true;
        if (snap.explicitTransferCommandExecuted()) s.explicitTransferCommandExecuted = true;
    }

    private void recordLocked(long sid, EventType type, long normMs, long rawLogMs, long recvMs, long lagMs, long epochId,
                              int srcDisp, int dstDisp, int taskId, int trId, String detail) {
        String safe = detail == null ? "" : detail;
        SessionState s = currentSession;
        if (s != null && !s.completed && sid == s.id && sid > 0L) {
            switch (type) {
                case SHARED_EDGE_APPROACH -> {
                    if (s.sourceDisplayId < 0 && srcDisp >= 0) s.sourceDisplayId = srcDisp;
                    if (s.intendedTargetDisplayId < 0 && dstDisp >= 0) s.intendedTargetDisplayId = dstDisp;
                }
                case VIRTUAL_MOUSE_RESET -> {
                    if (s.sourceDisplayId < 0 && srcDisp >= 0) s.sourceDisplayId = srcDisp;
                    if (s.intendedTargetDisplayId < 0 && dstDisp >= 0) s.intendedTargetDisplayId = dstDisp;
                    int parsedDelay = extractInt(Pattern.compile("delayMs\\s*=\\s*(\\d+)"), safe, -1);
                    if (parsedDelay >= 0 && s.configuredResetDelayMs < 0) s.configuredResetDelayMs = parsedDelay;
                    if (safe.contains("result=ok")) {
                        s.resetAttemptsPerGesture++;
                        s.dev2ResetDone = true;
                        s.resetCountPerGesture++;
                        s.resetReceiptMs = recvMs;
                        s.resetNormMs = normMs >= 0L ? normMs : recvMs;
                        s.resetEpochId = epochId;
                        if (rawLogMs >= 0L) s.resetRawMonoMs = rawLogMs;
                    } else if (safe.contains("result=fail")) {
                        s.resetAttemptsPerGesture++;
                    }
                }
                case POINTER_CHOREOGRAPHER_DRAG_END -> {
                    s.dragEndSeen = true;
                    if (s.lockReleaseReceiptMs < 0L) {
                        s.lockReleaseReceiptMs = recvMs;
                        s.lockReleaseNormMs = normMs >= 0L ? normMs : recvMs;
                        s.lockReleaseRawMonoMs = rawLogMs;
                        s.lockReleaseEpochId = epochId;
                    }
                }
                case WM_DRAG_START -> {
                    s.wmDragStartObserved = true;
                    if (s.wmDragStartReceiptMs < 0L) {
                        s.wmDragStartReceiptMs = recvMs;
                        s.wmDragStartNormMs = normMs >= 0L ? normMs : recvMs;
                        s.wmDragStartRawMonoMs = rawLogMs;
                        s.wmDragStartEpochId = epochId;
                    }
                }
                case WM_DRAG_END -> {
                    // DEV11 Bug A/B fix: Freeze terminal drag event on the FIRST matched WM_DRAG_END!
                    if (!s.wmDragTerminalFrozen) {
                        s.wmDragTerminalFrozen = true;
                        s.wmDragEnded = true;
                        s.wmDragEndReceiptMs = recvMs;
                        s.wmDragEndNormMs = normMs >= 0L ? normMs : recvMs;
                        s.wmDragEndEpochId = epochId;
                        if (rawLogMs >= 0L) s.wmDragEndRawMonoMs = rawLogMs;
                        if (srcDisp >= 0) {
                            s.dragEndDisplayId = srcDisp;
                            s.displayAtNativeDragEnd = srcDisp;
                        }
                    }
                }
                case SNAP_INDICATOR_CREATED -> s.snapCreated = true;
                case SNAP_REQUESTED -> s.snapRequested = true;
                case SNAP_COMMITTED -> { s.snapCommitted = true; s.sourceSnapOutcome = "EDGE_TILING_COMMITTED"; }
                case MAXIMIZE_COMMITTED -> { s.snapCommitted = true; s.sourceSnapOutcome = "MAXIMIZED"; }
                case ACTION_CANCEL_OBSERVED -> s.actionCancelObserved = true;
                case ACTION_UP_OBSERVED -> s.actionUpObserved = true;
                case POINTER_DISPLAY_CHANGED -> s.addCrossing(srcDisp, dstDisp, normMs, rawLogMs, recvMs, epochId);
                case NATIVE_MOVE_REQUESTED -> {
                    s.nativeMoveRequested = true;
                    if (srcDisp >= 0 && s.requestedMoveTargetDisplayId < 0) {
                        s.requestedMoveTargetDisplayId = srcDisp;
                    }
                }
                case DESK_ACTIVATION_OBSERVED -> {
                    if (taskId > 0 && s.actualTaskDeskId <= 0) s.actualTaskDeskId = taskId;
                }
                case TRANSITION_STARTED -> {
                    if (trId > 0) {
                        if (s.boundsRestoreTransitionId <= 0 && safe.toLowerCase(Locale.ROOT).contains("restore")) {
                            s.boundsRestoreTransitionId = trId;
                        } else if (s.nativeMoveRequested && s.nativeTransferTransitionId <= 0) {
                            s.nativeTransferTransitionId = trId;
                        }
                    }
                }
                case TRANSITION_FINISHED -> {
                    if (trId > 0 && trId == s.boundsRestoreTransitionId) {
                        s.boundsRestoreTransitionFinished = true;
                    } else if (trId > 0 && (trId == s.nativeTransferTransitionId || s.nativeReparentObserved)) {
                        s.nativeTransitionFinished = true;
                        if (!s.nativeTransferCommitted && s.nativeMoveRequested && !s.sameDisplayFallback
                                && s.requestedMoveTargetDisplayId >= 0
                                && s.requestedMoveTargetDisplayId != s.sourceDisplayId) {
                            s.nativeReparentObserved = true;
                            s.nativeTransferCommitted = true;
                            s.displayAfterTransferCommit = s.requestedMoveTargetDisplayId;
                            s.actualTaskDisplayId = s.requestedMoveTargetDisplayId;
                        }
                    } else if (safe.toLowerCase(Locale.ROOT).contains("restore")) {
                        s.boundsRestoreTransitionFinished = true;
                    }
                }
                case TASK_DISPLAY_CHANGED -> {
                    if (safe.contains("display_move(") || safe.contains("handleMoveTaskToDisplay")
                            || safe.contains("verified_by_hierarchy")) {
                        if (s.identifiedTaskId <= 0 || taskId <= 0 || taskId == s.identifiedTaskId) {
                            if (!s.nativeTransferCommitted) {
                                s.nativeReparentObserved = true;
                                s.nativeTransferCommitted = true;
                                if (dstDisp >= 0) {
                                    s.displayAfterTransferCommit = dstDisp;
                                    s.actualTaskDisplayId = dstDisp;
                                }
                                if (trId > 0 && s.nativeTransferTransitionId <= 0) s.nativeTransferTransitionId = trId;
                            } else if (dstDisp >= 0 && dstDisp != s.displayAfterTransferCommit) {
                                // DEV11: Preserve confirmed historical transfer; track later app launch separately!
                                s.laterTaskDisplay = dstDisp;
                            }
                        }
                    }
                }
                default -> {}
            }
        }
        if (events.size() >= MAX_TIMELINE_EVENTS) events.removeFirst();
        events.addLast(new TimelineEvent(sid, normMs, rawLogMs, recvMs, lagMs, epochId, type, srcDisp, dstDisp, taskId, trId, safe));
    }

    private void archiveCurrentSessionLocked() {
        SessionState s = currentSession;
        if (s == null || s.archived) return;
        s.completed = true;
        s.archived = true;
        if (sessionHistory.size() >= MAX_SESSION_HISTORY) sessionHistory.removeFirst();
        sessionHistory.addLast(s.toSummary());
    }

    synchronized OutcomeSummary outcomeSummary() {
        if (currentSession != null) return currentSession.toSummary();
        if (!sessionHistory.isEmpty()) return sessionHistory.peekLast();
        return new OutcomeSummary(0L, -1, "UNKNOWN", -1, -1, -1, -1, -1, -1,
                -1, -1, -1,
                "UNKNOWN", 0, 0, "none", -1, TriState.UNKNOWN, TriState.UNKNOWN, TriState.UNKNOWN, -1L,
                0, 0, -1L, -1L, -1, -1L, -1L, -1L, -1L,
                "UNKNOWN", "UNKNOWN", -1, false,
                "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN",
                TriState.UNKNOWN, TriState.UNKNOWN,
                "UNKNOWN", "UNKNOWN", "UNKNOWN",
                false, false, false, "UNKNOWN",
                -1, false, 0,
                false, false, -1, false,
                false, false, false, false,
                "UNKNOWN", "UNKNOWN", "NONE",
                SessionConfigSnapshot.UNKNOWN,
                "UNVERIFIABLE", "NONE", "LOW", "NoDragSessionRecorded");
    }

    synchronized List<OutcomeSummary> snapshotSessionHistory() { return new ArrayList<>(sessionHistory); }
    synchronized List<TimelineEvent> snapshotEvents() { return new ArrayList<>(events); }
    synchronized List<BufferedLogLine> snapshotLogs() { return new ArrayList<>(logBuffer); }

    void startLogCollector() {
        if (!logRunning.compareAndSet(false, true)) return;
        recalibrateClockDirect();
        Thread t = new Thread(this::runLogCollector, "dex-snap-logcat");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        logThread = t;
        t.start();
    }

    void stopLogCollector() {
        logRunning.set(false);
        java.lang.Process p = logProcess;
        logProcess = null;
        if (p != null) { p.destroy(); if (p.isAlive()) p.destroyForcibly(); }
        logThread = null;
    }

    private void runLogCollector() {
        try {
            java.lang.Process p = new ProcessBuilder("/system/bin/logcat", "-T", "1", "-v", "monotonic")
                    .redirectErrorStream(true).start();
            logProcess = p;
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (logRunning.get() && (line = reader.readLine()) != null) {
                    long recvMs = SystemClock.elapsedRealtime();
                    if (!RELEVANT_LOG_LINE.matcher(line).find()) continue;
                    ingestLogLine(line, parseMonotonicMs(line), recvMs);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            logRunning.set(false);
            java.lang.Process p = logProcess;
            logProcess = null;
            if (p != null) { p.destroy(); if (p.isAlive()) p.destroyForcibly(); }
        }
    }

    private static boolean isPhoneTouchscreenOrUnrelated(String line, int srcDisp, SessionState s) {
        if (TOUCH_FINGER_PATTERN.matcher(line).find()) return true;
        if (s != null && srcDisp == Display.DEFAULT_DISPLAY
                && s.sourceDisplayId > Display.DEFAULT_DISPLAY
                && s.intendedTargetDisplayId != Display.DEFAULT_DISPLAY) {
            return true;
        }
        return false;
    }

    private static boolean isTaskScopedEvent(EventType type) {
        return type == EventType.WM_DRAG_START
                || type == EventType.WM_DRAG_END
                || type == EventType.MULTI_DISPLAY_MOVER_END
                || type == EventType.MULTI_DISPLAY_MOVER_UPDATE
                || type == EventType.ACTION_UP_OBSERVED
                || type == EventType.ACTION_CANCEL_OBSERVED
                || type == EventType.SNAP_REQUESTED
                || type == EventType.SNAP_COMMITTED
                || type == EventType.MAXIMIZE_COMMITTED
                || type == EventType.NATIVE_MOVE_REQUESTED
                || type == EventType.TASK_DISPLAY_CHANGED;
    }

    private static boolean isCorrelatedLateEvent(SessionState s, LogEvidence ev, long recvMs) {
        if (s == null || !s.wmDragEnded) return true;
        long sinceEnd = s.wmDragEndReceiptMs >= 0L ? (recvMs - s.wmDragEndReceiptMs) : 0L;
        if (ev == null) return sinceEnd <= LATE_EVIDENCE_WINDOW_MS;
        return switch (ev.type()) {
            case WM_DRAG_START, WM_DRAG_END, MULTI_DISPLAY_MOVER_UPDATE -> false;
            case POINTER_DISPLAY_CHANGED -> sinceEnd <= LATE_EVIDENCE_WINDOW_MS; // Recorded as postDragEndCrossingsIgnored only!
            case TRANSITION_FINISHED, TRANSACTION_READY -> {
                boolean matchesTr = ev.trId() > 0
                        && (ev.trId() == s.nativeTransferTransitionId || ev.trId() == s.boundsRestoreTransitionId);
                yield (matchesTr && sinceEnd <= COMPLETED_ARCHIVE_GRACE_MS)
                        || (sinceEnd <= LATE_EVIDENCE_WINDOW_MS && s.nativeMoveRequested);
            }
            case TASK_DISPLAY_CHANGED -> sinceEnd <= COMPLETED_ARCHIVE_GRACE_MS
                    && (!s.nativeTransferCommitted || (ev.taskId() > 0 && ev.taskId() == s.identifiedTaskId));
            case ACTION_UP_OBSERVED, ACTION_CANCEL_OBSERVED, MULTI_DISPLAY_MOVER_END,
                    NATIVE_MOVE_REQUESTED, DESK_ACTIVATION_OBSERVED, TRANSITION_STARTED,
                    SNAP_INDICATOR_RELEASED, SNAP_REQUESTED, SNAP_COMMITTED, MAXIMIZE_COMMITTED ->
                    sinceEnd <= LATE_EVIDENCE_WINDOW_MS;
            default -> false;
        };
    }

    synchronized void ingestLogLine(String line, long rawMonoMs, long recvMs) {
        if (line == null || line.isBlank()) return;
        String trimmed = compact(line, 280);
        String key = rawMonoMs + "|" + trimmed;
        if (key.equals(lastDedupeKey)) return;
        lastDedupeKey = key;

        var sample = clockSync.normalize(rawMonoMs, recvMs);
        LogEvidence ev = parseLogLineForEvidence(trimmed);
        RecoverySignalListener cb = listener;

        // Bug C guard: Auto-archive completed sessions once well past the late-evidence window so
        // unrelated logs arriving many seconds later (e.g. +98s in s#39) never contaminate them.
        if (currentSession != null && !currentSession.completed && currentSession.wmDragEnded
                && currentSession.wmDragEndReceiptMs >= 0L
                && (recvMs - currentSession.wmDragEndReceiptMs) > COMPLETED_ARCHIVE_GRACE_MS) {
            if (ev != null && ev.type() == EventType.TASK_DISPLAY_CHANGED
                    && currentSession.nativeTransferCommitted
                    && currentSession.identifiedTaskId > 0
                    && ev.taskId() == currentSession.identifiedTaskId
                    && ev.dstDisp() >= 0 && ev.dstDisp() != currentSession.displayAfterTransferCommit) {
                currentSession.laterTaskDisplay = ev.dstDisp();
            }
            archiveCurrentSessionLocked();
        }

        // Attach to active native drag session even after PointerChoreographer drag-lock release!
        long sid = (currentSession != null && !currentSession.completed) ? currentSession.id : 0L;

        // Bug B guard: Resize gestures (ctrlType > 0, e.g. ctrlType=10) MUST NEVER contaminate a caption move drag!
        if (ev != null && ev.type() == EventType.WM_DRAG_START && ev.ctrlType() > 0) {
            activeResizeTaskId = ev.taskId();
            sid = 0L;
        } else if (ev != null && ev.type() == EventType.WM_DRAG_END) {
            boolean isResizeEnd = ev.ctrlType() > 0
                    || (activeResizeTaskId > 0 && ev.taskId() == activeResizeTaskId
                    && (currentSession == null || currentSession.identifiedTaskId != activeResizeTaskId));
            if (isResizeEnd) {
                if (ev.taskId() <= 0 || ev.taskId() == activeResizeTaskId) activeResizeTaskId = -1;
                sid = 0L;
            }
        }

        // Bug A guard: New caption WM_DRAG_START (ctrlType == 0) after current session already ended
        // MUST freeze/archive the old session and start its own pending candidate context!
        if (ev != null && ev.type() == EventType.WM_DRAG_START && ev.taskId() > 0 && ev.ctrlType() == 0) {
            if (currentSession != null && !currentSession.completed && currentSession.wmDragEnded) {
                archiveCurrentSessionLocked();
                sid = 0L;
            }
            boolean activeSame = currentSession != null && !currentSession.completed
                    && !currentSession.wmDragEnded
                    && (currentSession.identifiedTaskId <= 0 || currentSession.identifiedTaskId == ev.taskId());
            var cand = new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                    ev.taskId(), ev.srcDisp(), ev.ctrlType(), ev.bounds(), "freeform",
                    "ResizeTaskPositioner", sample.normalizedMs(), recvMs);
            if (!activeSame) {
                pendingCandidate = cand;
                sid = 0L;
                if (cb != null) cb.onDragCandidate(cand);
            } else {
                currentSession.identifiedTaskId = ev.taskId();
                currentSession.taskIdentificationSource = "ResizeTaskPositioner";
                if (currentSession.sourceDisplayId < 0 && ev.srcDisp() >= 0) currentSession.sourceDisplayId = ev.srcDisp();
                if ("UNKNOWN".equals(currentSession.originalBounds) && !"UNKNOWN".equals(ev.bounds())) {
                    currentSession.originalBounds = ev.bounds();
                }
                if (cb != null) cb.onTaskIdentifiedLate(sid, ev.taskId(), ev.srcDisp(), ev.ctrlType(), ev.bounds(), "ResizeTaskPositioner");
            }
        }

        // Apply strict session attribution filters when a session is open.
        if (sid > 0L && currentSession != null && !currentSession.completed) {
            SessionState s = currentSession;
            // Reject unrelated Launcher/QS/Recents/WAKE/OPEN/CLOSE shell events.
            boolean unrelatedShell = UNRELATED_SHELL_EVENT_PATTERN.matcher(trimmed).find();
            if (unrelatedShell) {
                boolean isCorrelatedTransfer = ev != null && (ev.type() == EventType.TASK_DISPLAY_CHANGED
                        || (ev.type() == EventType.TRANSITION_FINISHED
                        && ev.trId() > 0 && ev.trId() == s.nativeTransferTransitionId));
                if (!isCorrelatedTransfer) {
                    sid = 0L;
                } else if (ev.type() == EventType.TASK_DISPLAY_CHANGED && s.nativeTransferCommitted
                        && ev.taskId() > 0 && ev.taskId() == s.identifiedTaskId && ev.dstDisp() >= 0) {
                    if (ev.dstDisp() != s.displayAfterTransferCommit) {
                        s.laterTaskDisplay = ev.dstDisp();
                    }
                    sid = 0L;
                }
            }
            // Reject phone touchscreen (TOOL_TYPE_FINGER / displayId=0) events on external DeX drags.
            if (sid > 0L && ev != null
                    && (ev.type() == EventType.ACTION_UP_OBSERVED
                    || ev.type() == EventType.ACTION_CANCEL_OBSERVED
                    || ev.type() == EventType.ACTION_DOWN_OBSERVED)
                    && isPhoneTouchscreenOrUnrelated(trimmed, ev.srcDisp(), s)) {
                sid = 0L;
            }
            // Reject mismatched task IDs on task-scoped events (Bug B: task 54428 vs task 54562).
            if (sid > 0L && ev != null && isTaskScopedEvent(ev.type())
                    && ev.taskId() > 0 && s.identifiedTaskId > 0 && ev.taskId() != s.identifiedTaskId) {
                sid = 0L;
            }
            // Enforce strict late-evidence window after WM_DRAG_END (Bug A & Bug C).
            if (sid > 0L && s.wmDragEnded && !isCorrelatedLateEvent(s, ev, recvMs)) {
                sid = 0L;
            }
        }

        // Update rich session fields while preserving raw coordinates & indicator transitions.
        if (ev != null && currentSession != null && !currentSession.completed && sid == currentSession.id && sid > 0L) {
            SessionState s = currentSession;
            if (ev.type() == EventType.BOUNDS_RESTORE_DEFERRED) {
                s.boundsRestoreDeferredCount++;
                if (s.boundsRestoreDeferredFirstMs < 0) s.boundsRestoreDeferredFirstMs = rawMonoMs;
                s.boundsRestoreDeferredLastMs = rawMonoMs;
                if (s.boundsRestoreDeferredCount > 1) {
                    // Aggregate repetitive lines without polluting timeline spam.
                    return;
                }
            }
            if (ev.type() == EventType.BOUNDS_RESTORE_REQUEST && !"UNKNOWN".equals(ev.bounds())) {
                s.restoredBounds = ev.bounds();
            }
            if (ev.type() == EventType.WM_DRAG_END && !s.wmDragTerminalFrozen) {
                if (!"UNKNOWN".equals(ev.rawCoords())) {
                    s.rawDragEndCoords = ev.rawCoords();
                    s.dragEndCoordSpace = "RAW_WMSHELL_LOG";
                }
                if (ev.srcDisp() >= 0) {
                    s.dragEndDisplayId = ev.srcDisp();
                    s.displayAtNativeDragEnd = ev.srcDisp();
                }
            }
            if (ev.type() == EventType.MULTI_DISPLAY_MOVER_END) {
                if (ev.sameDisplayFallback()) s.sameDisplayFallback = true;
                if (!"UNKNOWN".equals(ev.bounds())) s.finalBounds = ev.bounds();
            }
            if (!"UNKNOWN".equals(ev.indicator()) && (!s.wmDragTerminalFrozen || "UNKNOWN".equals(s.finalSnapIndicator) || ev.type() == EventType.SNAP_INDICATOR_RELEASED)) {
                if (!s.dev2ResetDone) {
                    s.snapIndicatorBeforeReset = ev.indicator();
                } else {
                    s.snapIndicatorAfterReset = ev.indicator();
                }
                s.finalSnapIndicator = ev.indicator();
            }
            if (ev.type() == EventType.DESK_ACTIVATION_OBSERVED && ev.deskId() > 0) {
                s.actualTaskDeskId = ev.deskId();
            }
        }

        if (logBuffer.size() >= MAX_LOG_LINES) logBuffer.removeFirst();
        logBuffer.addLast(new BufferedLogLine(sid, sample.normalizedMs(), rawMonoMs, recvMs, sample.calibrationEpochId(), trimmed));

        if (ev != null) {
            boolean firstWmDragEnd = ev.type() == EventType.WM_DRAG_END
                    && currentSession != null && sid == currentSession.id && !currentSession.wmDragTerminalFrozen;
            recordLocked(sid, ev.type(), sample.normalizedMs(), rawMonoMs, recvMs, sample.estimatedDeliveryLatencyMs(),
                    sample.calibrationEpochId(), ev.srcDisp(), ev.dstDisp(), ev.taskId(), ev.trId(), ev.line());
            if (cb != null && sid > 0L) {
                if (ev.type() == EventType.SNAP_COMMITTED || ev.type() == EventType.MAXIMIZE_COMMITTED
                        || ev.type() == EventType.SNAP_REQUESTED) {
                    cb.onSnapOutcome(sid, ev.taskId(), ev.type().name(), ev.bounds());
                } else if (ev.type() == EventType.ACTION_CANCEL_OBSERVED) {
                    cb.onActionCancel(sid, recvMs);
                } else if (firstWmDragEnd) {
                    cb.onWmDragEnd(sid, ev.taskId(), ev.srcDisp(), recvMs,
                            currentSession != null && currentSession.snapCommitted);
                } else if (ev.type() == EventType.TASK_DISPLAY_CHANGED
                        && currentSession != null && currentSession.nativeReparentObserved) {
                    cb.onNativeTransferCommitted(sid, ev.taskId(), ev.srcDisp(), ev.dstDisp(),
                            currentSession.actualTaskDeskId);
                }
            }
            if (cb != null && ev.type() == EventType.DESK_ACTIVATION_OBSERVED
                    && ev.srcDisp() >= 0 && ev.deskId() > 0) {
                cb.onDeskActivated(ev.srcDisp(), ev.deskId());
            }
        }
    }

    static long parseMonotonicMs(String logcatLine) {
        if (logcatLine == null) return -1L;
        Matcher m = MONOTONIC_STAMP.matcher(logcatLine);
        if (!m.find()) return -1L;
        try {
            double s = Double.parseDouble(m.group(1).replace(',', '.'));
            return (Double.isFinite(s) && s >= 0.0) ? Math.round(s * 1000.0) : -1L;
        } catch (NumberFormatException ignored) { return -1L; }
    }

    static LogEvidence parseLogLineForEvidence(String line) {
        if (line == null || line.isBlank() || STACK_TRACE_REJECT_PATTERN.matcher(line).find()) return null;

        int taskId = extractInt(TASK_ID_PATTERN, line, -1);
        int ctrlType = extractInt(CTRL_TYPE_PATTERN, line, -1);
        int srcDisp = extractInt(DISPLAY_ID_PATTERN, line, -1);
        int deskId = extractInt(DESK_ID_PATTERN, line, -1);
        int trId = extractInt(TRANSITION_ID_PATTERN, line, -1);
        String indicator = extractGroup(INDICATOR_TYPE_PATTERN, line, "UNKNOWN");
        String restoredBounds = extractRestoredBounds(line);
        String bounds = !"UNKNOWN".equals(restoredBounds) ? restoredBounds : extractBounds(line);
        String rawCoords = extractRawCoords(line);
        boolean sameDisplay = line.toLowerCase(Locale.ROOT).contains("samedisplay=true")
                || line.toLowerCase(Locale.ROOT).contains("falling back to single-display move");
        String compactLine = compact(line, 200);

        // 1. Check ACTION_UP & ACTION_CANCEL FIRST so they are NEVER misclassified as WM_DRAG_START!
        if (ACTION_CANCEL_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.ACTION_CANCEL_OBSERVED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, sameDisplay, compactLine);
        }
        if (ACTION_UP_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.ACTION_UP_OBSERVED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, sameDisplay, compactLine);
        }

        // 2. PointerChoreographer cursor display crossing
        Matcher mc = MOVING_CURSOR_PATTERN.matcher(line);
        if (mc.find()) {
            return new LogEvidence(EventType.POINTER_DISPLAY_CHANGED, taskId, ctrlType,
                    safeParseInt(mc.group(1), srcDisp), safeParseInt(mc.group(2), -1),
                    deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }

        // 3. Verified task reparent pair display_move(tid=..., src->dst) or handleMoveTaskToDisplay
        Matcher dm = DISPLAY_MOVE_PAIR_PATTERN.matcher(line);
        if (dm.find()) {
            if (taskId <= 0 && dm.group(1) != null) taskId = safeParseInt(dm.group(1), -1);
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, ctrlType,
                    safeParseInt(dm.group(2), srcDisp), safeParseInt(dm.group(3), -1),
                    deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (HANDLE_MOVE_DISPLAY_PATTERN.matcher(line).find() && srcDisp >= 0) {
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, ctrlType,
                    -1, srcDisp, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }

        // 4. Bounds restore (aggregate deferred lines)
        if (BOUNDS_RESTORE_DEFERRED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.BOUNDS_RESTORE_DEFERRED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (BOUNDS_RESTORE_START_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.BOUNDS_RESTORE_REQUEST, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }

        // 5. WMShell move request vs desk activation vs transitions
        if (ADD_MOVE_REQUEST_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.NATIVE_MOVE_REQUESTED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (ADD_DESK_ACTIVATION_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.DESK_ACTIVATION_OBSERVED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (TRANSITION_FINISHED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TRANSITION_FINISHED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (TRANSACTION_READY_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TRANSACTION_READY, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (START_TRANSITION_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TRANSITION_STARTED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }

        // 6. MultiDisplayTaskMover
        if (MULTI_DISPLAY_MOVER_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.MULTI_DISPLAY_MOVER_END, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, sameDisplay, compactLine);
        }
        if (MULTI_DISPLAY_MOVER_UPDATE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.MULTI_DISPLAY_MOVER_UPDATE, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, sameDisplay, compactLine);
        }

        // 7. ResizeTaskPositioner / Touch drag start & end
        if (WM_DRAG_START_PATTERN.matcher(line).find()) {
            EventType type = ACTION_DOWN_PATTERN.matcher(line).find() && !line.contains("onDragPositioningStart")
                    ? EventType.ACTION_DOWN_OBSERVED : EventType.WM_DRAG_START;
            return new LogEvidence(type, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (WM_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.WM_DRAG_END, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }

        // 8. Visual snap indicator lifecycle
        if (SNAP_INDICATOR_CREATED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_CREATED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (SNAP_INDICATOR_RELEASED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_RELEASED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (SNAP_INDICATOR_SET_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_SET, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (SNAP_REQUESTED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_REQUESTED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (MAXIMIZE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.MAXIMIZE_COMMITTED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (SNAP_COMMITTED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_COMMITTED, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }

        // 9. PointerChoreographer drag-lock end (NOT equivalent to native drag end!)
        if (CHOREOGRAPHER_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.POINTER_CHOREOGRAPHER_DRAG_END, taskId, ctrlType, srcDisp, -1, deskId, trId, bounds, indicator, rawCoords, false, compactLine);
        }
        if (TASK_DISPLAY_CHANGE_REJECT_PATTERN.matcher(line).find()) {
            return null;
        }
        return null;
    }

    static String renderReport(
            String dev, String androidVer, String oneUi, int uid,
            String clockState, long topoGen, String displayDeskMap,
            String nativeTransferCap, String nativeContinuityCap, String slowFirstEdgeCap,
            String explicitTransferCap, String observedCrossings, String configuredRoutes,
            String mouseDev, String btnObs, String dev9Mode, String manualSummary,
            OutcomeSummary o, List<OutcomeSummary> history,
            List<TimelineEvent> timeline, List<BufferedLogLine> logs
    ) {
        return renderReport(
                dev, androidVer, oneUi, uid, clockState, topoGen, displayDeskMap,
                nativeTransferCap, nativeContinuityCap, slowFirstEdgeCap,
                explicitTransferCap, observedCrossings, configuredRoutes,
                mouseDev, btnObs, dev9Mode, manualSummary, Dev10Meta.DEV2_DEFAULT,
                o, history, timeline, logs);
    }

    static String renderReport(
            String dev, String androidVer, String oneUi, int uid,
            String clockState, long topoGen, String displayDeskMap,
            String nativeTransferCap, String nativeContinuityCap, String slowFirstEdgeCap,
            String explicitTransferCap, String observedCrossings, String configuredRoutes,
            String mouseDev, String btnObs, String dev9Mode, String manualSummary,
            Dev10Meta d10,
            OutcomeSummary o, List<OutcomeSummary> history,
            List<TimelineEvent> timeline, List<BufferedLogLine> logs
    ) {
        Dev10Meta meta = d10 == null ? Dev10Meta.DEV2_DEFAULT : d10;
        // Deduplicate active + archived sessions by dragSessionId for honest aggregate counts.
        java.util.LinkedHashMap<Long, OutcomeSummary> allSessions = new java.util.LinkedHashMap<>();
        if (history != null) {
            for (OutcomeSummary h : history) {
                if (h != null && h.dragSessionId() > 0L) allSessions.put(h.dragSessionId(), h);
            }
        }
        if (o != null && o.dragSessionId() > 0L) {
            allSessions.put(o.dragSessionId(), o);
        }
        int cancelCount = 0;
        int snapFailureCount = 0;
        int continuityCount = 0;
        int transferConfirmedCount = 0;
        int sameDisplayDropCount = 0;
        boolean logVerifiedContinuity = false;
        java.util.LinkedHashMap<String, int[]> groupedStats = new java.util.LinkedHashMap<>();
        int unknownConfigCount = 0;
        for (OutcomeSummary s : allSessions.values()) {
            String v = s.finalVerdict();
            boolean isCancel = "EARLY_NATIVE_CANCEL_CONFIRMED".equals(v) || "EARLY_NATIVE_DRAG_TERMINATION".equals(v);
            boolean isSnap = "SOURCE_EDGE_SNAP_COMMITTED".equals(v);
            boolean isTransfer = "NATIVE_TRANSFER_CONFIRMED".equals(v);
            boolean isCont = "NATIVE_CONTINUITY_OBSERVED".equals(v);
            boolean isSameDrop = "NATIVE_SAME_DISPLAY_DROP".equals(v) || "NATIVE_SOURCE_DROP_CONFIRMED".equals(v);
            if (isCancel) cancelCount++;
            if (isSnap) snapFailureCount++;
            if (isCont) continuityCount++;
            if (isTransfer) transferConfirmedCount++;
            if (isSameDrop) sameDisplayDropCount++;
            if (isTransfer || isCont || s.totalPointerCrossings() >= 2) logVerifiedContinuity = true;
            SessionConfigSnapshot sc = s.configSnapshot();
            if (sc == null || !sc.known()) {
                unknownConfigCount++;
            } else {
                // [total, transfers, continuity, sameDisplayDrops, earlyCancels, sourceSnaps]
                int[] row = groupedStats.computeIfAbsent(sc.configGroupKey(), k -> new int[6]);
                row[0]++;
                if (isTransfer) row[1]++;
                if (isCont) row[2]++;
                if (isSameDrop) row[3]++;
                if (isCancel) row[4]++;
                if (isSnap) row[5]++;
            }
        }

        Dev12IndependentMeta ind = meta.independentMeta() == null ? Dev12IndependentMeta.DEFAULT : meta.independentMeta();
        String effRoute = (ind.effectiveResetRoute() == null || ind.effectiveResetRoute().isEmpty())
                ? meta.effectiveResetTarget() : ind.effectiveResetRoute();
        String effCfg = meta.effectiveResetTriggerMode() + "+" + effRoute
                + (meta.resetDeviceDisplayId() >= 0 ? "(d" + meta.resetDeviceDisplayId() + ")" : "(dUNKNOWN)");
        String routeEvidence = "verified=" + (meta.resetRouteVerified() ? "TRUE" : "FALSE")
                + " reg=" + (meta.virtualDeviceRegistered() ? "TRUE" : "FALSE")
                + " assoc=" + (meta.virtualDeviceAssociated() ? "TRUE" : "FALSE")
                + " uid=" + meta.resetDeviceDisplayUniqueId()
                + " fail=" + (meta.resetRouteFailureReason().isEmpty() ? "NONE" : meta.resetRouteFailureReason());
        String indInTopo = ind.independentResetDisplayInPointerTopology() == null
                ? "UNKNOWN" : (ind.independentResetDisplayInPointerTopology() ? "TRUE" : "FALSE");
        String dev2Status = ind.dev2BaselineForced()
                ? "DEV2_FORCED_UNCHANGED"
                : ("dev2_external".equals(effRoute) || "external".equals(effRoute)) ? "UNCHANGED" : "PROTECTED_BASELINE_AVAILABLE";

        StringBuilder sb = new StringBuilder(24_576);
        sb.append("=== DEV12 NATIVE DRAG CONTINUITY REPORT ===\n");
        sb.append("ModuleVersion=").append(MODULE_VERSION).append('\n');
        sb.append("BuildRevision=").append(meta.buildRevision()).append('\n');
        sb.append("PhonePointerEnabled=").append(meta.phonePointerEnabled()).append('\n');
        sb.append("PhoneInPointerTopology=").append(meta.phoneInPointerTopology()).append('\n');
        sb.append("EffectiveResetTriggerMode=").append(meta.effectiveResetTriggerMode()).append('\n');
        sb.append("EffectiveResetRoute=").append(effRoute).append('\n');
        sb.append("EffectiveDragConfiguration=").append(effCfg).append('\n');
        sb.append("ProtectedDev11Mechanism=uinput_edge_display0_rel_x_1_0ms\n");
        sb.append("ResetDeviceDisplayId=").append(meta.resetDeviceDisplayId() >= 0 ? meta.resetDeviceDisplayId() : "UNKNOWN").append('\n');
        sb.append("ResetDeviceDisplayUniqueId=").append(meta.resetDeviceDisplayUniqueId()).append('\n');
        sb.append("ResetRouteVerified=").append(meta.resetRouteVerified() ? "TRUE" : "FALSE").append('\n');
        sb.append("ResetRouteFailureReason=").append(meta.resetRouteFailureReason().isEmpty() ? "NONE" : meta.resetRouteFailureReason()).append('\n');
        sb.append("ResetRouteVerificationEvidence=").append(routeEvidence).append('\n');
        sb.append("IndependentResetDisplayStatus=").append(ind.independentResetDisplayStatus()).append('\n');
        sb.append("IndependentResetDisplayType=").append(ind.independentResetDisplayType()).append('\n');
        sb.append("IndependentResetDisplayId=").append(ind.independentResetDisplayId() >= 0 ? ind.independentResetDisplayId() : "NONE").append('\n');
        sb.append("IndependentResetDisplayUniqueId=").append(ind.independentResetDisplayUniqueId().isEmpty() ? "NONE" : ind.independentResetDisplayUniqueId()).append('\n');
        sb.append("IndependentResetDisplayOwnedByModule=").append(ind.independentResetDisplayOwnedByModule() ? "TRUE" : "FALSE").append('\n');
        sb.append("IndependentResetDisplayInPointerTopology=").append(indInTopo).append('\n');
        sb.append("IndependentResetDisplayAssociationVerified=").append(ind.independentResetDisplayAssociationVerified() ? "TRUE" : "FALSE").append('\n');
        sb.append("PhaseADiscoveredCandidates=").append(ind.phaseADiscoveredCandidates()).append('\n');
        sb.append("PhoneDisplayPowerState=").append(meta.phoneDisplayPowerState()).append('\n');
        sb.append("PhonePowerStateBeforeReset=").append(meta.phonePowerStateBeforeReset()).append('\n');
        sb.append("PhonePowerStateAfterReset=").append(meta.phonePowerStateAfterReset()).append('\n');
        sb.append("PhoneScreenWakeObserved=").append(meta.phoneScreenWakeObserved() ? "TRUE" : "FALSE").append('\n');
        sb.append("PhoneWakeTransitionObserved=").append(meta.phoneWakeTransitionObserved() ? "TRUE" : "FALSE").append('\n');
        sb.append("PhoneWakeTransitionTimestamp=").append(meta.phoneWakeTransitionTimestampMs() >= 0 ? meta.phoneWakeTransitionTimestampMs() + "ms" : "NONE").append('\n');
        sb.append("PhoneWakeCorrelation=").append(meta.phoneWakeCorrelation()).append('\n');
        sb.append("PhoneWakeCauseConfidence=").append(meta.phoneWakeCauseConfidence()).append('\n');
        sb.append("VirtualMouseDeviceId=").append(meta.virtualMouseDeviceId() >= 0 ? meta.virtualMouseDeviceId() : "UNKNOWN").append('\n');
        sb.append("PhysicalMouseDeviceId=").append(meta.physicalMouseDeviceId() >= 0 ? meta.physicalMouseDeviceId() : "UNKNOWN").append('\n');
        sb.append("Device=").append(dev).append('\n');
        sb.append("AndroidVersion=").append(androidVer).append('\n');
        sb.append("OneUiPlatform=").append(oneUi).append('\n');
        sb.append("ShizukuUid=").append(uid).append('\n');
        sb.append("DEV2RegressionStatus=").append(dev2Status).append('\n');
        sb.append("ClockCalibrationState=").append(clockState).append('\n');
        sb.append("TopologyGeneration=").append(topoGen).append('\n');
        sb.append("DisplayDeskMap=").append(displayDeskMap).append('\n');
        sb.append("NativeDragCapability=").append(nativeTransferCap).append('\n');
        sb.append("NativeDragContinuityObserved=").append(nativeContinuityCap).append('\n');
        sb.append("LogVerifiedCrossDisplayContinuity=").append(logVerifiedContinuity ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("SlowFirstEdgeCrossingStatus=").append(slowFirstEdgeCap).append('\n');
        sb.append("NativeExactTransferCapability=").append(nativeTransferCap).append('\n');
        sb.append("ExplicitExactTransferCapability=").append(explicitTransferCap).append('\n');
        sb.append("ResetCancellationCount=").append(cancelCount).append('\n');
        sb.append("SourceSnapFailureCount=").append(snapFailureCount).append('\n');
        sb.append("NativeContinuityCount=").append(continuityCount).append('\n');
        sb.append("NativeTransferConfirmedCount=").append(transferConfirmedCount).append('\n');
        sb.append("SameDisplayDropCount=").append(sameDisplayDropCount).append('\n');
        sb.append("ObservedPointerCrossings=").append(observedCrossings).append('\n');
        sb.append("HistoricalPointerCrossings=").append(meta.historicalCrossings()).append('\n');
        sb.append("ConfiguredExplicitRoutes=").append(configuredRoutes).append('\n');
        sb.append("PhysicalMouseDevice=").append(mouseDev).append('\n');
        sb.append("PhysicalButtonObserver=").append(btnObs).append('\n');
        sb.append("PhysicalButtonContinuityVerified=UNKNOWN\n");
        sb.append("LatestManualTransfer=").append(manualSummary).append("\n\n");

        sb.append("DragSessionId=").append(o.dragSessionId() > 0 ? "s#" + o.dragSessionId() : "NONE").append('\n');
        sb.append("SessionConfigurationSnapshot=").append(o.configSnapshot() != null ? o.configSnapshot().formatCompact() : "UNKNOWN").append('\n');
        sb.append("IdentifiedTaskId=").append(o.identifiedTaskId() > 0 ? o.identifiedTaskId() : "UNKNOWN").append('\n');
        sb.append("TaskIdentificationSource=").append(o.taskIdentificationSource()).append('\n');
        sb.append("SourceDisplayId=").append(o.sourceDisplayId() >= 0 ? o.sourceDisplayId() : "UNKNOWN").append('\n');
        sb.append("SourceDeskId=").append(o.sourceDeskId() > 0 ? o.sourceDeskId() : "UNKNOWN").append('\n');
        sb.append("IntendedTargetDisplayId=").append(o.intendedTargetDisplayId() >= 0 ? o.intendedTargetDisplayId() : "UNKNOWN").append('\n');
        sb.append("ResolvedTargetDeskId=").append(o.resolvedTargetDeskId() > 0 ? o.resolvedTargetDeskId() : "UNKNOWN").append('\n');
        sb.append("ActualTaskDisplayId=").append(o.actualTaskDisplayId() >= 0 ? o.actualTaskDisplayId() : "UNKNOWN").append('\n');
        sb.append("ActualTaskDeskId=").append(o.actualTaskDeskId() > 0 ? o.actualTaskDeskId() : "UNKNOWN").append('\n');
        sb.append("DisplayAtNativeDragEnd=").append(o.displayAtNativeDragEnd() >= 0 ? o.displayAtNativeDragEnd() : "UNKNOWN").append('\n');
        sb.append("DisplayAfterTransferCommit=").append(o.displayAfterTransferCommit() >= 0 ? o.displayAfterTransferCommit() : "UNKNOWN").append('\n');
        sb.append("LaterTaskDisplay=").append(o.laterTaskDisplay() >= 0 ? o.laterTaskDisplay() : "NONE").append('\n');
        sb.append("ResetAttemptsPerGesture=").append(o.resetAttemptsPerGesture()).append('\n');
        sb.append("ResetCountPerGesture=").append(o.resetCountPerGesture()).append('\n');
        sb.append("ConfiguredResetDelayMs=").append(o.configuredResetDelayMs() >= 0 ? o.configuredResetDelayMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("WMDragStartToResetMs=").append(o.wmDragStartToResetMs() >= 0 ? o.wmDragStartToResetMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("PointerChoreographerStartToResetMs=").append(o.pointerChoreographerStartToResetMs() >= 0 ? o.pointerChoreographerStartToResetMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("DragStartToResetMs=").append(o.dragStartToResetMs() >= 0 ? o.dragStartToResetMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("ResetToPointerLockReleaseMs=").append(o.resetToPointerLockReleaseMs() >= 0 ? o.resetToPointerLockReleaseMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("ResetToFirstCrossingMs=").append(o.resetToFirstCrossingMs() >= 0 ? o.resetToFirstCrossingMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("ResetToNativeDragEndMs=").append(o.resetToNativeDragEndMs() >= 0 ? o.resetToNativeDragEndMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("PointerLockReleased=").append(o.pointerLockReleased()).append('\n');
        sb.append("FirstEdgeDirection=").append(o.firstCrossingDirection()).append('\n');
        sb.append("TotalPointerCrossings=").append(o.totalPointerCrossings()).append('\n');
        sb.append("PostDragEndCrossingsIgnored=").append(o.postDragEndCrossingsIgnored()).append('\n');
        sb.append("CrossingHistory=").append(o.crossingHistory()).append('\n');
        sb.append("LastPointerDisplay=").append(o.lastPointerDisplay() >= 0 ? "d" + o.lastPointerDisplay() : "UNKNOWN").append('\n');
        sb.append("PointerReturnedToSource=").append(o.pointerReturnedToSource()).append('\n');
        sb.append("NativeDragSurvivedFirstReset=").append(o.nativeDragSurvivedFirstReset()).append('\n');
        sb.append("NativeDragSurvivedFirstCrossing=").append(o.nativeDragSurvivedFirstCrossing()).append('\n');
        sb.append("PostResetNativeDragDuration=").append(o.postResetNativeDragDurationMs() >= 0 ? o.postResetNativeDragDurationMs() + "ms" : "UNKNOWN").append('\n');
        sb.append("RawNativeDragEndCoordinates=").append(o.rawNativeDragEndCoordinates()).append('\n');
        sb.append("NativeDragEndCoordinateSpace=").append(o.nativeDragEndCoordinateSpace()).append('\n');
        sb.append("NativeDragEndDisplayId=").append(o.nativeDragEndDisplayId() >= 0 ? o.nativeDragEndDisplayId() : "UNKNOWN").append('\n');
        sb.append("SameDisplayFallbackObserved=").append(o.sameDisplayFallbackObserved() ? "TRUE" : "FALSE").append('\n');
        sb.append("OriginalTaskBounds=").append(o.originalTaskBounds()).append('\n');
        sb.append("RestoredTaskBounds=").append(o.restoredTaskBounds()).append('\n');
        sb.append("DestinationTaskBounds=").append(o.destinationTaskBounds()).append('\n');
        sb.append("FinalTaskBounds=").append(o.finalTaskBounds()).append('\n');
        sb.append("SnapIndicatorBeforeReset=").append(o.snapIndicatorBeforeReset()).append('\n');
        sb.append("SnapIndicatorAfterReset=").append(o.snapIndicatorAfterReset()).append('\n');
        sb.append("FinalSnapIndicator=").append(o.finalSnapIndicator()).append('\n');
        sb.append("SnapIndicatorCreated=").append(o.snapIndicatorCreated() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("SnapRequested=").append(o.snapRequested() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("SnapCommitted=").append(o.snapCommitted() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("SourceSnapCommitted=").append(o.snapCommitted() ? "TRUE" : "FALSE").append('\n');
        sb.append("SourceSnapOutcome=").append(o.sourceSnapOutcome()).append('\n');
        sb.append("BoundsRestoreTransitionId=").append(o.boundsRestoreTransitionId() > 0 ? o.boundsRestoreTransitionId() : "NONE").append('\n');
        sb.append("BoundsRestoreTransitionFinished=").append(o.boundsRestoreTransitionFinished() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("BoundsRestoreDeferredCount=").append(o.boundsRestoreDeferredCount()).append('\n');
        sb.append("NativeMoveRequested=").append(o.nativeMoveRequested() ? "TRUE" : "FALSE").append('\n');
        sb.append("NativeReparentObserved=").append(o.nativeReparentObserved() ? "TRUE" : "FALSE").append('\n');
        sb.append("NativeTransferVerified=").append(o.nativeReparentObserved() && o.nativeTransitionFinished() ? "TRUE" : (o.nativeReparentObserved() ? "PENDING_FINISH" : "FALSE")).append('\n');
        sb.append("NativeTransferTransitionId=").append(o.nativeTransferTransitionId() > 0 ? o.nativeTransferTransitionId() : "NONE").append('\n');
        sb.append("NativeTransitionFinished=").append(o.nativeTransitionFinished() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("ActionCancelObserved=").append(o.actionCancelObserved() ? "TRUE" : "FALSE").append('\n');
        sb.append("ActionUpObserved=").append(o.actionUpObserved() ? "TRUE" : "FALSE").append('\n');
        sb.append("DEV9InterventionExecuted=").append(o.dev9InterventionExecuted() ? "TRUE" : "FALSE").append('\n');
        sb.append("ExplicitTransferCommandExecuted=").append(o.explicitTransferCommandExecuted() ? "TRUE" : "FALSE").append('\n');
        sb.append("TopologyBeforeDrag=").append(o.topologyBeforeDrag()).append('\n');
        sb.append("TopologyAfterDrag=").append(o.topologyAfterDrag()).append('\n');
        sb.append("TopologyInvalidationReason=").append(o.topologyInvalidationReason()).append('\n');
        sb.append("FinalVerdict=").append(o.finalVerdict()).append('\n');
        sb.append("FailureClassification=").append(o.failureClassification()).append('\n');
        sb.append("EvidenceConfidence=").append(o.evidenceConfidence()).append('\n');
        sb.append("UnresolvedFields=").append(o.unresolvedFields()).append("\n\n");

        if (!groupedStats.isEmpty() || unknownConfigCount > 0) {
            sb.append("=== CONFIGURATION-GROUPED SESSION STATS ===\n");
            for (var entry : groupedStats.entrySet()) {
                int[] r = entry.getValue();
                appendSafe(sb, "- " + entry.getKey() + ": total=" + r[0]
                        + " transfers=" + r[1] + " continuity=" + r[2]
                        + " sameDisplayDrops=" + r[3] + " earlyCancels=" + r[4]
                        + " sourceSnaps=" + r[5] + "\n");
            }
            if (unknownConfigCount > 0) {
                appendSafe(sb, "- UNKNOWN_CONFIG: total=" + unknownConfigCount
                        + " (excluded from configuration-specific rates)\n");
            }
            sb.append('\n');
        }

        if (history != null && !history.isEmpty()) {
            sb.append("=== SESSION HISTORY (").append(history.size()).append(") ===\n");
            for (OutcomeSummary h : history) {
                String cfgTag = h.configSnapshot() != null ? h.configSnapshot().configGroupKey() : "UNKNOWN";
                String resetDispTag = (h.configSnapshot() != null && h.configSnapshot().known() && h.configSnapshot().resetDeviceDisplayId() >= 0)
                        ? "d" + h.configSnapshot().resetDeviceDisplayId() : "d?";
                appendSafe(sb, "- s#" + h.dragSessionId()
                        + " cfg=" + cfgTag + "(" + resetDispTag + ")"
                        + " task=" + (h.identifiedTaskId() > 0 ? h.identifiedTaskId() : "UNKNOWN")
                        + " resets=" + h.resetCountPerGesture() + "/" + h.resetAttemptsPerGesture()
                        + " first=" + h.firstCrossingDirection() + " crossings=" + h.totalPointerCrossings()
                        + " survived=" + h.nativeDragSurvivedFirstReset()
                        + " dur=" + (h.postResetNativeDragDurationMs() >= 0 ? h.postResetNativeDragDurationMs() + "ms" : "UNKNOWN")
                        + " ind=" + h.finalSnapIndicator()
                        + " verdict=" + h.finalVerdict() + "\n");
            }
            sb.append('\n');
        }

        sb.append("=== TIMELINE (").append(timeline.size()).append(") ===\n");
        for (TimelineEvent ev : timeline) {
            if (!appendSafe(sb, "- " + ev.format() + "\n")) break;
        }
        sb.append("\n=== FILTERED LOGCAT (").append(logs.size()).append(") ===\n");
        for (BufferedLogLine l : logs) {
            if (!appendSafe(sb, l.format() + "\n")) break;
        }
        return sb.toString();
    }

    String buildReport(
            DisplayTopologyRegistry topology,
            TargetDeskResolver deskResolver,
            EdgeSnapRecoveryStateMachine.Snapshot fsmSnap,
            PhysicalButtonStateObserver btnObs,
            Dev10Meta d10
    ) {
        recalibrateClockDirect();
        var bs = btnObs.snapshot();
        return renderReport(
                safeStr(() -> Build.MANUFACTURER + " " + Build.MODEL),
                safeStr(() -> Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"),
                readOneUiPlatform(),
                safeInt(Process::myUid, -1),
                clockSync.formatStatus(),
                topology != null ? topology.generation() : 0L,
                deskResolver != null ? deskResolver.formatDisplayDeskMap() : "none",
                fsmSnap.nativeTransferCapability().name(),
                fsmSnap.nativeContinuityCapability().name(),
                fsmSnap.slowFirstEdgeCapability().name(),
                fsmSnap.explicitShellTransferCapability().name(),
                topology != null ? topology.formatObservedCrossingsSummary() : "none",
                topology != null ? topology.formatRoutesSummary() : "none",
                bs.physicalDeviceSummary(),
                btnObs.formatSummary(),
                fsmSnap.mode().name(),
                latestManualTransferSummary,
                d10,
                outcomeSummary(),
                snapshotSessionHistory(),
                snapshotEvents(),
                snapshotLogs());
    }

    private static String extractBounds(String line) {
        Matcher m = RECT_PATTERN.matcher(line);
        return m.find() ? "Rect(" + m.group(1) + "," + m.group(2) + "-" + m.group(3) + "," + m.group(4) + ")" : "UNKNOWN";
    }

    private static String extractRestoredBounds(String line) {
        Matcher m = RESTORED_BOUNDS_PATTERN.matcher(line);
        return m.find() ? "Rect(" + m.group(1) + "," + m.group(2) + "-" + m.group(3) + "," + m.group(4) + ")" : "UNKNOWN";
    }

    private static String extractRawCoords(String line) {
        Matcher xm = COORD_X_PATTERN.matcher(line);
        Matcher ym = COORD_Y_PATTERN.matcher(line);
        if (xm.find() && ym.find()) {
            return "x=" + xm.group(1) + ", y=" + ym.group(1);
        }
        return "UNKNOWN";
    }

    private static String extractGroup(Pattern p, String line, String fallback) {
        Matcher m = p.matcher(line);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : fallback;
    }

    private static int extractInt(Pattern p, String line, int fallback) {
        Matcher m = p.matcher(line);
        return m.find() ? safeParseInt(m.group(1), fallback) : fallback;
    }

    private static int safeParseInt(String s, int fallback) {
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return fallback; }
    }

    private static boolean appendSafe(StringBuilder sb, String line) {
        if (sb.length() + line.length() > MAX_REPORT_CHARS - 300) return false;
        sb.append(line);
        return true;
    }

    private static String compact(String text, int maxLen) {
        String single = text.replace('\r', ' ').replace('\n', ' ').trim();
        return single.length() <= maxLen ? single : single.substring(0, maxLen) + "…";
    }

    private static String readOneUiPlatform() {
        try { return Integer.toString(Build.VERSION.class.getField("SEM_PLATFORM_INT").getInt(null)); }
        catch (Throwable ignored) { return "unknown"; }
    }

    private static String safeStr(java.util.concurrent.Callable<String> fn) {
        try { String v = fn.call(); return v == null ? "unknown" : v; } catch (Throwable ignored) { return "unknown"; }
    }

    private static int safeInt(java.util.concurrent.Callable<Integer> fn, int fallback) {
        try { Integer v = fn.call(); return v == null ? fallback : v; } catch (Throwable ignored) { return fallback; }
    }
}
