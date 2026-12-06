import com.xiaoti.auto.automation.RunnerPolicy;
import com.xiaoti.auto.automation.RunnerPolicy.AdvanceDecision;
import com.xiaoti.auto.automation.RunnerPolicy.LoopSpec;
import com.xiaoti.auto.automation.RunnerPolicy.PauseReason;
import com.xiaoti.auto.automation.RunnerPolicy.PostTapRepeatDecision;
import com.xiaoti.auto.automation.RunnerPolicy.RepeatKind;
import com.xiaoti.auto.automation.RunnerPolicy.ResumeAction;
import com.xiaoti.auto.automation.RunnerPolicy.RoiPixelRect;
import com.xiaoti.auto.automation.RunnerPolicy.SyncResult;
import kotlin.Pair;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JVM 逻辑单元测试（零 Android / 零 JUnit 依赖，直接针对编译后的 RunnerPolicy.class 运行）。
 *
 * 运行方式：
 *   javac -cp "app\build\tmp\kotlin-classes\debug;<kotlin-stdlib.jar>" tools\logic-tests\RunnerPolicyTest.java
 *   java  -cp "app\build\tmp\kotlin-classes\debug;<kotlin-stdlib.jar>;tools\logic-tests" RunnerPolicyTest
 */
public class RunnerPolicyTest {
    private static int passed = 0;

    private static void check(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("PASS: " + name);
    }

    public static void main(String[] args) {
        RunnerPolicy P = RunnerPolicy.INSTANCE;

        // ── 1. Timeout policy ──
        check("timeout=0 never times out even after 10 hours",
            !P.isTimedOut(0L, 36_000_000L, 0));
        check("timeout=45s not timed out at 44.9s",
            !P.isTimedOut(1000L, 45_900L, 45));
        check("timeout=45s times out at 45.0s",
            P.isTimedOut(1000L, 46_000L, 45));
        check("timeout clamped min 5s (passing 2 behaves as 5s)",
            !P.isTimedOut(0L, 4_999L, 2) && P.isTimedOut(0L, 5_000L, 2));

        // ── 2. Smart lookahead ──
        check("startup unlocated always looks ahead",
            P.shouldLookahead(false, 1, false, true));
        check("NOTIFY step with following steps looks ahead on tick 1",
            P.shouldLookahead(true, 1, true, true));
        check("TAP step looks ahead on tick 2, 4, not tick 1, 3",
            !P.shouldLookahead(true, 1, false, true)
                && P.shouldLookahead(true, 2, false, true)
                && !P.shouldLookahead(true, 3, false, true)
                && P.shouldLookahead(true, 4, false, true));
        check("last step (no following steps) does not look ahead once located",
            !P.shouldLookahead(true, 2, true, false));

        // ── 3. Lookahead candidate indices & loop boundary clamping ──
        List<String> steps = Arrays.asList("r1_lobby", "r2_station", "r3_bullet", "r4_craft", "r5_exit", "r6_done");
        Set<String> done = new HashSet<>(Collections.singletonList("r1_lobby"));
        List<Integer> candsForward = P.lookaheadCandidateIndices(1, steps, done, true, steps.size() - 1);
        check("located at index 1 only checks forward [2, 3, 4, 5]",
            candsForward.equals(Arrays.asList(2, 3, 4, 5)));
        List<Integer> candsClamped = P.lookaheadCandidateIndices(1, steps, done, true, 4);
        check("located inside loop [1..4] clamps lookahead to [2, 3, 4], never escaping to index 5",
            candsClamped.equals(Arrays.asList(2, 3, 4)));
        List<Integer> candsStartup = P.lookaheadCandidateIndices(0, steps, done, false, steps.size() - 1);
        check("unlocated skips done rules -> [1, 2, 3, 4, 5]",
            candsStartup.equals(Arrays.asList(1, 2, 3, 4, 5)));

        // ── 4. Progress sync ──
        SyncResult syncTapped = P.computeSyncJump(steps, "r3_bullet", true);
        check("sync jump to Step 3 (tapped) -> index=2, acted=true, done={r1,r2}",
            syncTapped != null
                && syncTapped.getNewIndex() == 2
                && syncTapped.getActed()
                && syncTapped.getDoneRuleIds().equals(new HashSet<>(Arrays.asList("r1_lobby", "r2_station"))));
        SyncResult syncRecOnly = P.computeSyncJump(steps, "r3_bullet", false);
        check("sync jump to Step 3 (recognize-only) -> index=2, acted=false",
            syncRecOnly != null && syncRecOnly.getNewIndex() == 2 && !syncRecOnly.getActed());
        check("sync jump to unknown rule returns null",
            P.computeSyncJump(steps, "non_existent", false) == null);

        // ── 5. Resume action disambiguation ──
        check("resume from NOTIFY_WAIT advances next step",
            P.resolveResumeAction(PauseReason.NOTIFY_WAIT) == ResumeAction.ADVANCE_NEXT_STEP);
        check("resume from TIMEOUT retries current step",
            P.resolveResumeAction(PauseReason.TIMEOUT) == ResumeAction.RETRY_CURRENT_STEP);
        check("resume from TAP_FAILED retries current step",
            P.resolveResumeAction(PauseReason.TAP_FAILED) == ResumeAction.RETRY_CURRENT_STEP);
        check("resume from MANUAL retries current step",
            P.resolveResumeAction(PauseReason.MANUAL) == ResumeAction.RETRY_CURRENT_STEP);

        // ── 6. ROI crop & full-frame center remapping ──
        RoiPixelRect roi = P.computeRoiRect(2048, 930, true, 0.5f, 0.5f, 0.9f, 0.9f);
        check("ROI applied cleanly inside 2048x930 landscape frame",
            roi.getApplied() && roi.getLeft() == 1024 && roi.getTop() == 465
                && roi.getWidth() == 819 && roi.getHeight() == 372);
        RoiPixelRect full = P.computeRoiRect(2048, 930, false, 0.5f, 0.5f, 0.9f, 0.9f);
        check("ROI disabled returns full frame with applied=false",
            !full.getApplied() && full.getLeft() == 0 && full.getWidth() == 2048 && full.getHeight() == 930);
        Pair<Float, Float> norm = P.remapCenterNorm(100, 50, 200, 150, roi.getLeft(), roi.getTop(), 2048, 930);
        check("ROI center remaps accurately to full-frame normalized coords",
            Math.abs(norm.getFirst() - (1174f / 2048f)) < 0.001f
                && Math.abs(norm.getSecond() - (565f / 930f)) < 0.001f);

        // ── 7. Stage 2: LoopBlock finite times=3 ──
        LoopSpec finiteLoop = new LoopSpec("lp1", "r2_station", "r5_exit", 3, "r_no_mat");
        List<LoopSpec> loops = Collections.singletonList(finiteLoop);
        check("findEnclosingLoop detects index 3 inside [1..4]",
            P.findEnclosingLoop(3, steps, loops) != null
                && P.findEnclosingLoop(3, steps, loops).getFirst().getId().equals("lp1"));
        check("findEnclosingLoop returns null outside loop (index 0 and 5)",
            P.findEnclosingLoop(0, steps, loops) == null
                && P.findEnclosingLoop(5, steps, loops) == null);

        Map<String, Integer> counts = new HashMap<>();
        // Round 1 end (index 4) -> loop back to index 1, count=1
        AdvanceDecision d1 = P.advanceStepIndex(4, steps, loops, counts);
        check("finite loop round 1 loops back to index 1 with count=1 and resets doneRules",
            d1.getLoopedBack()
                && d1.getNextIndex() == 1
                && d1.getCompletedRounds() == 1
                && d1.getResetDoneRuleIds().containsAll(Arrays.asList("r2_station", "r3_bullet", "r4_craft", "r5_exit")));
        // Round 2 end -> loop back to index 1, count=2
        AdvanceDecision d2 = P.advanceStepIndex(4, steps, loops, d1.getUpdatedLoopCounts());
        check("finite loop round 2 loops back to index 1 with count=2",
            d2.getLoopedBack() && d2.getNextIndex() == 1 && d2.getCompletedRounds() == 2);
        // Round 3 end -> exits loop to index 5 and clears count
        AdvanceDecision d3 = P.advanceStepIndex(4, steps, loops, d2.getUpdatedLoopCounts());
        check("finite loop round 3 exits to index 5 and clears loop counter",
            !d3.getLoopedBack() && d3.getNextIndex() == 5 && !d3.getUpdatedLoopCounts().containsKey("lp1"));

        // ── 8. Stage 2: Infinite loop times=0 ──
        LoopSpec infLoop = new LoopSpec("lp_inf", "r2_station", "r5_exit", 0, "r_no_mat");
        Map<String, Integer> infCounts = Collections.singletonMap("lp_inf", 99);
        AdvanceDecision dInf = P.advanceStepIndex(4, steps, Collections.singletonList(infLoop), infCounts);
        check("infinite loop times=0 still loops back after 100 rounds",
            dInf.getLoopedBack() && dInf.getNextIndex() == 1 && dInf.getCompletedRounds() == 100);

        // ── 9. Stage 2: Multi-template rotation (Bullet A -> B -> C -> A) ──
        check("selectRotatedTemplateIndex cycles 0->1->2->0 for 3 templates",
            P.selectRotatedTemplateIndex(3, 0) == 0
                && P.selectRotatedTemplateIndex(3, 1) == 1
                && P.selectRotatedTemplateIndex(3, 2) == 2
                && P.selectRotatedTemplateIndex(3, 3) == 0
                && P.selectRotatedTemplateIndex(3, -1) == 0
                && P.selectRotatedTemplateIndex(0, 5) == 0);

        // ── 10. Per-step re-recognize repeat policy ──
        check("TIMES(1) returns STANDARD_SINGLE",
            P.decideAfterRepeatTap(RepeatKind.TIMES, 1, 1) == PostTapRepeatDecision.STANDARD_SINGLE);
        check("TIMES(5) taps 1..4 return WAIT_AND_RE_RECOGNIZE, tap 5 returns ADVANCE_STEP_NOW",
            P.decideAfterRepeatTap(RepeatKind.TIMES, 5, 1) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
                && P.decideAfterRepeatTap(RepeatKind.TIMES, 5, 4) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
                && P.decideAfterRepeatTap(RepeatKind.TIMES, 5, 5) == PostTapRepeatDecision.ADVANCE_STEP_NOW);
        check("UNTIL_GONE always returns HOLD_UNTIL_DISAPPEAR",
            P.decideAfterRepeatTap(RepeatKind.UNTIL_GONE, 1, 1) == PostTapRepeatDecision.HOLD_UNTIL_DISAPPEAR
                && P.decideAfterRepeatTap(RepeatKind.UNTIL_GONE, 1, 15) == PostTapRepeatDecision.HOLD_UNTIL_DISAPPEAR);
        check("INFINITE always returns WAIT_AND_RE_RECOGNIZE even at tap 1000",
            P.decideAfterRepeatTap(RepeatKind.INFINITE, 1, 1) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
                && P.decideAfterRepeatTap(RepeatKind.INFINITE, 1, 1000) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE);
        check("allowLookaheadDuringStep blocks lookahead during INFINITE and mid-repeat TIMES/UNTIL_GONE",
            !P.allowLookaheadDuringStep(RepeatKind.INFINITE, 1, 0, true, 2, false, true)
                && !P.allowLookaheadDuringStep(RepeatKind.TIMES, 5, 2, true, 2, false, true)
                && !P.allowLookaheadDuringStep(RepeatKind.UNTIL_GONE, 1, 1, true, 2, false, true)
                && P.allowLookaheadDuringStep(RepeatKind.TIMES, 5, 0, true, 2, false, true));

        System.out.println("ALL " + passed + " JVM LOGIC TESTS PASSED!");
    }
}
